/**
 * Can two phones even talk to each other right now?
 *
 * Every failure in this file is one that looked like "the transfer does not work":
 * the receiving phone shows "Listening", both screens look healthy, and the sender
 * silently dials an address that cannot reach the other phone. The rules are pure so
 * they can be tested without two devices.
 *
 * The important fact: a Wi-Fi Direct group is a private network between its members.
 * The group owner is always on 192.168.49.1; a phone that has not joined that group
 * is on a *different* network and cannot open a socket to it, no matter what it types.
 * So a connect code is only useful when the sender is already on the receiver's link,
 * and "dial the address from the code" is the wrong first move when it is not.
 */

export type OctetCheck = {ok: true} | {ok: false; reason: string};

/** Why an address cannot be dialled. Empty string means it can (or may be able to). */
export function addressProblem(value: string | null | undefined): string {
  const address = String(value || '').trim();
  if (!address) return 'The receiving phone has not published an address yet. Wait for Wi-Fi Direct to finish, then try again.';
  const parts = address.split('.');
  if (parts.length !== 4) return 'The address on this phone is not an IPv4 address.';
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part) || Number(part) > 255) return 'The address on this phone is not an IPv4 address.';
  }
  if (address === '0.0.0.0') return 'The receiving phone has no address yet. Wait a moment and copy a fresh code.';
  if (address === '255.255.255.255') return 'That is a broadcast address, not a phone.';
  return '';
}

/** 169.254.x.x is what Android assigns when no DHCP server answered. */
export function isLinkLocal(address: string | null | undefined): boolean {
  return String(address || '').trim().startsWith('169.254.');
}

/**
 * The address a receiver publishes. A link-local address is never useful to another
 * phone, so it is reported as "no address" rather than printed as if it worked.
 */
export function handoffAddress(groupOwnerAddress: string | null | undefined, fallback: string | null | undefined): string {
  for (const candidate of [groupOwnerAddress, fallback]) {
    const address = String(candidate || '').trim();
    if (addressProblem(address)) continue;
    if (isLinkLocal(address)) continue;
    return address;
  }
  return '';
}

/** What the receiver should say about its own address, so a dead code is not shown. */
export function receiverAddressNote(address: string): string {
  const problem = addressProblem(address);
  if (problem) return problem;
  if (isLinkLocal(address)) return 'This phone is on a link-local address. Android has not finished the Wi-Fi Direct group; wait a moment.';
  return '';
}

/**
 * The sender's honest options. `direct` means a socket to that address may work right
 * now, which is only true on the same Wi-Fi Direct group. `join` means the sender must
 * become a member of the receiver's group first, and only the receiver's owner address
 * can be used for that.
 */
export interface CodePlan {
  address: string;
  /** A socket dial can work immediately. */
  direct: boolean;
  /** The sender has to join the receiver's group before dialling. */
  needsJoin: boolean;
  /** Why the direct route is not available, for the screen. */
  note: string;
}

export function planCodeRoute(token: {address: string}, senderOnSameLink: boolean): CodePlan {
  const address = String(token.address || '').trim();
  const problem = addressProblem(address);
  if (problem) return {address, direct: false, needsJoin: false, note: problem};
  if (isLinkLocal(address)) {
    return {
      address,
      direct: false,
      needsJoin: true,
      note: 'That address is link-local, so this phone has to join the other phone’s Wi-Fi Direct group first.',
    };
  }
  if (!senderOnSameLink) {
    return {
      address,
      direct: false,
      needsJoin: true,
      note: 'You are not on the other phone’s Wi-Fi Direct link, so it cannot be dialled directly. AEM will join it first.',
    };
  }
  return {address, direct: true, needsJoin: false, note: ''};
}

/**
 * The receiver's own report of whether a sender can reach it. A server that is bound
 * is not the same as a server that is reachable: without a group there is no network
 * between the phones at all.
 */
export interface ReceiverState {
  serverBound: boolean;
  receiving: boolean;
  /** An IPv4 address this phone can offer, or '' when it has none. */
  address: string;
  /** True when this phone owns or has joined a Wi-Fi Direct group. */
  inGroup: boolean;
}

export interface ReceiverReadiness {
  reachable: boolean;
  /** Shown on the receive card. Always says what is missing, never a dead "Listening". */
  headline: string;
  detail: string;
}

export function receiverReadiness(state: ReceiverState): ReceiverReadiness {
  if (!state.receiving) {
    return {reachable: false, headline: 'Not receiving', detail: 'Tap Start receiving so the other phone can find this one.'};
  }
  if (!state.serverBound) {
    return {reachable: false, headline: 'Receiver is not open', detail: 'The listening socket is closed. Tap Rebind receiver, then try again.'};
  }
  const problem = addressProblem(state.address);
  if (problem) {
    return {reachable: false, headline: 'No address yet', detail: problem};
  }
  if (!state.inGroup) {
    return {
      reachable: false,
      headline: 'Waiting for the Wi-Fi Direct group',
      detail: 'Android has not finished forming the group, so the address below cannot be reached from another phone yet.',
    };
  }
  return {reachable: true, headline: 'Reachable at ' + state.address, detail: 'Another phone on this link can open ' + state.address + '.'};
}

/**
 * Why a short code is better than a long one.
 *
 * The first version encoded address, port, token and name as one `aem1:…` line: long
 * enough that nobody types it and that a share sheet or a scanner prefix breaks it.
 * A phone does not need to be told the port (it is constant), the name (the receiver
 * introduces itself in the handshake) or a long token (the group is already encrypted
 * by Wi-Fi Direct and only members of the group can reach the port). Five characters
 * are enough to reject a misdialled phone without being untypeable.
 */
export const SHORT_CODE_LENGTH = 5;

/** Crockford base32 without I, L, O and U: no letter that reads as a digit. */
export const SHORT_CODE_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';

/** Codes that would make a person think something went wrong. */
const RESERVED_CODES = new Set(['00000', '11111', '12345', 'ABCDE', 'AAAAA', '99999']);

export function normaliseCode(raw: string | null | undefined): string {
  return String(raw || '')
    .toUpperCase()
    .replace(/[\s-]/g, '')
    // A person reading a code back can confuse these; accept the digit form.
    .replace(/O/g, '0')
    .replace(/[IL]/g, '1')
    .replace(/U/g, 'V');
}

export function isValidShortCode(raw: string | null | undefined): boolean {
  const code = normaliseCode(raw);
  if (code.length !== SHORT_CODE_LENGTH) return false;
  for (const character of code) if (!SHORT_CODE_ALPHABET.includes(character)) return false;
  return !RESERVED_CODES.has(code);
}

/** Space the code out for reading aloud: "K7M2Q" -> "K7 M2 Q". */
export function formatCode(raw: string | null | undefined): string {
  const code = normaliseCode(raw);
  if (code.length !== SHORT_CODE_LENGTH) return code;
  return code.slice(0, 2) + ' ' + code.slice(2, 4) + ' ' + code.slice(4);
}

/** How long a code stays valid. Rotating it is the receiver's "someone peeked" button. */
export const CODE_LIFETIME_MS = 5 * 60 * 1000;

export function codeExpired(issuedAt: number, now: number): boolean {
  if (!Number.isFinite(issuedAt) || issuedAt <= 0) return true;
  return now - issuedAt > CODE_LIFETIME_MS;
}

/**
 * What to tell the sender after a failed dial, keyed by the stage that failed. The
 * old behaviour blamed distance for everything; these say which phone must act.
 */
export function dialFailureHint(stage: 'no_address' | 'not_on_link' | 'refused' | 'timeout' | 'no_server'): string {
  switch (stage) {
    case 'no_address':
      return 'The receiving phone has no address to dial yet. Wait for "Reachable at" to appear there.';
    case 'not_on_link':
      return 'These phones are not on the same Wi-Fi Direct link, so they cannot see each other. AEM will try to join the receiver’s link.';
    case 'refused':
      return 'The other phone refused the connection. Check that Receive is still on and that its code has not expired.';
    case 'timeout':
      return 'The address did not answer. On the receiving phone, check the "Reachable at" line, then tap Re-observe on this screen.';
    case 'no_server':
      return 'The other phone answered but nothing is listening on the transfer port. On that phone, tap Stop receiving and then Start receiving.';
  }
}
