# Transfer reliability vs Xender

An evidence-based audit of AEM's transfer path against the behaviour Xender ships, written to
answer one question honestly: *where would a user notice that this is not Xender yet?*

Read it as a ledger, not a brochure. Every `covered` row names real symbols in `where`, and
`tests/transfer-parity.test.mjs` fails the build if one of them disappears. Rows that need a
phone in hand say so instead of claiming a win.

**Score: 0.89 — 11 covered, 3 partial, 0 missing of 14.**

This headline used to read 0.93 / 12 covered, which never matched the table below it: the table
has always computed 0.89 with three partial rows. The discrepancy is now resolved downward rather
than upward, because the missing credit was earned by reading code, not by running it.

The first pass scored 0.68 with three missing items. What changed since: the manual connect code,
multi-sender receive, screen-off receive and receiver recovery are implemented rather than merely
described. The score then went *down* from a claimed 0.93 because a field report from real hardware
was believed over a passing test: the manual/QR fallback was counted as covered while the phone in
the person's hand could not connect with it. That row is partial now, and the audit says what the
feature can and cannot do.

**Scope caveat for rows 12, 7, 9 and 4.** Those four — concurrent senders, screen-off receive,
speed/ETA, and resume-after-drop — are verified against the Wi-Fi Direct path (protocol 6,
`AemTransferActivity`), which is where their symbols live. The shared-Wi-Fi LAN path
(`LanTransfer`, port 38178) was, until this pass, missing the inbound slot, the keep-screen-on
flag, the foreground service and the final acknowledgement that make them true; that gap is now
closed and the LAN path carries the same guards, but no row here should be read as "true on every
channel" until someone runs the LAN path on two phones.

## Field report: "the transfer which is meant to transfer does not transfer"

Reported from two real phones, and every one of these is a different bug:

1. **This phone can see the other one but cannot send.** The peer card for a device whose
   DNS-SD TXT record never arrived showed "Waiting" with a *disabled* Send button and nothing to
   do next. Fixed: that card now reads "AEM could not read this phone's record" and offers **Use
   code**; tapping anywhere on the card acts too.
2. **The other phone cannot see this one at all.** The receiver advertised its record *before*
   creating the Wi-Fi Direct group, and the framework drops a local service added before the group
   exists on several ROMs. It is now advertised when the group really exists, with a retry, and
   the receiver polls for its own group instead of relying on a callback some ROMs skip.
3. **The code "is too long and does not work at all".** Both halves were true. The code was a
   40-character `aem1:address:port:token:name` line nobody types, and it could never work from a
   phone that was not on the receiver's Wi-Fi Direct group, because that address is not reachable
   from another network. It is now **five characters** (`K7 M2 Q`), it names the phone instead of
   routing to it, and it is only offered where it can work.
4. **"Listening" was shown when nothing could reach the phone.** The receive card now says
   **Reachable at <address>**, **No address yet**, or **Waiting for the Wi-Fi Direct group**, and a
   failed group creation no longer leaves a stopped receiver looking ready.

| # | Requirement | State | What the code does |
|---|---|---|---|
| 1 | The sender finds the receiving phone without a fallback that assumes identical ROMs | covered | DNS-SD service discovery plus a legacy Wi-Fi Direct peer fallback; discovery is re-requested every ~2.8 s and the peer list is kept when TXT records are slow. |
| 2 | When discovery fails, the user can still connect without scanning again | partial | A receiving phone shows a five-character code (its live session token) and a "Reachable at" line; a listed phone whose AEM record never arrived offers "Use code" instead of a disabled Send button, and a typed code replaces the missing token. What a code cannot do is route around Wi-Fi Direct: a phone that has not joined the receiver’s group cannot reach its address at all, so there is still no fallback for two phones whose Wi-Fi Direct never forms a group. |
| 3 | Either phone may end up hosting the link | covered | A sender that Android makes the group owner renegotiates twice instead of failing, a missing owner address is re-requested, and a receiver accepts even when the sender owns the group. |
| 4 | A dropped link resumes instead of restarting the file | covered | The sender retries with the same transfer id; the receiver answers with committed offsets and the sender continues from them. A link blip gets two extra attempts so it does not spend the budget meant for a broken transfer. |
| 5 | The receiving side can recover without restarting the whole flow | covered | While listening, the receive screen offers "Re-offer to phones" (rotates the token and re-advertises, so a stale code is replaced) and "Rebind receiver" (recreates the server socket if the port was lost). Committed bytes are kept, so the next sender resumes. |
| 6 | A transfer survives the screen turning off | covered | The screen is kept awake for the duration of a send (FLAG_KEEP_SCREEN_ON), the receiving session runs in a data-sync foreground service, and the service is refreshed from the shared row so the OS does not freeze the process. |
| 7 | A receive survives the screen turning off | covered | The screen is held awake for the duration of an inbound transfer as well as a send, and the receive session itself runs in a data-sync foreground service so the process survives the screen turning off. |
| 8 | An app download keeps running when AEM is not in front | covered | A data-sync foreground service starts before the first byte, a partial wake lock is held for the download and released on every exit path, and an honest warning is shown if Android refuses the service. |
| 9 | Progress shows speed and time remaining, not just a bar | covered | A smoothed byte rate is shown for both send and receive; the shared row carries percent, bytes and stage so the notification and the app agree. |
| 10 | The link uses the faster 5 GHz band when both phones support it | partial | AEM cannot ask Android for a band: WifiP2pConfig exposes no public band control (groupOwnerBand is a hidden field, and a groupOperatingFrequency field does not exist), so Xender-style "high speed mode" is not reachable through the public API. What AEM does is measure: the band is read from the real group on API 29+, the screen reports 5 GHz or 2.4 GHz, and it never says "high speed" for a link it has not seen on 5 GHz. Older phones report that the band is only visible on Android 10+. |
| 11 | A batch of many files does not crash or stall | partial | Up to 2000 items per transfer with bounded names and sizes, streamed item by item with a per-file row and per-file resume. There is still no published evidence of a 500-small-file or 10 GB run on hardware, so this stays partial until someone measures it. |
| 12 | More than one phone can send at the same time | covered | Up to four phones may send at once, each with its own slot, row and socket; the accept dialog is serialized so two prompts cannot stack. |
| 13 | Nothing is received without the receiver accepting it, and the claim is bounded | covered | A session token is required and only advertised while receiving, the receiver accepts per transfer, paths are sanitised, and every file is SHA-256 verified before it is moved into place. |
| 14 | A failure names the stage and the next action instead of blaming distance | covered | Refused / timeout / link dropped / port busy / storage / declined each get their own sentence and action, and the reason is logged for a bug report. |

## Caveat

This is a code audit. `check-native-java.py` type-checks cross-file Java calls without a
compiler, and the domain layer is unit-tested, but **no build of this app has been run on
hardware by these checks**. Band selection, four concurrent senders and a screen-off receive
are the three most likely to behave differently on a real pair of phones, and therefore the
three a device run should attack first.

On a device, `adb logcat -d -v time -s AEM_TRANSFER_TIMING:I` prints the markers this audit
relies on: `p2p_group_info`, `group_band`, `receiver_reoffered`, `receiver_rebound`,
`receiver_accepted_as_client`, `sender_group_renegotiate`, `sender_resumable_retry`,
`sender_manual_code`.
