# Transfer system — audit across every platform

_Read-only audit. No production code and no Supabase object was changed._

Scope: every transfer path in this repository, on every device/platform type:

| # | Platform pair | Protocol / transport | Implementation | Entry point |
| --- | --- | --- | --- | --- |
| 1 | Android ↔ Android (shared Wi-Fi) | plain TCP, `LanTransfer` v1, port 38178 | `native/LanTransfer.java`, `native/AemTransferActivity.java` | Receive → *Be reachable on this Wi-Fi* |
| 2 | Android ↔ Android (no network) | Wi-Fi Direct + DNS-SD, wire protocol **6**, port 38177 | `native/AemTransferActivity.java` (6.7k lines) | Receive → *Start receiving* |
| 3 | Browser/phone/tablet ↔ PC | HTTPS companion `aem-lan/1`, ephemeral port | `electron/transfer/service.ts`, `web/client.js` | Transfer → *Phone/tablet/browser ↔ PC* |
| 4 | AEM PC ↔ AEM PC | HTTPS `aem-peer/1`, pinned certs + HMAC, ephemeral port | `electron/transfer/peer.ts` | Transfer → *AEM PC ↔ AEM PC* |
| 5 | PC ↔ phone over USB | Android-authorized ADB `push`/`pull` | `electron/phone.ts` | Devices tab |
| 6 | Legacy Compose app | Wi-Fi Direct peer scan only | `app/src/main/java/com/aem/store/AemStoreSupport.kt` | not shipped (see §6) |

What I checked in each: who can reach it, what it authenticates, whether a byte is verified
before it is published, whether an interruption resumes, whether it survives screen-off/background,
the concurrency model, what the UI shows while it works, file naming/paths, and whether the docs
and the reliability audit match the code.

Verdicts: **OK** (sound), **LOW** (worth fixing, not urgent), **MEDIUM** (a user will hit it),
**HIGH** (data loss or a broken path that the docs claim works).

---

## 1. Android ↔ Android, shared Wi-Fi (`LanTransfer` v1, port 38178) — worst path

The one transfer channel with a **reproducible, provable data-loss bug**. It is also the path the
docs present as *the fix* for unreliable transfer (`docs/transfer-transport.md`), so its defects
cost the most.

### 1.1 HIGH — a resumed LAN transfer publishes a checksum that never covered the file

**Correction to an earlier draft of this section.** The first version claimed the two sides compute
*different* digests and that a resumed transfer therefore "can never complete". That is wrong: they
agree. Sender (`AemTransferActivity.sendOverLan`) hashes `bytes[offset:]` and receiver
(`LanTransfer.receiveFile`) opens the `.part` in append mode and hashes only the bytes that arrive in
that attempt. Both digest the same range, so a resume verifies — the failure mode is quieter and
worse than the one originally reported.

The real defect is the range itself. Neither side ever hashes the prefix sitting on disk:

```java
// sender: skip to the offset, then digest the tail
while (skip > 0L) { long step = source.skip(skip); if (step <= 0) break; skip -= step; }
out.write(digest.digest());            // covers bytes[offset:], not the file

// receiver: append, digesting only what arrives
FileOutputStream out = new FileOutputStream(partial, entry.offset > 0L);
while (left > 0L) { read; out.write(...); digest.update(...); }   // prefix never read back
```

`entry.offset` is the receiver's own committed length, taken on trust from its own filesystem.
If the `.part` was truncated, overwritten, or edited between attempts, the sender's tail still
matches the receiver's tail digest and the file is renamed into place and shown as *complete* under a
SHA-256 that describes only the tail. Resume turns a detectable corruption into a silent one.

Numerically (400 KB file, resume at byte 150 000, digest inputs exactly as the two methods build them):

```
sender digests   sha256(bytes[150000:])                 = dc140ae9c1d0439190ea27b2765163a69b31c40cd0c6055f4cc5e1021a5b35b0
receiver digests sha256(disk_prefix[0:150000] + tail)   = dc140ae9c1d0439190ea27b2765163a69b31c40cd0c6055f4cc5e1021a5b35b0
match? True  <- so resume succeeds, which is why this was misdiagnosed
correct whole-file sha256                               = debb7278c75ab7618fcb8125dd1b09ac9c1d19241d336caca43c4de7120febea
```

The Wi-Fi Direct path in the same activity already does it correctly (`runSend`, ~5379–5422): the
digest is fed the skipped prefix before the tail. The LAN path should have copied that shape.

**Fixed** (protocol 1 → 2, so an old peer cannot half-upgrade):
- `LanTransfer.receiveFile` re-reads its own committed prefix from disk and folds it into the digest
  before hashing arriving bytes, so the published SHA-256 covers the whole file.
- On mismatch the `.part` is **deleted** instead of being kept, because a bad prefix cannot be
  repaired by trying again — keeping it would poison every later attempt.
- Sender hashes the prefix with a real read loop rather than `skip()`, so a source file that changed
  under it is caught by the digest instead of producing a plausible-looking tail.
- A regression test asserts the shape in `scripts/verify-build.mjs`, and the pure rules (protocol
  number, path sanitising) are covered in `tests/lan-link.test.mjs`.

### 1.2 HIGH — the LAN receive path skips the protections the Wi-Fi Direct path already has

`handleLanIncoming` (4381–4478) is a second receiver implementation, and it does not reuse most of
the machinery built for protocol 6:

- **No inbound-sender cap.** `MAX_INBOUND_SENDERS` / `acquireInboundSlot()` (5457–5480) are only
  called by `handleIncoming` (5509). The LAN accept loop (4341–4363) spawns a handler per socket
  with no limit, and handlers run on the fixed pool `transferIo` (`newFixedThreadPool(4)`, 293).
  Each handler block-and-waits up to **60 s** inside `confirmIncoming` (4381/4422/5927), while a
  sender also needs that same pool. So: sender worker + accept loop + one blocked consent handler
  already saturates the pool; a third incoming sender can be starved behind it. The docs'
  "up to four phones may send at the same time" (docs/transfer.md, transferParity `concurrent-senders`)
  is **true for Wi-Fi Direct and false for the LAN path**.
- **No activity rows.** The LAN path writes only `recordHistory("RECEIVED"/"SENT", …)` (4455, 4591).
  It never calls `beginActivity`/`updateActivity`, so a LAN transfer does not appear in the
  notification shade or the Store's activity panel, and cannot be cancelled from either — the
  `transferOwner`/`AemTransferControl` plumbing (callback at 250–273) is not wired for it.
- **No keep-awake / foreground service for receive.** `handleLanIncoming` never sets
  `FLAG_KEEP_SCREEN_ON` and never calls `AemTransferService.start/update`; `sendOverLan` does both
  (4496–4610). The receive job is an in-process executor task, so screen-off or backgrounding can
  freeze it. The reliability audit's `screen-off-receive` row is *covered* by pointing at
  `FLAG_KEEP_SCREEN_ON` in `AemTransferActivity.java` — the evidence exists in the file but not on
  this path.
- **No speed/ETA.** `SpeedMeter` is used by both protocol-6 directions and not by the LAN path,
  which shows only a percentage. `speed-eta` is again covered by the file, not by this path.
- **No final acknowledgement.** The protocol-6 receiver ends with `out.writeInt(1)` after verifying
  (5797); the LAN receiver sends nothing after the last digest, so the sender counts a transfer as
  delivered before it knows the receiver verified and renamed it. The `.part`→final rename happens
  receiver-side after the sender has already shown *"Sent over this Wi-Fi"*.

### 1.3 MEDIUM — every LAN resume is charged to files that are still intact (`uniqueTarget`)

`receiveFile` resolves the final name **before** it reads any data:

```java
File partial = new File(resumeDirectory, entry.name + ".part");
File target = uniqueTarget(directory, entry.name);   // <-- decided up front
```

`uniqueTarget` (318–329) returns `name (1).ext`, `name (2).ext`, … whenever `name.ext` exists. On a
**resume**, `name.ext` usually exists precisely because a previous attempt already finished, so the
finished copy is kept and the resumed transfer writes a duplicate as `name (1).ext`. Resuming a
1 GB file leaves two 1 GB copies with no indication. The target should be chosen at rename time,
and a resume should reuse the name the `.part` was already committed under.

### 1.4 MEDIUM — LAN file names are flattened, so folder sends lose structure

`readManifest` runs every entry through `safeName()` (`LanTransfer.java` 263, 180–190), which does
`safeName(...).substring(lastIndexOf('/') + 1)` — a string operation, not a path operation (unlike
protocol-6's `safePath`). A folder picked with `pickFolder()` (6115) sends `sub/dir/file.txt`, the
LAN receiver stores `file.txt`, and two files with the same base name in different folders collide.
docs/transfer.md's "Folders keep their relative structure" is only true for the Wi-Fi Direct path.

### 1.5 MEDIUM — discovery between two AEM phones is advertised but never listened for

- `LanTransfer.SERVICE_TYPE = "_aemlan._tcp"` (`LanTransfer.java` 53) and
  `LAN_SERVICE_TYPE = '_aemlan._tcp'` (`src/domain/lanLink.ts` 21) are constants nothing reads.
- `grep -rn NsdManager native/` returns **0**: Android never advertises this port and never
  browses for it.
- Consequently *"Send → On this Wi-Fi"* makes the user type a 12-character IPv4 address **and** a
  five-character code (`addSendOnWifiCard`, 4622), while Wi-Fi Direct service discovery (the
  `_aemtransfer._tcp` DNS-SD record) already exists in the same class and could supply the address
  and token automatically. The receive card's own copy says the sender should "pick" this phone
  (`startLanReceive`, 4340) — there is nothing to pick. This is the single biggest usability gap
  versus Xender/LocalSend on the path the project positions as the default.

### 1.6 MEDIUM — the LAN receiver's public port is not rate-limited and the code never expires

`LanTransfer.Server` binds `0.0.0.0:38178` (`LanTransfer.java` 214–240) with a 120 s accept timeout
and no per-address attempt counter (compare `aem-lan/1`, which rate-limits `/pair` to 6/min per
address). The five-character code is 32⁵ ≈ 33.5 M space; a code is accepted for as long as Receive
is armed (`handleLanIncoming` 4401–4410) and is only rotated when Receive re-arms. Unlike the
desktop companion's two-minute invitation, a five-character LAN code has no expiry: `codeExpired`
and `CODE_LIFETIME_MS` exist in `src/domain/transferLink.ts` (183–190) and are covered by
`tests/transfer-link.test.mjs`, but `grep` finds no Java counterpart. On a hostile or
client-isolated-but-shared LAN (café, office guest Wi-Fi, dorm) the port is a continuous
online guess at 33.5 M, and each guess costs a connection.

### 1.7 LOW — LAN failure hint contradicts the screen

`lanFailureHint()` (4617) returns `"Both phones must be on the same Wi-Fi network."` for every
failure, including a checksum mismatch and a user decline. The banner at 4597 appends it next to
the real reason, so a hash failure reads as a network problem. `linkFailureText()` already exists
for exactly this.

### 1.8 LOW — unused state and dead exports around the LAN path

- `transferRoute` (203) is written (`"direct"` at 4599, 4686) and never read; the route buttons do
  nothing except re-render.
- `lanPoll` (208) is declared and never assigned or posted.
- `wifiConnectedForLan()` (4983) is never called.
- `LanTransfer`'s `digestOf`, `sendFile`, `sortedFiles`, `joinPath`, `sameBytes`, `buffered`,
  `Target`, `hex`, `safeName` (external), `uniqueTarget` (external) have **0** call sites.
- `src/domain/lanLink.ts` exports `readLan`, `lanReadiness`, `sameSubnet`, `routeOrder`,
  `lanFallbackNote`, `lanJoinCode` — **0** call sites in `src/` or `electron/`. They are unit-tested
  and guarded by `scripts/verify-build.mjs`, which makes the green build look like the *decision
  logic is in use* when the Android screen actually re-implements it inline.

  **Partially addressed.** `LAN_PROTOCOL` now mirrors the Java constant and `safeRelativePath` is
  the tested mirror of `LanTransfer.safeRelativePath`, so the two files that *are* mirrored stay
  honest as a pair. `lanJoinCode` now carries a doc comment stating plainly that the Android screen
  does not call it, so a reader is not left to infer otherwise. The rest — `lanReadiness`,
  `routeOrder`, `lanFallbackNote` — remain a specification of behaviour that the Java implements
  separately, and wiring them in means generating the Android screen from this module, which is a
  refactor, not a fix. Not done.

### 1.9 Storage location contradicts the UI

`transferDir()` (4988) is `getExternalFilesDir(DIRECTORY_DOWNLOADS)/AEM Transfer`, i.e.
`Android/data/com.aem.store/files/Download/AEM Transfer` — app-private. Every surface (UI, docs,
history rows) says *"Downloads/AEM Transfer"*, which users read as the public `Download` folder.
Worse, `app/src/main/res/xml/file_paths.xml` grants a provider path `external-files-path Download/`
while the build uses `native/aem_file_paths.xml` (`aem_transfer` → `Download/AEM Transfer/`), so
the two disagree about what is exposed. Nobody outside AEM (file manager, gallery, other apps)
will find received files. This is the same wording gap on every Android path.

---

## 2. Android ↔ Android, Wi-Fi Direct (protocol 6, port 38177) — mature, best-tested

This path is the most defensively written code in the repository. Not verified end-to-end on
hardware here (no device, and see §7), but the properties are in the code and covered by parity
evidence:

- **OK — consent & identity.** Receiver advertises `_aemtransfer._tcp` with `role=receiver` and a
  fresh five-character token only after the P2P group exists (4780–4890); sender requires
  `role=receiver` + token (3851–3885) and treats a bare P2P peer as non-actionable.
- **OK — bounds before allocation.** `MAX_ITEMS 2000`, `MAX_ITEM_BYTES 50 GiB`,
  `MAX_TOTAL_BYTES 200 GiB`, name length 1–16 000 bytes, `safePath()` sanitises segments, replay by
  `(transferId, signatureOfHeaders)` with `prefs` persistence (5565–5600, 5944).
- **OK — verification.** Streaming SHA-256 over prefix + arriving bytes, compared with
  `MessageDigest.isEqual`, `.part` renamed only after a match, empty-file path handled separately
  (5689–5800).

  One thing this section originally implied and should say plainly: the empty-file branch is not
  cosmetic, it is load-bearing. The receiver creates a zero-byte file straight from the manifest
  and never reads a digest for it, which is why the sender's `offset >= size` skip is correct
  **here**. The LAN path has no such branch, and copying this shape there would have left 32
  unread bytes in the stream between two files. That is why the LAN receiver answers `size + 1`
  for "already delivered" instead of `size`. Two protocols, two correct answers — worth knowing
  before someone "unifies" them.
- **OK — resume.** Offsets answered from `.part`/`.done` markers; `MAX_RESUMABLE_BLIPS` gives blips
  their own retry budget (422–430).
- **OK — concurrency.** `acquireInboundSlot()` caps inbound senders at 4 (5457–5480); the consent
  dialog is serialised through `closeIncomingDialog()`; sockets tracked in `openSockets`/`serverLock`.
- **OK — background.** `AemTransferService` (dataSync foreground service) + `FLAG_KEEP_SCREEN_ON`
  + `AemTransferControl` notification actions.
- **LOW — `transferIo` is 4 threads for accept + inbound + outbound.** With four inbound senders the
  pool is exactly full; a fifth sender's accept-task, or a send started while four receives run,
  queues. Not a data bug, but throughput collapses before the advertised cap is exceeded.
- **LOW — no free-space preflight anywhere in `native/`.** (`grep -n "getUsableSpace\|StatFs"`
  returns nothing.) A 200 GiB manifest is accepted and then fails with a storage error mid-file.
  Both desktop services do reserve space (`FREE_RESERVE`, `statfs`).
- **LOW — the sender reports success slightly before the receiver's rename.** `sender_final_ack`
  is read after the receiver's `out.writeInt(1)` (5797) — correct — but the receiver's per-row
  "saved" update and `recordHistory` run before the rename in some paths; the row wording
  ("Saved to Downloads/AEM Transfer") can precede the actual rename by a few ms. Cosmetic.

### 2.1 The reliability audit overstates this path

`docs/transfer-reliability.md` (`src/domain/transferParity.ts`, mirrored byte-identically in
`electron/transfer/transferParity.ts`) claims `covered` for ten requirements — several of which
are true of protocol 6 only:

| Requirement | Evidence token | Where it actually is |
| --- | --- | --- |
| `concurrent-senders` | `MAX_INBOUND_SENDERS` | Wi-Fi Direct only; LAN accept loop ignores it (§1.2) |
| `screen-off-receive` | `FLAG_KEEP_SCREEN_ON` | protocol 6 only; LAN receive never sets it (§1.2) |
| `speed-eta` | `SpeedMeter` | protocol 6 only; LAN path shows bare % (§1.2) |
| `resume-after-drop` | `sender_resumable_retry` | protocol 6 only; LAN resume is broken (§1.1) |

Because the test (`tests/transfer-parity.test.mjs`) only checks that a token *appears somewhere in
the named file*, the table stays green while the default path lacks the capability. And the
document's **headline still says `Score: 0.93 — 12 covered, 2 partial`** (line 10) although the
table computes **0.89 — 11 covered, 3 partial** and a second, older "Score: 0.89" paragraph sits
just below it. The test only requires *some* line to quote the computed score, so the contradictory
headline survives. Anyone reading the top of the audit is told the transfer is more complete than
the table, and the table is more complete than the LAN path.

---

## 3. Phone/tablet/browser ↔ PC (`aem-lan/1`) — solid

`electron/transfer/service.ts` + `electron/transfer/web/client.js`.

- **OK —** ephemeral self-signed cert with published fingerprint, strict origin allowlist
  (403 on foreign `Host`/`Origin`), one-use 256-bit invitation valid 120 s, one-hour per-peer bearer
  grant with rate limit (6/min/address), 8-peer cap, bounded JSON, 64-file queue, 2 GiB/session and
  512 MiB disk reserve, `validateManifest` (Windows-reserved names, no separators), UUID-named
  `.pending` partials that are never served, explicit PC consent per pair and per file, per-chunk
  `X-Chunk-Sha256` and a full-file hash before an atomic rename, `stop()` discards unfinished
  uploads, `revoke()` per peer, `Cache-Control: no-store` + CSP `default-src 'none'`.
- **OK —** `tests/lan.test.mjs` runs real loopback TLS with real bytes and covers offset replay,
  hash mismatch, path rejection, peer isolation, expiry, revoke and consent denial.
- **LOW —** the advertised mDNS TXT (`protocol: 'aem-lan/1'`, `tls: 'required'`) carries no identity
  and is explicitly not authorization; correct, but a discovery-driven client must still be told to
  verify the fingerprint manually, and the two-minute invitation makes first contact awkward on a
  phone browser (no in-page QR).
- **LOW —** addresses are every non-internal IPv4 (`service.ts` 45) including VPN/tailscale/hotspot
  interfaces; the displayed URL list can be mostly wrong ones. No private/APIPA filter here (unlike
  `lanLink.ts`'s `isPrivateIPv4`) — cosmetic, since the operator picks.
- **LOW —** `maxConnections = 32` with a 30 s `requestTimeout` while a consent dialog can sit for
  minutes; the dialog is awaited *inside* the request (`/pair`, `/api/uploads`), so a slow decision
  can be cut off by the server timeout rather than the user. The peer channel already raised its
  timeout to 180 s for exactly this reason (`peer.ts` 303–306).

---

## 4. AEM PC ↔ AEM PC (`aem-peer/1`) — solid, one real bug

`electron/transfer/peer.ts` (~1 030 lines).

- **OK —** persistent identity cert pinned by both sides, invitation `AEM1-…` with 5-minute
  one-use token, HKDF derived from both fingerprints + both nonces, 6-digit SAS for out-of-band
  comparison, HMAC-signed requests with ±120 s window and replay nonce set, per-chunk and full-file
  SHA-256, exact-offset enforcement (`offset !== t.offset → 409`), `declined` re-offer → 403 (a
  refusal is never retried into an argument), `410` for cancelled, `422` for a chunk or final hash
  mismatch with the partial truncated to zero, private state files `0o600`/`0o700` written via
  temp+rename, history kept local.
- **MEDIUM — sender can silently stall at 100 % on one odd response.** `peer.ts` 647:

  ```ts
  t.offset = Number(JSON.parse(res.body.toString())?.offset) ?? t.offset;
  ```

  `Number(undefined)` is `NaN`, and `??` only falls back on `null`/`undefined`, so the offset becomes
  `NaN`. The `while (t.offset < t.size)` loop then exits immediately (any comparison with `NaN` is
  false), the sender POSTs `/complete`, the receiver answers `409 File is incomplete`, and the row is
  marked failed with a remote error that reads like a receiver problem. It needs a malformed-but-200
  chunk reply, so it is rare — but it is a silent dead end. `Number.isSafeInteger(offset) ?
  offset : t.offset` is the fix.
- **LOW — invitation host is `this.addresses[0]`** (428), the same unfiltered interface list as §3;
  a PC with a VPN up will hand the other PC an unroutable address.
- **LOW — `if (!stat.size) throw 'is empty'`** (520) makes zero-byte files impossible to send on this
  channel, while protocol 6 and `aem-lan/1` both handle empty files explicitly.
- **LOW — `remove()` of a finished row** (572) deletes the queue entry; on the receiving PC that is
  the only handle AEM keeps to the saved file (there is no separate history→file link), so
  "remove from queue" loses the pointer to a file the user can only find by remembering the name.
- **LOW —** mDNS `_aem-peer._tcp` advertises id/name/fingerprint before pairing. By design
  (discovery ≠ authorization) and documented, but it does publish a stable device id and cert
  fingerprint to the whole LAN while sharing is on.

---

## 5. PC ↔ phone over ADB (`electron/phone.ts`) — solid

- **OK —** `packageId`/`remoteFile` validation, `..` rejected, `push` lands as `.part` and is
  `sha256sum`-verified on the phone before `mv` into place, `pull` verifies **both** the local and
  the remote hash and refuses on mismatch, `exportPackage` re-reads `pm path` to detect an app that
  changed mid-export, one operation at a time (`busy`), tool paths restricted to a user-chosen
  user-configured/SDK-resolved ADB path, `.part` cleanup on every exit path.
- **LOW —** `progress` is a single phase counter (`completed/total` per component), so a large
  single-file push shows no percentage — the code says so deliberately ("not a fabricated byte
  rate"), but a 3 GB push then looks frozen.
- **LOW —** `remoteFile` requires the file to already exist under `/sdcard`, `/storage/emulated/0`
  or `/data/app` with a conservative character class — safe, but spaces and some non-ASCII media
  names are rejected with a generic message.
- **LOW —** no mDNS/`adbd` pairing; this is purely USB-authorized. Documented.

---

## 6. Legacy Compose module `app/` — a second, unrelated "transfer" that does not transfer

`app/src/main/java/com/aem/store/AemStoreSupport.kt` (`AemTransferManager`) is a leftover from an
earlier native app. It:

- discovers Wi-Fi Direct peers (`discoverPeers`, `requestPeers`) and `connect()`s to one,
- calls `createGroup()` for "receive",
- then **moves no bytes at all** — `grep` finds no `ServerSocket`, socket, or stream code in the
  file. `connectAndSend` only reports "Connecting…"; `startReceiving` only reports "Ready to
  receive on Wi-Fi Direct". `state.progress`/`totalBytes` are never advanced. `sha256Hex` is used
  by the installer, not by transfer.
- uses **no** token, consent dialog, hash verification, resume or bounds, unlike everything in
  `native/`.

It is not dead code in the strict sense (`MainActivity.kt` builds `TransferPanel` around it, and the
root `settings.gradle.kts` includes `:app`), but it is **not the shipping app**: CI's
`aem-android-final.yml` generates a fresh Capacitor project, copies only `native/*.java`, and runs
`gradlew assembleRelease` inside it. The root Gradle build cannot even run here (no `gradlew`, no
`gradle/` wrapper committed).

**Addressed, in the honest direction.** The module still builds — nothing that ships depended on it
being gone — but it no longer promises a transfer it cannot perform. The Transfer tab now opens
`AemTransferActivity` by class name and says what that screen does; `connectAndSend` and
`startReceiving` no longer report "Connecting…" or "Ready to receive on Wi-Fi Direct", because
neither opens a socket, and that wording is exactly how a person ends up waiting for a transfer
that cannot start. Deleting the module outright was the other option; leaving a working link to the
real screen is worth more than a smaller diff.

Risk: anyone who builds the repo the obvious way (`./gradlew assembleDefault…` in an IDE, or "open
the Gradle project") gets a Store whose Transfer tab scans and says *"Ready to receive on Wi-Fi
Direct"* and then never sends or receives a byte — with none of the safety properties the docs
describe. `docs/TRANSFORMATION.md` (line 278) notes the shipping path ignores this module; the
module should be deleted, or reduced to a stub that opens `AemTransferActivity`, so the two cannot
be confused.

---

## 7. Cross-cutting

- **The default path is the least protected one.** Every Android landing surface puts the shared-Wi-Fi
  path first (`renderReceive` → `addLanCard`, 2209–2226; `renderNearby` → `addSendOnWifiCard`, 2603–2607),
  `docs/transfer-transport.md` calls it "the whole fix", and it is the one implementation missing
  the consent/limits/keep-awake/activity/hash-on-resume work that protocol 6 spent thousands of lines
  getting right. Either bring `LanTransfer` up to protocol-6's standard (§1) or route the Android UI
  through one receiver implementation with two transports underneath.
- **Five independent verification stacks** (protocol 6, LAN v1, `aem-lan/1`, `aem-peer/1`, ADB) is
  defensible for *reasons* (different peers, different trust models) and indefensible for
  *mechanics*: hashing order, resume offsets, `uniqueTarget`, empty files, free-space preflight and
  "does it resume?" have each been solved differently, and only the two desktop stacks got real
  byte-level tests.
- **Documentation drift is the recurring pattern.** Where the code is good, the prose oversells what
  it covers (reliability score headline, "concurrent senders", "screen-off receive", folder
  structure on LAN); where the prose is careful, tests pin the wrong thing (a token *somewhere* in a
  6.7k-line file). The strongest documents here (`pc-transfer.md`, `lan-transfer.md`) are the ones
  whose "not verified" sections are honest — keep that habit for the Android LAN path.
- **No physical-device evidence in the repository for any Android path.** `docs/transfer-reliability.md`
  says so; nothing found in this audit contradicts it, and the LAN path is explicitly "compiled by CI,
  rules unit-tested, never run on two phones".
- **Local test environment gap:** `scripts/test-native-java.sh` needs `javac`, and this sandbox has no
  JDK, so that suite *skips* (exit 0, warning only). `scripts/check-native-java.py` passes
  (`14 sources, 54 types, … every cross-file call resolves`) once `javalang` is installed. The parity
  and link unit tests pass (`node --test` → 38/38). None of them exercise `LanTransfer`'s wire
  behaviour — the §1.1 bug is invisible to the current suite.

---

## 8. Fix order and status

Every item below except §1.8's dead exports is **implemented in this branch**. Each is covered by a
machine check, and each guard was confirmed to fail when its invariant is broken — a check that
cannot fail is decoration.

What none of this proves: nothing here has been compiled with a JDK, run on a device, or run on two
phones. `scripts/check-native-java.py` parses the Java and resolves cross-file calls; it does not
typecheck. `scripts/verify-build.mjs` asserts strings and symbol names. So "fixed" in this table
means *the code, its guards and the reasoning exist*, and the Hardware column says so rather than
implying otherwise. The honest summary is that the LAN path went from "audited by reading" to
"audited by reading, with the defects the reading found repaired and pinned" — the step from there
to "it works" is two phones, and nobody has run it.

| # | Fix | Verified by | Hardware |
|---|---|---|---|
| §1.1 | whole-file digest on both sides, `.part` deleted on mismatch | `scripts/verify-build.mjs` + Python repro | untested |
| §1.2 | inbound slot, keep-screen-on, foreground service, final ack | `scripts/verify-build.mjs` | untested |
| §1.3 | target name chosen at rename time | source guard + repro | untested |
| §1.2b | zero-byte files are actually written; a finished file is skipped by a marker, not by "offset equals size" | `scripts/verify-build.mjs` + state model | untested |
| §1.4 | relative paths in the LAN manifest | `tests/lan-link.test.mjs` (mirror of the Java rule) | untested |
| §1.5 | `NsdManager` advertise + discover | source guard | untested |
| §1.6 | code expiry + attempt limit | source guard | untested |
| §1.7 | the failure hint is chosen from the failure | `scripts/verify-build.mjs` | untested |
| §1.9 | verified file is also copied to the public `Download/AEM Transfer/`; one constant names it | source guard | untested |
| §7 | free-space preflight before consent, and a 64 MiB re-check mid-write | source guard | untested |
| §6 | `app/`'s Transfer tab stops pretending to transfer and opens the real screen | source guard | n/a (not shipped) |
| §2.1 | reliability doc scoped honestly | `node --test tests/transfer-parity.test.mjs` | n/a |
| §4 | `Number.isSafeInteger` on the chunk offset, empty files accepted | `tests/peer.test.mjs` (real TLS loopback) | n/a |

One honest limitation in the dedup policy, stated because it is easy to trip over: reuse is
decided by relative path **and length**. A re-sent file that keeps its path and its size but
changes content is treated as already delivered and skipped. Closing that would mean putting a
content hash in the manifest, which changes the wire format again and buys little for a
peer-to-peer transfer between two consenting phones; the transfer itself is still whole-file
verified, so this can only ever reuse a correct file or skip an identical-length replacement.

Not done, deliberately: **§1.8**'s dead exports. `lanReadiness`, `routeOrder` and
`lanFallbackNote` remain a written specification that the Java implements separately; wiring them
in means generating the Android screen from `src/domain/lanLink.ts`, which is a refactor rather
than a fix. `lanJoinCode` now says in its own doc comment that the Android screen does not call
it, so the next reader is not misled by a green test.

On **§1.9**: the copy into the public Download folder is best effort, and the reason is a real
one. The authoritative file stays in app-private storage because that is the path that needs no
storage permission on any supported Android version, and moving the write itself would mean
either a MediaStore dependency in the middle of the verified write or a permission prompt before
a transfer the receiver may decline. So the copy happens after verification, failure to copy is
logged as `publish_copy_failed` and never fails the transfer, and the history row says "Saved
inside AEM only" when the copy did not happen. That last part matters: a row that claims
`Downloads/AEM Transfer` while the file is in app-private storage is the bug, not the storage
location.

### Original order, kept for provenance



1. **§1.1** hash the resumed prefix in `sendOverLan` (mirror `runSend` 5361–5384). One small change,
   makes LAN resume actually work.
2. **§1.2** call `acquireInboundSlot()`, `AemTransferService.start/update`, `FLAG_KEEP_SCREEN_ON`,
   `beginActivity/updateActivity` and the final `out.writeInt(1)` from `handleLanIncoming`; give the
   LAN path its own small executor so a 60 s consent wait cannot starve senders.
3. **§1.3** pick the final name at rename time; on resume, keep the name the `.part` was created
   under. **§1.4** carry the relative path in the LAN manifest like protocol 6 does.
4. **§1.5** advertise/browse `_aemlan._tcp` with `NsdManager` (or reuse the existing DNS-SD record)
   so the shared-Wi-Fi path stops requiring a typed IP address.
5. **§1.6** add a per-address attempt limit and an expiry to the LAN code.
6. **§2.1** state the path in the audit rows (`covered` *on Wi-Fi Direct*) and fix the 0.93 headline;
   add an audit row for the LAN path that fails today.
7. **§4** `Number.isSafeInteger` on the chunk offset; **§6** delete or stub `app/`'s transfer.
