# Transfer reliability vs Xender

An evidence-based audit of AEM's transfer path against the behaviour Xender ships, written to
answer one question honestly: *where would a user notice that this is not Xender yet?*

Read it as a ledger, not a brochure. Every `covered` row names real symbols in `where`, and
`tests/transfer-parity.test.mjs` fails the build if one of them disappears. Rows that need a
phone in hand say so instead of claiming a win.

**Score: 0.93 — 12 covered, 2 partial, 0 missing of 14.**

The first pass of this audit scored 0.68 with three missing items. What changed since: the
manual connect code, multi-sender receive, screen-off receive and receiver recovery are
implemented rather than merely described. What is still not true: the band is measured, not
chosen (see below), the large-batch row is unmeasured, and none of it has run on two physical
phones (see *Caveat*).

## Two claims that did not survive a compiler

The first version of this audit said the group was *requested* on 5180 MHz. The pull request
that actually compiled the Android sources proved that line could not build: `WifiP2pConfig`
has no `groupOperatingFrequency` field, and its only band control, `groupOwnerBand`, is a
hidden field with no public setter. Android's public Wi-Fi Direct API cannot ask for a band at
all, so "high speed mode" as Xender describes it is not something this app can switch on. The
claim was removed and the row now describes a **measurement**: read the band from the real
group, show 5 GHz or 2.4 GHz, and never say "high speed" for a link nobody observed on 5 GHz.

That correction is why this document is generated against a machine-readable ledger: prose that
flatters the code ages badly, and only a compiler settles it.

| # | Requirement | State | What the code does |
|---|---|---|---|
| 1 | The sender finds the receiving phone without a fallback that assumes identical ROMs | covered | DNS-SD service discovery plus a legacy Wi-Fi Direct peer fallback; discovery is re-requested every ~2.8 s and the peer list is kept when TXT records are slow. |
| 2 | When discovery fails, the user can still connect without scanning again | covered | A receiving phone shows a connect code (address, port and its live session token) with Copy/Share, and the sender can enter or paste it to dial directly, skipping discovery entirely. There is no camera scanner: the code is copied or typed, which avoids a camera permission for a code that is a few characters long. |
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
