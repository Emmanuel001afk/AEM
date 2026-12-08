import fs from "fs";
import path from "path";
import { execSync } from "child_process";

/** Occurrences of a literal string in a source file. */
const count = (text, needle) => text.split(needle).length - 1;

console.log("🔍 AEM Store Build Verification");
console.log("==============================");
let failed = 0;
function check(label, fn) {
  try { fn(); console.log(`✅ ${label}`); } catch(e) { console.error(`❌ ${label}: ${e.message}`); failed++; }
}
check("package.json has desktop identity", () => {
  const pkg = JSON.parse(fs.readFileSync("package.json","utf8"));
  if (pkg.build.appId !== "com.aem.store") throw new Error("appId missing");
  if (!pkg.build.win) throw new Error("win target missing");
  if (pkg.main !== "dist-electron/main.js") throw new Error("main missing");
});
check("Electron main process exists", () => {
  if (!fs.existsSync("electron/main.ts")) throw new Error("electron/main.ts missing");
  if (!fs.existsSync("electron/preload.ts")) throw new Error("electron/preload.ts missing");
});
check("Emulator integration exists", () => {
  const files = ["electron/emulator/manager.ts","electron/emulator/adb.ts","electron/emulator/sdk.ts","electron/emulator/diagnostics.ts","electron/emulator/instance.ts","electron/emulator/avd.ts"];
  for (const f of files) if (!fs.existsSync(f)) throw new Error(f+" missing");
});
check("Emulator UI exists", () => {
  if (!fs.existsSync("src/components/emulator/EmulatorView.tsx")) throw new Error("EmulatorView missing");
  if (!fs.existsSync("src/services/emulator/contract.ts")) throw new Error("emulator contract missing");
});
check("PC ↔ PC (aem-peer/1) transfer surface exists and is wired", () => {
  const files = ["electron/transfer/protocol.ts","electron/transfer/peer.ts","src/components/transfer/PeerTransfer.tsx","src/components/transfer/DesktopTransfer.tsx","src/services/transfer/contract.ts","docs/pc-transfer.md","tests/peer.test.mjs"];
  for (const f of files) if (!fs.existsSync(f)) throw new Error(f+" missing");
  const preload = fs.readFileSync("electron/preload.ts","utf8");
  if (!/peer:\s*\{/.test(preload)) throw new Error("preload must expose the peer bridge");
  if (!/aem:peerEvent/.test(preload)) throw new Error("preload must forward peer progress events");
  const ipc = fs.readFileSync("electron/ipc.ts","utf8");
  for (const channel of ["peer:start","peer:stop","peer:invite","peer:pair","peer:unpair","peer:send","peer:resume","peer:cancel","peer:showFolder"])
    if (!ipc.includes(`"${channel}"`.replace(/"/g,"'")) && !ipc.includes(`'${channel}'`)) throw new Error(`ipc is missing ${channel}`);
  const contract = fs.readFileSync("src/services/transfer/contract.ts","utf8");
  if (!/aem-peer\/1/.test(contract)) throw new Error("the transfer contract must name the aem-peer/1 protocol");
  const peer = fs.readFileSync("electron/transfer/peer.ts","utf8");
  for (const guard of ["signPeerRequest","derivePairSecret","shortAuthCode","X-Chunk-Sha256","statfs"])
    if (!peer.includes(guard)) throw new Error(`peer transfer lost a safety guard: ${guard}`);
  const protocol = fs.readFileSync("electron/transfer/protocol.ts","utf8");
  for (const guard of ["timingSafeEqual","hkdfSync"])
    if (!protocol.includes(guard)) throw new Error(`transfer primitives lost a cryptographic guard: ${guard}`);
  const docs = fs.readFileSync("docs/pc-transfer.md","utf8");
  if (!/6-digit confirmation code/.test(docs) || !/aem-peer\/1/.test(docs)) throw new Error("pc-transfer docs must describe pairing and the protocol id");
});
check("Android notifications and background downloads are wired", () => {
  // These files are copied into the Capacitor project by the Android workflow, so a
  // missing file or a dropped guard is a build failure there, not a nice-to-have.
  const files = [
    "native/AemActivityStore.java",
    "native/AemNotificationController.java",
    "native/AemNotificationActionReceiver.java",
    "native/AemTransferControl.java",
    "native/AemTransferService.java",
    "src/services/notifications/activity.ts",
    "src/components/ActivityPanel.tsx",
    "scripts/test-native-java.sh",
  ];
  for (const f of files) if (!fs.existsSync(f)) throw new Error(f + " missing");

  const store = fs.readFileSync("native/AemActivityStore.java", "utf8");
  for (const guard of ["DIRECTION_SEND", "DIRECTION_RECEIVE", "STATE_CANCELLED", "isSuperseded", "nextAttempt", "sync("])
    if (!store.includes(guard)) throw new Error(`the activity store lost ${guard}`);

  const service = fs.readFileSync("native/AemTransferService.java", "utf8");
  if (!/FOREGROUND_SERVICE_TYPE_DATA_SYNC|ServiceInfo/.test(service)) throw new Error("the transfer service must declare a data-sync foreground type");
  if (!/isForeground/.test(service)) throw new Error("the transfer service must report whether it is running");

  const plugin = fs.readFileSync("native/AemInstallerPlugin.java", "utf8");
  for (const guard of ["PARTIAL_WAKE_LOCK", "ensureBackgroundWork", "workerFinished", "downloadWarning"])
    if (!plugin.includes(guard)) throw new Error(`background downloads lost ${guard}`);
  if (!/AemActivityStore\.EVENT_CANCELLED/.test(plugin)) throw new Error("cancel must be written to the shared store");

  // The group-role rule is what made the link device-selective; guard the fix.
  const activity = fs.readFileSync("native/AemTransferActivity.java", "utf8");
  for (const guard of ["MAX_GROUP_RENEGOTIATIONS", "renegotiateAsClient", "sender_group_renegotiate",
                       "receiver_accepted_as_client", "MAX_RESUMABLE_BLIPS", "sender_resumable_retry",
                       "p2p_group_info"])
    if (!activity.includes(guard)) throw new Error(`the transfer link lost ${guard}`);
  if (/role mismatch/i.test(activity) && !/role_mismatch/.test(activity))
    throw new Error("a role difference must be handled, not reported as a failure");
  const parity = fs.readFileSync("src/domain/transferParity.ts", "utf8");
  const parityMirror = fs.readFileSync("electron/transfer/transferParity.ts", "utf8");
  if (parity !== parityMirror) throw new Error("electron/transfer/transferParity.ts must mirror src/domain/transferParity.ts");
  if (!fs.existsSync("docs/transfer-reliability.md")) throw new Error("the reliability audit is missing");
  for (const guard of ["REQUIREMENTS", "scoreCoverage", "openGaps"])
    if (!parity.includes(guard)) throw new Error(`the reliability audit lost ${guard}`);

  // The simple LAN path is what answers "why is this using Wi-Fi Direct"; guard that it
  // stays a real code path and not a paragraph.
  for (const guard of ["LAN_PORT", "isPrivateIPv4", "lanReadiness", "routeOrder"])
    if (!fs.readFileSync("src/domain/lanLink.ts", "utf8").includes(guard))
      throw new Error(`the local-network path lost ${guard}`);
  for (const guard of ["LanTransfer.Server", "handleLanIncoming", "sendOverLan", "closeLanServer"])
    if (!activity.includes(guard)) throw new Error(`the Android activity lost the LAN path: ${guard}`);
  if (!fs.readFileSync("native/LanTransfer.java", "utf8").includes("_aemlan._tcp"))
    throw new Error("the LAN receiver must advertise a service other phones can find");

  // The LAN receiver must carry the same safeguards as the Wi-Fi Direct one: it briefly
  // did not, and an audit found a resume whose checksum never covered the whole file.
  const lanTransfer = fs.readFileSync("native/LanTransfer.java", "utf8");
  for (const guard of ["long prefixLeft = entry.offset;", "targetFor(directory, entry)", "safeRelativePath"])
    if (!lanTransfer.includes(guard))
      throw new Error(`LanTransfer lost whole-file verification or path structure: ${guard}`);
  if (/static final int PROTOCOL = 1;/.test(lanTransfer))
    throw new Error("LanTransfer must not claim protocol 1: the digest and manifest changed");
  for (const guard of ["acquireInboundSlot()", "FLAG_KEEP_SCREEN_ON", "out.writeInt(1)"])
    if (!activity.includes(guard))
      throw new Error(`the LAN receive path lost its safeguards: ${guard}`);

  // A LAN code faces every phone on the network, so it must expire and must not be
  // guessable indefinitely. The shared domain file is the source of the lifetime.
  const domainLink = fs.readFileSync("src/domain/transferLink.ts", "utf8");
  const lifetime = /export const CODE_LIFETIME_MS = ([^;]+);/.exec(domainLink);
  if (!lifetime) throw new Error("CODE_LIFETIME_MS disappeared from the transfer domain");
  for (const guard of ["LAN_CODE_LIFETIME_MS", "LAN_CODE_ATTEMPTS", "refreshLanCode()", "noteCodeFailure("])
    if (!activity.includes(guard))
      throw new Error(`the LAN code lost its expiry or rate limit: ${guard}`);

  // `_aemlan._tcp` used to be a constant nothing read: the receiver advertised nothing and
  // no sender looked. That is what made people type an IP address off another screen.
  for (const guard of ["NsdManager", "registerLanService", "startLanDiscovery", "resolveService"])
    if (!activity.includes(guard))
      throw new Error(`the LAN path lost DNS-SD discovery: ${guard}`);
  if (activity.includes('"_aemlan._tcp"'))
    throw new Error("the LAN service type must come from LanTransfer.SERVICE_TYPE, not a second literal");

  // Two folders in one selection can both hold `photo.jpg`, so the resume file must be keyed
  // on the relative path. Both sides must agree on that key or a resume silently restarts.
  for (const guard of ["partialName(entry)", "targetFor(directory, entry)"])
    if (!lanTransfer.includes(guard))
      throw new Error(`LanTransfer lost a resume key invariant: ${guard}`);
  if (activity.includes("entry.name + \".part\""))
    throw new Error("the LAN receiver must key its partial on partialName(), not the bare file name");
  if (!activity.includes("LanTransfer.partialName(entry)"))
    throw new Error("the LAN receiver must ask LanTransfer for the partial name");
  // "Nothing left to send" must be expressible for a zero-byte file, which is why the
  // receiver answers size+1 and not size. `offset >= size` silently dropped empty files.
  if (!activity.includes("entry.size + 1L"))
    throw new Error("the LAN receiver lost its already-delivered sentinel; zero-byte files will be skipped again");
  if (!activity.includes("offsets[index] > item.size"))
    throw new Error("the LAN sender must skip only offsets past the end, not offsets at the end");

  // Received files are written inside app-private storage, so "saved to Downloads/AEM Transfer"
  // is only true if a copy is actually published where a file manager can see it. One constant
  // says where, so no surface can drift into a different claim.
  if (!activity.includes("private static final String SAVED_WHERE"))
    throw new Error("the received-file location must come from one constant");
  // Count only real string literals: the constant itself, plus any `"Downloads/AEM Transfer"`
  // used as a value. Comments are allowed to name the path.
  const hardCodedPath = (activity.match(/"Downloads\/AEM Transfer"/g) ?? []).length;
  if (hardCodedPath > 1)
    throw new Error(`a received-file path is hard-coded again (${hardCodedPath} literals); use SAVED_WHERE`);
  // app/ is not the shipping app and its manager moves no bytes. Its Transfer tab must point at
  // the screen that works rather than offering buttons that scan and then do nothing.
  const legacySupport = fs.readFileSync("app/src/main/java/com/aem/store/AemStoreSupport.kt", "utf8");
  const legacyMain = fs.readFileSync("app/src/main/java/com/aem/store/MainActivity.kt", "utf8");
  if (!legacyMain.includes("openAemTransfer"))
    throw new Error("the legacy Transfer tab must open the real AEM Transfer screen");
  if (legacySupport.includes("Connecting to "))
    throw new Error("the legacy transfer manager must not claim to connect when it opens no socket");
  if (!legacySupport.includes("AemTransferActivity"))
    throw new Error("the legacy transfer manager must name the implementation that actually transfers");

  // The hint appended to a failed transfer must be chosen from the failure, not from a guess:
  // "both phones on the same Wi-Fi" next to a checksum error sends people to the wrong screen.
  if (!activity.includes("private String lanFailureHint(String failure)"))
    throw new Error("the LAN failure hint must depend on what failed");
  if (!activity.includes('text.contains("checksum")'))
    throw new Error("a checksum failure must not be described as a network problem");

  // A 50 GiB offer on a phone with 3 GiB free has to be refused before anyone confirms it.
  for (const guard of ["LanTransfer.spaceProblem(", "FREE_SPACE_MARGIN", "ran out of space while saving"])
    if (!activity.includes(guard) && !lanTransfer.includes(guard))
      throw new Error(`the receive paths lost their free-space preflight: ${guard}`);
  if (!activity.includes("MediaStore.Downloads.EXTERNAL_CONTENT_URI"))
    throw new Error("received files must be published to the public Download folder on Android 10+");
  if (count(activity, "publishToDownloads(") < 4)
    throw new Error("every receive path must publish its verified file");
  if (!fs.readFileSync("native/patch_android_manifest.py", "utf8").includes("WRITE_EXTERNAL_STORAGE"))
    throw new Error("Android 8-9 needs WRITE_EXTERNAL_STORAGE to publish a received file");
  // The two protocols legitimately differ: protocol 6 creates a zero-byte file from the
  // manifest and must not receive a body for it, while the LAN path has no such branch and
  // needs the sentinel. Assert both shapes, so "unifying" them breaks a test rather than a
  // transfer.
  if (activity.includes("entry.offset >= entry.size"))
    throw new Error("`offset >= size` skips zero-byte files on the LAN path: use the sentinel");
  if (!activity.includes("if (offset >= header.size) continue;"))
    throw new Error("protocol 6 must keep zero-byte files on its manifest branch");

  const linkRules = fs.readFileSync("src/domain/linkFailure.ts", "utf8");
  const linkMirror = fs.readFileSync("electron/transfer/linkFailure.ts", "utf8");
  if (linkRules !== linkMirror) throw new Error("electron/transfer/linkFailure.ts must mirror src/domain/linkFailure.ts");

  const controller = fs.readFileSync("native/AemNotificationController.java", "utf8");
  if (!/AemNotificationActionReceiver\.class/.test(controller)) throw new Error("notification actions must target the receiver explicitly");
  if (!/isDownload\(\)/.test(controller)) throw new Error("pause/resume must stay download-only (a transfer cannot pause)");

  const manifest = fs.readFileSync("native/patch_android_manifest.py", "utf8");
  for (const guard of ["POST_NOTIFICATIONS", "WAKE_LOCK", "AemNotificationActionReceiver", "foregroundServiceType=\"dataSync\""])
    if (!manifest.includes(guard)) throw new Error(`the manifest patch lost ${guard}`);

  const workflow = fs.readFileSync(".github/workflows/aem-android-final.yml", "utf8");
  // Every .java under native/ has to reach the Capacitor project, or the Android build fails
  // with "cannot find symbol" long after local checks were green (that is exactly what
  // happened to a new native file). Derive the list instead of trusting a hand-written one.
  for (const file of fs.readdirSync("native").filter((name) => name.endsWith(".java")))
    if (!workflow.includes(`cp native/${file}`)) throw new Error(`the Android build does not copy ${file}`);
  if (!workflow.includes("scripts/test-native-java.sh")) throw new Error("the Android build must run the native store tests");

  const panel = fs.readFileSync("src/components/ActivityPanel.tsx", "utf8");
  for (const guard of ["Clear finished", "directionLabel", "canRemove"])
    if (!panel.includes(guard)) throw new Error(`the activity panel lost ${guard}`);
});

check("Renderer build configuration exists", () => {
  if (!fs.existsSync("vite.config.ts")) throw new Error("vite.config.ts missing");
});
check("Typecheck renderer", () => {
  execSync("npx tsc --noEmit", { stdio:"pipe", timeout:15000 });
});
check("Typecheck electron", () => {
  execSync("npx tsc --noEmit --project electron/tsconfig.json", { stdio:"pipe", timeout:15000 });
});
check("Vite build succeeds", () => {
  execSync("npx vite build", { stdio:"pipe", timeout:30000 });
  if (!fs.existsSync("dist/index.html")) throw new Error("dist/index.html not produced");
});
check("Electron build succeeds", () => {
  execSync("npx tsc --project electron/tsconfig.json", { stdio:"pipe", timeout:15000 });
  if (!fs.existsSync("dist-electron/main.js")) throw new Error("dist-electron/main.js not produced");
});
check("Electron output has the correct CommonJS module boundary", () => {
  const markerPath = path.join("dist-electron", "package.json");
  if (!fs.existsSync(markerPath)) throw new Error("dist-electron/package.json missing; run npm run build");
  const marker = JSON.parse(fs.readFileSync(markerPath, "utf8"));
  if (marker.type !== "commonjs") throw new Error("dist-electron/package.json must declare type=commonjs");
  execSync("node --check dist-electron/main.js", { stdio:"pipe", timeout:15000 });
  execSync("node --check dist-electron/preload.js", { stdio:"pipe", timeout:15000 });
});
check("Icons exist", () => {
  if (!fs.existsSync("resources/icons/icon.png")) console.warn("⚠️ icon.png missing (will use default)");
});
check("Desktop docs exist", () => {
  if (!fs.existsSync("docs/desktop/README.md")) throw new Error("docs missing");
  if (!fs.existsSync("docs/emulator/README.md")) throw new Error("emulator docs missing");
});
console.log("");
if (failed) { console.error(`Verification failed: ${failed} checks`); process.exit(1); }
console.log("🎉 All verification checks passed");
