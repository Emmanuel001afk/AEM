# Why AEM used Wi-Fi Direct, and what it uses now

This page answers the question directly: **what does the other app use, what did AEM use, and
why did AEM pick the harder one?** It is written after a field report, not before it.

## Short answer

AEM used **Wi-Fi Direct only**. It now uses **the Wi-Fi network both phones are already on** as
the default, and keeps Wi-Fi Direct as the fallback for when there is no shared network.

That change is the whole fix. The rest of the transfer code was not wrong; it was attached to the
one transport that needs Android to build a private network between two phones before a byte can
move.

## What Wi-Fi Direct actually requires

Wi-Fi Direct (Wi-Fi P2P) is a real technology, and it is genuinely good at one thing: transferring
when there is no Wi-Fi network to share. But to get there, the operating system has to:

1. scan for peers and match a service record (DNS-SD) between the two apps;
2. **form a group** — a private network with a single owner;
3. **decide which phone is the owner** and make the other one join it;
4. publish the owner's address (`192.168.49.1`) and hand it to the app that wants to dial it.

Every step is asynchronous and none is controllable from an app; `groupOwnerIntent` is a *hint*
that several ROMs ignore. That is why the same build worked in one direction and failed in the
other, why a listed phone could be unsendable, and why a phone could sit on "Listening" while
nothing on any network could reach it. None of that is a bug in the transfer; it is the cost of the
transport.

## What the simple path needs

If both phones are on the same Wi-Fi network — a home router, an office network, or one phone's
hotspot — they already share a subnet. There is no group to form, no owner to negotiate and no
join. One phone opens a socket to the other's address and sends the bytes. That is the entire
protocol, and it is what the "simple" transfer apps do by default.

AEM now does that first:

- **Receive → On this Wi-Fi**: one tap, the phone says *Reachable at 192.168.49.1* and shows a
  five-character code.
- **Send → On this Wi-Fi**: type the address and the code. No pairing, no group, no
  "waiting for the Wi-Fi Direct group".
- **Wi-Fi Direct stays** under it, clearly labelled *no network needed*, for the case that
  actually needs it: two phones with nothing in common.

## What is the same on both paths

The simple network is not a reason to trust the peer more. Both paths require:

- a session code only shown while Receive is on, rotated every time it arms;
- explicit acceptance on the receiving phone before any file is created;
- a **SHA-256 per file**, verified before a file is renamed into place;
- committed offsets, so a dropped link **resumes** instead of restarting;
- bounded names, sizes and counts, and a destination that cannot be escaped.

## About the code

Five characters (`K7 M2 Q`) from an alphabet without I, L, O or U, so nothing reads as a digit.
Lower case, spaces and dashes are accepted, and O/I/L/U are read as 0/1/1/V. The code is a session
token: it proves the sender reached the phone that is showing it. It is deliberately **not** a
route — a code cannot make a phone reachable that is not on the same network. That was the flaw in
the long `aem1:address:port:token:name` version, which was both too long to type and unable to
work from a phone that was not already on the receiver's link.

## Honest limits

- Two phones on **different** networks (one on mobile data, one on Wi-Fi) cannot use the simple
  path. Nothing can bridge that without a server, and AEM has none: use Wi-Fi Direct.
- Some routers isolate clients from each other ("AP isolation", common on guest networks). The
  simple path will time out there; the screen says so and offers Wi-Fi Direct.
- A public IPv4 address is never dialled. Only `10/8`, `172.16/12` and `192.168/16`.
- A self-assigned address (`169.254.x.x`, what Android uses when DHCP never answered) is never
  shown as reachable.

## Not verified

The LAN path is compiled by CI and its rules are unit-tested, but **no LAN transfer has been run on
two physical phones yet**. The log markers to look for are `lan_server_listening`, `lan_send_start`,
`lan_item_saved`, `lan_transfer_complete`, `lan_code_mismatch` and `lan_send_failed`.
