# Xender parity: closing the audit's gaps — 2026-12-01

The Xender comparison (`docs/transfer-reliability.md`) first scored **0.68** with three items *missing*. That was the
honest number at the time, and the gaps were real, not documentation gaps. They are now implemented:

- **Manual/QR fallback** — a receiving phone renders an `aem1:<address>:<port>:<token>:<name>` code with Copy/Share;
  the sender can paste or type it and dial directly, discovery not required. `src/domain/manualConnect.ts` (mirrored in
  `electron/transfer/manualConnect.ts`) owns the grammar and rejects a short/invalid address, a port below 1024 or above
  65535, a bad version, an empty token, `0.0.0.0` and `255.255.255.255`, and tolerates scanner prefixes from a copied
  share sheet. `native/ManualCode.java` mirrors the same rules for the Android side; `tests/manual-connect.test.mjs`
  pins both. There is deliberately **no camera scanner** — the code is short and typing it avoids a camera permission.
- **5 GHz band** — reported, not requested. The first version of this work set `WifiP2pConfig.groupOperatingFrequency`
  to 5180 MHz; the pull request's Android build proved that field does not exist, and AOSP confirms `groupOwnerBand` is
  hidden with no public setter, so a band *cannot* be requested through the public Wi-Fi Direct API. The claim was
  removed rather than softened. What remains is `readGroupBand()` + `bandSuffix()`: read `WifiP2pGroup.getFrequency()`
  on API 29+, show "5 GHz" / "2.4 GHz" for what was actually negotiated, never say "high speed" for a link nobody saw
  on 5 GHz, and say "band on Android 10+" when the platform cannot report it. That is why this row stays **partial**:
  matching Xender's high-speed mode needs a capability the public API does not expose to an ordinary app.
- **Concurrent senders** — `MAX_INBOUND_SENDERS = 4`, each sender gets its own slot, row and socket; the accept dialog
  is serialized so two prompts cannot stack, but the transfer sessions do overlap. The old single `incomingBusy` flag
  that made a second phone get "another transfer is already in progress" is gone.
- **Screen-off receive** — the receive path now holds `FLAG_KEEP_SCREEN_ON` for the session and releases it in a
  `finally`, instead of only a send holding it.
- **Receiver-side recovery** — the receive screen gained "Re-offer to phones" (rotates the live token and
  re-advertises, so a stale code cannot be dialled) and "Rebind receiver" (recreates the server socket). Committed
  bytes are kept, so the next sender resumes rather than restarting.
- **Large batches** stays **partial** on purpose: 2000-item cap, per-file streamed rows and per-file resume exist, but
  nobody has measured a 500-small-file or 10 GB run on hardware. It is a measurement gap, and it is recorded as one.

**Score now 0.93 — 12 covered, 2 partial, 0 missing.** `tests/transfer-parity.test.mjs` refuses to let the score fall
below 0.90, refuses any row regressing to *missing*, and now also checks that the numbers and the requirement list in
`docs/transfer-reliability.md` match `REQUIREMENTS` — the document cannot drift away from the code that justifies it.

**Verification.** `typecheck`, `typecheck:electron`, `verify`, `test:unit` **158 tests**, `check-native-java.py`
(13 sources / 45 types / 432 methods, every cross-file call resolves) pass. **Not** verified on hardware: the band a
real pair actually negotiates, four senders at once, and a receive with the screen off are exactly the three things a
device run should attack first.

**What the compiler caught.** None of the above had ever been through `javac`, because the Android job only runs on a
pull request. Opening one produced eight real errors, five of them pre-existing on `main`: `ManualCode.java` was never
copied into the Capacitor project; `AemTransferActivity` and `AemInstallerPlugin` called `reject(String, null)` where
`reject(String, String)` and `reject(String, Exception)` are both applicable; `AemTransferService` declared
`onStartCommand` twice; `handleIncoming` shadowed `id`; a value used inside a `Runnable` had its declaration outside
that scope; `Notification.Builder.setSilent` is a `NotificationCompat` method; and the band field above did not exist.
All are fixed, and `scripts/check-native-java.py` now also rejects the two shapes that are cheap to detect without a
compiler (ambiguous `null` overloads, non-existent framework fields, methods declared twice in one class).

---

# Transfer link: removing the device selectivity — 2026-12-01

The Wi-Fi Direct transfer was device- and direction-selective for a structural reason, not a radio one. The sender
asked for the client role with `groupOwnerIntent = 0` and then treated `info.isGroupOwner == true` as a fatal "role
mismatch" and tore the link down. `groupOwnerIntent` is a *hint*: Samsung, LG and some XOS/HiOS builds ignore it or
renegotiate, and the framework may legitimately hand the group to the sending phone. On those pairs the transfer
worked one way and failed the other, and the banner blamed distance.

Now (`src/domain/linkFailure.ts`, mirrored in `electron/transfer/linkFailure.ts`, pinned by
`tests/link-failure.test.mjs`):

- a formed group with no published address is **re-requested** instead of being treated as a failure;
- a sender that Android made the owner **renegotiates the group** with the strongest client claim, twice, before
  failing (`sender_group_renegotiate`); protocol 6 still only carries bytes over a connection the sender dials, so this
  is the only honest lever and a repeated refusal is reported as a retryable stop, never a stuck screen;
- a receiver **accepts** an incoming connection even when the sender owns the group (`receiver_accepted_as_client`);
- a dropped link is retried as a **resume** (`sender_resumable_retry`, two extra attempts) instead of spending the
  three-attempt budget meant for a genuinely broken transfer — the receiver keeps committed offsets, so nothing is
  re-sent;
- a send attempt no longer unregisters its notification control owner, so Cancel/Retry stay reachable from the shade
  after a failure;
- failures name the stage (refused / timeout / link dropped / port busy / storage / declined) with an action, and
  `p2p_group_info` logs the role, address availability and side so a device-specific failure can be identified from
  `adb logcat -s AEM_TRANSFER_TIMING:I`.

**Verification.** `npm run typecheck`, `typecheck:electron`, `build`, `verify` (which now guards the role/retry rules),
`test:unit` **143 tests** and `python3 scripts/check-native-java.py` pass. **Not** verified on hardware: a pair where a
ROM forces the sender to be the group owner, the renegotiation on XOS/HiOS, and a resume after a real link drop.

---

# Android background downloads & one transfer row — 2026-12-01

Downloads and file transfers now have **one durable row** (`native/AemActivityStore.java`, mirrored by
`src/domain/activity.ts`) that the notification shade, the foreground service and the in-app list all read. A cancel
in the shade and a cancel in the app write the same terminal row *before* the socket is closed, so a download thread
that was a millisecond from reporting success reports `cancelled` instead; a completion that arrives after a cancel
is refused, not merged. Direction (`Incoming`/`Outgoing`) and kind (`transfer`/`download`) belong to the row and can
never be re-guessed from a later callback. `AemNotificationController` only offers Pause/Resume for downloads — a
Wi-Fi Direct transfer has no pause frame, so it gets Cancel only rather than a button that does nothing.

**Background downloads.** Starting a download now starts `AemTransferService` *before* the first byte is requested
(data-sync foreground service, `POST_NOTIFICATIONS` declared), and the worker holds a partial wake lock for its whole
life, released on every exit path. Socket reads time out after 90 s so a radio that slept mid-body cannot pin the CPU
on a dead connection; the `.part` file stays and the next attempt resumes with `Range`. If Android refuses the
foreground service, the app says so (`downloadWarning`) instead of silently downloading something the OS may freeze.
A paused row is still open, so the service and wake lock are not released when bytes stop.

**App install still needs one tap.** The APK download, hash check and the `PackageInstaller` session all run in the
background, but Android only shows the install confirmation when the user taps it — that is the platform's consent
model for `REQUEST_INSTALL_PACKAGES`, not a missing feature. `InstallResultReceiver` and the system-install monitor
write the real outcome into the row, so a result that lands while AEM is dead is still shown correctly on return.

**In-app organisation.** The Transfers panel groups rows into Now / Needs attention / Finished, groups them by peer
or app, shows the IN/OUT direction badge, and offers per-row Cancel (live) or Remove (terminal) plus "Clear finished".
`src/services/notifications/activity.ts` holds those rules and is covered by `tests/notifications-activity.test.mjs`.

**Verification.** `npm run typecheck`, `npm run typecheck:electron`, `npm run build:renderer`, `npm run test:unit`
(126 tests) and `python3 scripts/check-native-java.py` pass. The Java cannot be compiled in this environment (no
`javac`); CI runs `bash scripts/test-native-java.sh` (real `javac` + the store tests) plus the cross-file reference
check, and Gradle compiles the Android classes. **Not** verified on hardware: a multi-GB download through a screen-off
doze window, a phone call interrupting the transfer, the shade action buttons, and the installer confirmation while
the app is backgrounded.

---

# AEM PC ↔ PC transfer (`aem-peer/1`) — 2026-11-20

A separately versioned desktop-to-desktop channel now exists: two AEM Store installs pair over the LAN with a
one-use invitation code, a 6-digit confirmation code displayed and approved by a native dialog on **both** PCs,
a persistent pinned identity certificate per PC, and HMAC-signed requests (per-peer key, timestamp window,
fresh nonce) so neither a browser nor a same-LAN attacker can forge or replay a transfer. Files flow in both
directions with per-chunk and whole-file SHA-256, exact committed-offset resume inside a session, quotas,
Windows-safe destination naming with `<transferId>-` prefixes, and a local history. `Downloads/AEM Transfer`
stays the single receive directory shared with the other channels; a received file is never installed or
executed by this service. Identity/peer/history state lives in `userData/aem-peer` with owner-only file modes.

The Android Wi-Fi Direct protocol 6 flow and the `aem-lan/1` browser companion are unchanged and keep their own
ports, credentials and consent prompts; the shared primitives moved to `electron/transfer/protocol.ts` and both
channels now close the socket with any error reply, so an oversized or aborted request can never leave a
half-read message on a reused connection. See [`pc-transfer.md`](pc-transfer.md) for the exact wire format,
limits, security model and troubleshooting.

Local evidence: `npm run typecheck`, `npm run typecheck:electron`, `npm run build`, `npm run verify` and
**60 tests** pass, including nine new `tests/peer.test.mjs` cases that pair two real services over loopback TLS
and check byte-exact bidirectional transfers, replay/re-key/clock-skew refusal, chunk-hash and offset smuggling,
declined receives, manifest/path rejection, the consent lock, cancel semantics, mid-transfer receiver death,
restart behaviour and identity-file permissions. **Not** verified on hardware: two physical Windows PCs behind a
real router, the first-run Windows Firewall prompt, sleep/resume during a multi-GB transfer, throughput on
2.4 GHz Wi-Fi, multicast discovery on isolated APs, and re-pairing after a client reinstall.

---

# Generalization and reconciliation update — 2026-11-14

The previous checkpoint below is historical. PR #10 is being reconciled with main's PR #11 without discarding the verified release/emulator gates. Brand allowlists have been removed from both ecosystem registration and cross-platform recognition. Any independently owned reverse-DNS application ID and a validated display name can register; names never grant authority and databases remain independent.

A separate **generic HTTPS LAN companion** replaces PR #11's non-working TCP implementation. Any compatible phone/tablet/desktop browser can pair using a two-minute one-use invitation, certificate fingerprint verification and explicit PC consent. Selected files flow both ways, uploads resume at committed chunk offsets, and full SHA-256 verification is required before saving completion. Revoke/stop/expiry, quotas, file safety and same-origin checks apply. See `docs/lan-transfer.md` for limits and exact semantics. It is not Android protocol 6, and does not impersonate existing apps.

Local build and **51 tests** pass, including real TLS uploads/downloads, interrupted request recovery, wrong-CA/origin rejection, pairing replay, revocation, peer isolation and checksum failures. A real Chromium bidirectional companion smoke is added to CI. Initial generalized full run [43589461894](https://github.com/Emmanuel001afk/AEM/actions/runs/43589461894) passed for `bc44df9` (0.2.22), including the browser and both Android/Windows runtime jobs. Follow-up checks also require a durable browser-success marker to prevent implicit Electron window shutdown from determining the test outcome. Final CI/merge/publication status is reported in the conversation and GitHub; this document does not pre-claim their success.

Remaining acceptance boundaries: physical Wi-Fi Direct/phone browsers/Windows firewall/Latitude performance, AEM SDK downloader and Windows hypervisor runtime. The source-native toolchain is verified using repository-owned source, not a delivered third-party adaptation. Generic capability adapters for install/screen-control beyond existing local consented operations are contracts, not connected remote integrations. No universal APK conversion, account/entitlement transfer, native OEM desktop guarantee or database consolidation is claimed.

---

# AEM multi-platform implementation and verification ledger

## Latest verified checkpoint — 0.2.19

**Full combined run [43587692645](https://github.com/Emmanuel001afk/AEM/actions/runs/43587692645) succeeded for implementation head `6725047284972eee65f57269f9fba26490cb750f`.** All release-build, Android runtime, AEM-managed emulator runtime, Windows lifecycle/native-source and complete-artifact verification gates passed. Publishing correctly skipped on this draft PR. This is a verified implementation checkpoint, **not completion of the entire requested ecosystem**; explicit gaps are listed below.

- [Complete APK + Setup + Portable bundle](https://github.com/Emmanuel001afk/AEM/actions/runs/43587692645/artifacts/14111202000)
- [Signed APK](https://github.com/Emmanuel001afk/AEM/actions/runs/43587692645/artifacts/14111290970)
- [Windows Setup and Portable](https://github.com/Emmanuel001afk/AEM/actions/runs/43587692645/artifacts/14111605512)

These are temporary, GitHub-authenticated CI artifact downloads, not a published Release. GitHub wraps artifacts in ZIP files: extract and then run the EXE or install the APK. The complete artifact is 239,262,529 bytes. CI downloaded and rehashed the binaries; this sandbox cannot access the Azure artifact CDN, so local retrieval verification remains unavailable.

| Executed check | Result and scope |
|---|---|
| Local renderer/Electron build and automated tests | Passed; **41** tests, including policy/security, real file/ZIP IO and explicitly labelled fake-ADB orchestration |
| Java archive safety tests | Six JVM scenarios passed in CI |
| Android API 29 | Signed APK installation, accessible Store UI, same-version reinstall/relaunch passed |
| **AEM-managed Android API 34** | Actual Electron manager: KVM/resource diagnostics, AVD creation, duplicate-create rejection, boot, wrong-certificate rejection, signed APK installation, accessible Store UI, uninstall, stop and AVD deletion passed |
| Windows AEM Store | Real Setup/Portable PE checks, installation, icon comparison, shortcuts, versioned uninstall registration, renderer launch, reinstall/portable/uninstall passed |
| Windows cross-version upgrade | **0.2.12 → 0.2.19**, installed launch and actual user-data preservation passed |
| Native-source fixture | Real .NET/NSIS build, install, native window, shortcut/registration, actual registry-version detection, update/downgrade comparison and uninstall passed; **fixture is not a third-party Android port** |
| Complete delivery | APK + Setup + Portable downloaded and checksum-verified by CI; shared version/revision metadata generated |
| Production dependency audit | Zero advisories; full audit retains six moderate development/build-time advisories |

AEM-managed runtime was tested on **Linux KVM with a CI-provisioned SDK**, not a Windows hypervisor, the AEM SDK downloader, or a physical Latitude. No physical-device benchmark is implied.

```text
2ab2f571d141cc508fecdec473a8a58b477abc1de6c9b7f20c3a8a7d33d74c38  app-release.apk
5a8309686541eaf6d3a30435d18567e15f05312c98c0b79d1cf380d61076ee23  AEM-Store-0.2.19-Setup-x64.exe
01205987fe07f3dd885c6edd46679bb4b2afd1b99055ea50859efde1c8ef3b52  AEM-Store-0.2.19-Portable-x64.exe
```

The following historical sections retain the investigation and intermediate failures rather than erasing them.

## Baseline — 2026-11-14, base 89df759

Repository inspected: shared React catalog/installer/version/download services; Capacitor Java installer and 4,686-line Wi-Fi Direct transfer activity; Electron main/preload/IPC; SDK, AVD, ADB and emulator process management; icons/NSIS; all eight workflows; Supabase migrations/functions and signing worker; legacy Gradle `app/` and in-repository `oea/` module. The shipping Android workflow generates a Capacitor project from `native/` and `src/`, **not** the root Compose application. No changes to separate application repositories are authorized.

Preservation boundaries: com.aem.store, existing icon assets, Android signing secrets/certificate, catalog and Supabase storage, native installer and transfer protocol 6, settings, emulator, Setup and Portable targets. The `oea/` sources are not the shipping Capacitor product and are not a substitute for an authorized OEA integration.

### Actual baseline evidence

- `npm ci --ignore-scripts`: success; initial dependency audit 19 vulnerabilities (4 moderate, 14 high, 1 critical). Electron binary download intentionally skipped in this restricted Linux environment.
- `npm run build`, `npm test`, `npm run verify:emulator`: success. The latter is a **static source check**, not execution acceptance. `scripts/test-emulator-install.mjs` is a simulation, not a hardware test; fixture APK must not be treated as a signed test app.
- GitHub API: combined run 41064903250 succeeded, artifacts: APK 3,007,544 bytes; Windows 171,889,071 bytes; combined 174,896,900 bytes. PR run 41197918024 succeeded after Android transfer compile fix; preceding main run 41192700845 failed. These are historical builds, not builds of this branch.
- `gh release list`: no published GitHub releases. Combined workflow only uploaded artifacts; self-publish ingests Android only. This explains the confusing download route, but does **not** establish which file the user previously opened with WinRAR.
- Central signing run 43572336253 failed at “Sign pending AEM Android APKs”. Detailed log download is blocked (results-receiver.actions.githubusercontent.com is not an allowed host). Root cause cannot be asserted from step names.
- No Java, Gradle, Android SDK/ADB, Wine, Windows host or attached Android device here. Google SDK/Maven and Actions artifact/log/CDN hosts are outside outbound allowlist. No new APK or EXE can honestly be claimed from local compilation.

### Defects found

1. Size-only Windows validation, missing-release download route, constant desktop version versus Android run version, cross-run Android concurrency cancellation, signing verification absent before APK upload. Windows executable resource editing disabled; incorrect unpacked executable expectation merely logged instead of failing.
2. Hard-coded 3072 MB/four cores, free RAM ignored, Windows WMIC plus Unix `head`, virtualization inferred from the words Hyper-V even in negative systeminfo output, snapshots never saved, unsafe AVD names and destructive create-over-existing.
3. Unrestricted external schemes/navigation and unvalidated IPC sender; update comparison by unequal tag permits downgrades and false notifications from HTTP error JSON.
4. Split archives extracted by shell, Windows quoting injection, no zip-bomb bounds, all alternative splits installed together, ZIP magic accepted as application validity; package compatibility not inspected before installation.
5. Desktop LAN transfer absent. Android protocol 6 supports consent, offsets, hashing and app base/split export, but no authenticated encrypted LAN service. Preserve it while adding a separately versioned channel; do not label plain TCP pairing secure.
6. No native application adaptation/build registry or phone-powered session coordinator. Phormi integration is only a TypeScript contract. Shared domain already distinguishes platform artifacts but not verified port provenance or method readiness.

## Execution plan

1. Repair release publishing, signature/PE verification, Windows installation smoke automation, identity/version linkage and Electron security; preserve Android catalog publisher.
2. Add pure tested host-budget policy integrated with actual diagnostics/AVD creation and startup; fail closed on unknown acceleration; add low-resource analysis without performance claims.
3. Harden archive inspection and split compatibility, add runtime tests with malicious inputs. Never interpret APK bytes as portable Windows source code.
4. Add authorized phone execution coordination using locally installed open-source scrcpy and ADB; keep phone execution separate from emulator and OEM desktop mode. Add explicit method availability/manual selection.
5. Develop remaining encrypted LAN channel with Android NSD, native source adaptation recipes, independent ecosystem authorization and real-device regressions. Track incomplete pieces explicitly instead of marking interfaces done.

## Acceptance status

This ledger is not a completion certificate. See the final verification section below for changes and executed checks. The CI evidence below supersedes the initial unverified baseline. Physical two-phone/phone-PC transfers, phone mirroring/OEM desktop mode and Dell Latitude 3190 performance still require hardware evidence.


## Executed repair and acceptance evidence — 2026-11-14

- Fixed existing Android `active` receive-scope compilation error in `native/AemTransferActivity.java`; preserved package/signing identity and Wi-Fi Direct flow.
- Repaired NSIS custom syntax, executable resource editing and electron-builder 26 configuration. Fixed a smoke-test false negative: NSIS default DisplayName includes the version. Converted mislabelled PNG `apk.ico` to real six-size ICO using the existing artwork. `icon.ico` is valid; the unused macOS `icon.icns` remains a mislabelled PNG and macOS delivery is not validated.
- Added shared release version stamping, Android signing/package verification, PE/signature-header checks, complete three-file checksums, gated main-only GitHub publication and draft download validation. No release has been published or PR merged in this session.
- Replaced fixed emulator allocations with measured host/free RAM/CPU/disk and actual acceleration diagnostics. Added safe package extraction, API/ABI/signer preflight and SDK/process improvements; no universal APK compatibility claims.
- Added Android-authorized ADB file copies both directions, SHA-256 verification, base/split export and separately consented scrcpy phone-powered display. Fake-ADB orchestration tests are labelled test doubles, not physical-device evidence.
- Added independent Windows catalog-version selection, manual/recommended execution methods, trusted native source build and consented native EXE delivery. Added actual Windows registry-version discovery and update/downgrade comparison; never count opening an installer as installed success.
- Added AEM-side partner identity/capability contracts. **These remain contracts only**, not live authenticated integrations.

### Successful workflow runs

1. [43583736280](https://github.com/Emmanuel001afk/AEM/actions/runs/43583736280), source head `b0d80ae`, version **0.2.11**: signed APK and real Setup/Portable EXEs; Windows install/renderer/registration/shortcuts/same-version reinstall/user-data preservation/portable/uninstall passed; signed Android APK installed, accessible Store UI detected, same-version reinstall/relaunch passed on API 29 x86_64 AVD; complete bundle checksum verification passed.
2. [43584297929](https://github.com/Emmanuel001afk/AEM/actions/runs/43584297929), source head `17f280d`, version **0.2.12**: all above plus installed icon pixel comparison, **cross-version Windows upgrade 0.2.11 → 0.2.12** with actual user-data preservation, and real native fixture build/install/window/shortcut/registration/uninstall. 37 unit tests and six JVM archive scenarios passed. These jobs exercised real Windows/Android runtimes, not only compilation.

Both are PR builds; `release.json` records the tested GitHub PR merge revision. Main-only publish correctly skipped. Windows binaries are not Authenticode-signed.

### Downloadable 0.2.12 CI artifacts

GitHub login may be required. Artifacts expire; these are not permanent GitHub Releases.

- [Complete deliverable set](https://github.com/Emmanuel001afk/AEM/actions/runs/43584297929/artifacts/14109424760) (239,255,595-byte GitHub artifact ZIP).
- [Setup + Portable](https://github.com/Emmanuel001afk/AEM/actions/runs/43584297929/artifacts/14109254747).
- [Signed Android APK](https://github.com/Emmanuel001afk/AEM/actions/runs/43584297929/artifacts/14109074856).

Verified by the workflow after downloading all platform artifacts into its bundling job:

```text
22b6f816384ce4922f03503fa6e1dea4688a90d0f660adf52a9a19e76a5b85b0  app-release.apk
5554ce0aaf8d98e47aa6d8184b1f6520996e77e1ff77aa4053b9b88c51033fb0  AEM-Store-0.2.12-Setup-x64.exe
bc7d905f4befae701b466de0be3dcc5058ab986e2439e79b93f848b76041341f  AEM-Store-0.2.12-Portable-x64.exe
```

Local retrieval via `gh run download` was attempted and failed at the Azure artifact host (EOF, outside this sandbox's outbound allowlist). Do not claim locally downloaded/rehashed files. CI did download and hash them successfully. Published-release re-download verification awaits an authorized main build/publication.

### Intermediate checkpoint (subsequently verified in 0.2.19)

At this intermediate point, 40 local unit/integration-double tests and renderer/Electron builds passed. Added expected catalog signing-certificate enforcement, native registry detection with Windows runtime assertions, and a real AEM-managed API 34 AVD lifecycle job under Electron/Linux KVM. This job uses a CI-provisioned SDK and does not establish Windows hypervisor, AEM SDK downloader or physical Latitude behavior. Its successful final outcome is recorded at the top of this document.

### Explicitly incomplete

- Secure AEM-to-AEM LAN discovery/pairing, encrypted transport, bidirectional progress/resume and interruption/authentication tests: **not implemented**. Existing phone-phone path retained; authorized ADB copies are not a substitute for LAN/resume.
- A licensed third-party Android application adapted to native Windows source: **not delivered**. WinForms fixture proves tooling only. Arbitrary proprietary APKs cannot supply missing source/components or entitlements.
- Arbitrary independently owned application capability adapters beyond file transfer: **not implemented**. Named products are examples, never an allowlist. No external repository or database changed/merged.
- Supabase sync/publish currently ingests Android artifacts only; native Windows artifacts require a catalog publishing extension or curated records. Do not imply published native variants exist merely because a selector/build route exists.
- Android physical install/update/permissions/settings, physical Wi-Fi Direct, both physical transfer directions, interruption recovery, phone-powered display, OEM desktop, DRM-restricted apps, cross-version Android updates and Dell Latitude 3190 4GB usability: **not verified**. No attached devices or Windows laptop available locally. CI runtime checks cover narrower cases only.
- Main release publication and permanent latest download page: code is gated, but publication not executed; draft PR #10 remains unmerged.
- Dependency audit: 6 moderate development/build-time issues; production audit has no advisories. Avoid a forced incompatible builder downgrade.


Run [43585276138](https://github.com/Emmanuel001afk/AEM/actions/runs/43585276138), head `c6ad941`: Windows native registry/current/update/downgrade/uninstall checks and Windows 0.2.12 → 0.2.13 upgrade passed; signed APK/API29 smoke passed. Overall run failed before the new managed emulator test: `android-actions/setup-android@v3` failed (log download blocked; precise setup cause unknown). Replaced the redundant setup action with the runner's existing SDK manager and explicit setup-failure annotations. No managed-AVD success is claimed from this run.


### Managed-emulator investigation follow-through

Subsequent runtime-gate attempts exposed Linux CI Electron sandbox-helper permissions, SDK signer-output parsing/tool-version sensitivity and a transient API34 UIAutomator dump with no XML before the UI became idle. The runner now installs/configures its sandbox helper without disabling sandboxing; AEM prefers its required build-tools revision, accepts supported certificate whitespace/SHA256 labels from the successful verifier output, and still rejects wrong certificate fingerprints. The UI test retries transient dump failures but requires actual accessible Store UI before passing. Failed runs were not published; the complete green 0.2.19 run includes every gate.

The emulator manager now binds ADB operations to its named managed AVD instead of choosing the first unrelated emulator, and does not equate a responsive shell with completed Android boot. These paths were exercised in the final managed lifecycle test.
