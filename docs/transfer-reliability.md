# Transfer reliability: AEM vs Xender

> Machine-checked source: `src/domain/transferParity.ts` (mirrored at
> `electron/transfer/transferParity.ts`), asserted by `tests/transfer-parity.test.mjs`.
> Every item marked **covered** below is looked up in the native sources by that test, so this
> page cannot claim a capability the code no longer has.

Last audited: 2026-12-01. AEM score: **0.68** (8 covered, 3 partial, 3 missing of 14).

## How Xender actually works

Xender is a Wi-Fi Direct app: one phone hosts a local link, the other joins, and bytes move
directly with no server and no internet. On Android it advertises up to 40 MB/s, a 5 GHz "High
Speed Mode", no file-size limit, and multi-receive on up to four devices. For phone↔PC it creates a
hotspot and serves a local web page that a browser opens by scanning a QR code; for iOS, which
cannot advertise or scan for Wi-Fi Direct services, the user joins the Android phone's hotspot by
hand and pairs inside the app.

Its documented weak points matter as much as its features, because they are the same failures any
nearby-transfer app hits: batch transfers of hundreds of small files or >10 GB sessions crash or
stall, speed drops to zero under cache/thermal pressure, the connection drops when the screen locks
or the app is backgrounded unless battery optimisation is disabled for Xender, and "cannot find the
phone" is a common support case. Xender's own guidance is to keep both screens on, disable battery
optimisation on both phones, stay within 30 cm, disable VPNs, and re-pair by QR when discovery
fails. LocalSend, an open-source peer, carries the same public trail — an Android bug titled
*"transfer fails when switching to another app or turning screen off"* ended in a foreground-service
fix — which is the same conclusion AEM reached for downloads.

## Where AEM stands

### Covered (parity or better)

| Area | Need | AEM |
|---|---|---|
| Discovery | The sender finds the receiving phone | DNS-SD `_aemtransfer._tcp` with a legacy peer-list fallback, re-requested every ~2.8 s. |
| Link | Either phone may host the link | A sender that Android makes group owner renegotiates twice instead of failing; a missing owner address is re-requested; a receiver accepts even when the sender owns the group. Xender hides this behind "keep both phones close". |
| Interruption | A dropped link resumes, not restarts | Same transfer id, receiver-answered committed offsets, two extra attempts for a link blip so it does not spend the budget meant for a broken transfer. |
| Interruption | A send survives the screen turning off | `FLAG_KEEP_SCREEN_ON` for the duration of a send plus a data-sync foreground service. |
| Background | An app download keeps going when AEM is not in front | Foreground service started before the first byte, partial wake lock released on every exit path, honest warning when Android refuses. |
| Throughput | Speed and time remaining, not just a bar | Smoothed byte rate on both directions; the notification and the app read the same row. |
| Consent | Nothing arrives without acceptance, and the claim is bounded | Session token advertised only while receiving, per-transfer accept, sanitised paths, SHA-256 before the file is moved into place. |
| Consent | A failure names the stage and the next action | Refused / timeout / link dropped / port busy / storage / declined each get their own sentence, and the reason is logged. Xender's answer is "keep phones close". |

### Partial

| Area | Gap | What the user sees |
|---|---|---|
| Discovery | No QR or manual-address fallback. | A phone whose discovery never works cannot be reached at all. Xender (phone↔PC), LocalSend and Quick Share all offer a manual or QR path. |
| Interruption | Receiving clears `KEEP_SCREEN_ON` outside a send. | A receive with the screen off relies on the foreground service alone; the app's own instructions still say "screens ON". |
| Throughput | Batches are bounded (2000 items) but untested at scale. | No published evidence for a 500-small-file or 10 GB run on hardware. |

### Missing

| Area | Gap | Why it matters |
|---|---|---|
| Throughput | No 5 GHz / band control. | The group uses whatever band Android picks. Xender's "High Speed Mode" pins 5 GHz, which is the difference between minutes and tens of minutes for a multi-GB file. |
| Throughput | One inbound sender at a time. | A second phone is refused with "another transfer is already in progress". Xender advertises four. |
| Interruption | The receiver cannot retry on its own. | It serves what the sender dials, so if the sender gives up the receive stalls until the sender starts again. Committed bytes are kept. |

## Verdict

**On the failure paths that make a transfer feel unreliable — the link role, a dropped connection,
the screen going off, and the process being backgrounded — AEM is at or above Xender's documented
behaviour, and its failure messages are considerably more honest.** Two of those (link role and
resume) are the exact class of bug that made this transfer look device-selective.

**AEM is not yet at parity on reach or raw throughput:** no manual/QR fallback when discovery
fails, no 5 GHz control, and a single inbound sender. Those are the three gaps to close, in that
order of user pain.

None of the above is hardware-verified. The claims rest on code and tests, not on two phones in a
room; `docs/transfer.md` lists the adb commands that would confirm each one on a real pair.

## What "at parity" would need

1. **QR / manual address fallback** — a receiver shows a code carrying its group address and port;
   the sender joins by typing or scanning it. This removes the discovery dependency that both
   Xender and LocalSend paper over.
2. **5 GHz group preference** — create the group with `WifiP2pConfig` band preference where the
   API level allows it, and fall back silently when it does not.
3. **Multi-sender receive** — accept more than one `incomingBusy` slot with a per-socket lock, and
   show one row per sender (the activity store already models per-attempt rows).
