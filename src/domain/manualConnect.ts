/**
 * Connecting two phones when discovery never finds the other one.
 *
 * This closes the largest gap in the reliability audit: if DNS-SD never delivers
 * the receiver's record, the transfer used to be impossible. Xender, LocalSend and
 * Quick Share all let a person connect without discovery — a code, an address, or a
 * hotspot — and so does this.
 *
 * The handoff is a small text token. It is only useful to another AEM on the same
 * Wi-Fi Direct link, because it carries the receiver's session token (which is only
 * advertised and only accepted while that phone is receiving) and the group address.
 * It is not a password: whoever can read the code is already on the link.
 *
 * Everything here is pure so the parsing and the band policy are tested without a
 * camera or two phones.
 */

/** How the sender was told where to connect. */
export type ManualMethod = 'qr' | 'text';

/** A receiver's connect handoff. */
export interface ReceiverToken {
  version: 1;
  /** Wi-Fi Direct group owner address the sender should dial. */
  address: string;
  port: number;
  /** The receiver's live session token; expired the moment receiving stops. */
  token: string;
  /** Human-readable receiver name, for confirming the right phone. */
  name: string;
}

/** The prefix that makes a token recognisable in a scanned code or a pasted string. */
export const TOKEN_PREFIX = 'aem1';

/** Characters an IPv4 dotted quad can use, for a cheap pre-check. */
const IPV4 = /^\d{1,3}(?:\.\d{1,3}){3}$/;

export function isValidAddress(value: string): boolean {
  const trimmed = String(value || '').trim();
  if (!IPV4.test(trimmed)) return false;
  // 0.0.0.0 and the limited-broadcast address are never a peer.
  return trimmed.split('.').every((part) => Number(part) <= 255) && trimmed !== '0.0.0.0' && trimmed !== '255.255.255.255';
}

/** A token has to be long enough to be unguessable and short enough to scan. */
export function isValidToken(value: string): boolean {
  const trimmed = String(value || '').trim();
  return /^[A-Za-z0-9_-]{16,128}$/.test(trimmed);
}

/**
 * Build the text a receiver shows (and a QR encodes). Values are escaped so a
 * device name with a colon cannot forge another field.
 */
export function encodeToken(token: Omit<ReceiverToken, 'version'>): string {
  const name = String(token.name || '').replace(/[\r\n:"]/g, ' ').trim().slice(0, 40) || 'AEM phone';
  const address = String(token.address || '').trim();
  const port = Number(token.port) || 0;
  return `${TOKEN_PREFIX}:${address}:${port}:${String(token.token || '').trim()}:${name}`;
}

/**
 * Parse a scanned/pasted handoff. Returns null rather than guessing: a partial code
 * must lead to "that code is not valid", never to dialling a random address.
 */
export function parseToken(raw: string | null | undefined): ReceiverToken | null {
  const text = String(raw || '').trim();
  if (!text) return null;
  // Tolerate the prefixes QR scanners and share sheets add.
  const cleaned = text.replace(/^.*?(?=aem1:)/, '');
  const parts = cleaned.split(':');
  if (parts.length < 4 || parts[0] !== TOKEN_PREFIX) return null;
  const address = parts[1].trim();
  const port = Number(parts[2]);
  const token = (parts[3] || '').trim();
  // The name may itself contain separators; keep everything after the token.
  const name = parts.slice(4).join(':').trim() || 'Nearby phone';
  if (!isValidAddress(address)) return null;
  if (!Number.isInteger(port) || port < 1024 || port > 65535) return null;
  if (!isValidToken(token)) return null;
  return {version: 1, address, port, token, name};
}

/**
 * The address to show in a handoff. Prefer the group owner address, because that is
 * the route the sender's socket will actually take; fall back to the local Wi-Fi
 * address when Android has not published one yet.
 */
export function handoffAddress(groupOwnerAddress: string | null | undefined, localWifiAddress: string | null | undefined): string {
  const owner = String(groupOwnerAddress || '').trim();
  if (isValidAddress(owner) && owner !== '0.0.0.0') return owner;
  const local = String(localWifiAddress || '').trim();
  if (isValidAddress(local) && local !== '0.0.0.0') return local;
  return '';
}

/** What to tell the sender when a code cannot be used yet. */
export function tokenProblem(token: ReceiverToken | null): string {
  if (!token) return 'That code is not an AEM transfer code. Check the code on the receiving phone and try again.';
  return '';
}

/**
 * Band preference for the group. Xender pins 5 GHz in "High Speed Mode"; AEM asks
 * for it when both phones are new enough, and quietly takes 2.4 GHz otherwise.
 *
 * `groupOperatingFrequency` needs API 29. Above that, a value in the 5 GHz band is
 * requested; the framework may still choose otherwise, so this is a preference and
 * the caller must not treat 2.4 GHz as an error.
 */
export const FIVE_GHZ_MIN_SDK = 29;

export interface BandChoice {
  /** Frequency to request, or 0 for "let Android decide". */
  frequency: number;
  /** True when 5 GHz was requested. */
  requested: boolean;
  /** Why 2.4 GHz or the default was kept, for the log and the UI note. */
  reason: 'api_too_old' | 'requested' | 'unsupported';
}

export function chooseBand(sdkInt: number, preferFast: boolean, wifiSupports5GHz: boolean): BandChoice {
  if (!preferFast) return {frequency: 0, requested: false, reason: 'unsupported'};
  if (sdkInt < FIVE_GHZ_MIN_SDK) return {frequency: 0, requested: false, reason: 'api_too_old'};
  if (!wifiSupports5GHz) return {frequency: 0, requested: false, reason: 'unsupported'};
  return {frequency: 5180, requested: true, reason: 'requested'};
}

/** One line that promises only what the band choice actually delivered. */
export function bandLabel(choice: BandChoice, actualFrequency: number): string {
  if (actualFrequency >= 4900 && actualFrequency <= 5925) return '5 GHz link · high speed';
  if (actualFrequency > 0) return '2.4 GHz link';
  if (choice.requested) return '5 GHz requested';
  if (choice.reason === 'api_too_old') return 'High speed mode needs Android 10+';
  return 'Band chosen by Android';
}
