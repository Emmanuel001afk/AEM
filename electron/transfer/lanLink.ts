/**
 * The simple path: two phones already on the same Wi-Fi.
 *
 * This exists because Wi-Fi Direct is the wrong first choice for most people. It
 * needs a private group that Android forms for us, the group has one owner, the other
 * phone joins it, and every step of that is invisible and ROM-specific — which is why
 * "I can see the phone but cannot send" was possible at all.
 *
 * When both phones are on the same Wi-Fi network, none of that is needed: they already
 * share a subnet, so one opens a socket and the other answers. That is what LocalSend
 * and every other "simple" transfer app does. This module holds the rules that decide
 * whether the simple path is available, which address to broadcast to, and what to say
 * when it is not — pure, so it can be tested without two phones.
 */

/** The port the LAN receiver listens on. Distinct from the Wi-Fi Direct port so a
 *  phone can be on a P2P group and a Wi-Fi network at once without a conflict. */
export const LAN_PORT = 38178;

/** mDNS/DNS-SD service type advertised on the Wi-Fi network. */
export const LAN_SERVICE_TYPE = '_aemlan._tcp';

/** Protocol version carried in the LAN handshake. 2 = the receiver verifies the whole
 *  file (including the prefix already on disk) and the manifest carries a relative path. */
export const LAN_PROTOCOL = 2;

/**
 * Private IPv4 ranges. These are the only addresses a LAN transfer may use: a public
 * address is either a mistake or a router hairpin, and dialling it would send the file
 * through infrastructure we did not intend.
 */
const PRIVATE_RANGES: Array<[string, number]> = [
  ['10.', 8],
  ['172.', 12],
  ['192.168.', 16],
];

export function isPrivateIPv4(value: string | null | undefined): boolean {
  const address = String(value || '').trim();
  const parts = address.split('.');
  if (parts.length !== 4) return false;
  for (const part of parts) if (!/^\d{1,3}$/.test(part) || Number(part) > 255) return false;
  const [a, b] = parts.map(Number);
  if (a === 10) return true;
  if (a === 172 && b >= 16 && b <= 31) return true;
  if (a === 192 && b === 168) return true;
  return false;
}

/** 169.254.x.x is assigned when DHCP never answered: no other phone can reach it. */
export function isSelfAssigned(value: string | null | undefined): boolean {
  return String(value || '').trim().startsWith('169.254.');
}

export interface LanReading {
  /** The phone's IPv4 on the Wi-Fi network, or '' when it has none. */
  address: string;
  /** True when this address can be reached by another device on the same network. */
  usable: boolean;
  /** Why not, when `usable` is false. */
  reason: '' | 'no_wifi' | 'no_address' | 'self_assigned' | 'not_private';
}

export function readLan(address: string | null | undefined, wifiConnected: boolean): LanReading {
  const value = String(address || '').trim();
  if (!wifiConnected) return {address: '', usable: false, reason: 'no_wifi'};
  if (!value) return {address: '', usable: false, reason: 'no_address'};
  if (isSelfAssigned(value)) return {address: value, usable: false, reason: 'self_assigned'};
  if (!isPrivateIPv4(value)) return {address: value, usable: false, reason: 'not_private'};
  return {address: value, usable: true, reason: ''};
}

/**
 * What the LAN path is or is not ready for. The point of this type is that "not ready"
 * always names the reason, because the old receive screen said "Listening" while
 * nothing on the network could reach it.
 */
export interface LanReadiness {
  ready: boolean;
  /** Shown above the address. */
  headline: string;
  /** One sentence that says what to do next. */
  detail: string;
}

export function lanReadiness(reading: LanReading, serverBound: boolean): LanReadiness {
  if (reading.reason === 'no_wifi') {
    return {
      ready: false,
      headline: 'Not on Wi-Fi',
      detail: 'Both phones must be on the same Wi-Fi network. Turn Wi-Fi on and join one, or use Wi-Fi Direct instead.',
    };
  }
  if (reading.reason === 'self_assigned') {
    return {
      ready: false,
      headline: 'Wi-Fi has no address yet',
      detail: 'This phone has a self-assigned address (' + reading.address + '), which no other device can reach. Wait for Wi-Fi to finish connecting.',
    };
  }
  if (reading.reason === 'no_address') {
    return {
      ready: false,
      headline: 'No Wi-Fi address',
      detail: 'Wi-Fi is on but this phone has no IPv4 address. Reconnect to the network, or use Wi-Fi Direct.',
    };
  }
  if (reading.reason === 'not_private') {
    return {
      ready: false,
      headline: 'Not a private network',
      detail: 'AEM only transfers over a private network. On a shared or public network, use Wi-Fi Direct instead.',
    };
  }
  if (!serverBound) {
    return {
      ready: false,
      headline: 'Receiver is not open',
      detail: 'The LAN listening socket is closed. Tap Start receiving again.',
    };
  }
  return {
    ready: true,
    headline: 'Reachable on this Wi-Fi',
    detail: 'Another phone on the same Wi-Fi can reach ' + reading.address + ':' + LAN_PORT + ' without Wi-Fi Direct.',
  };
}

/**
 * Whether the two phones are plausibly on the same network. This cannot be proven
 * without traffic, so it is a hint used to choose the order to try, never a promise.
 * A private /24 is the common case for a phone hotspot and most home routers.
 */
export function sameSubnet(a: string, b: string): boolean {
  if (!isPrivateIPv4(a) || !isPrivateIPv4(b)) return false;
  const left = a.split('.');
  const right = b.split('.');
  return left[0] === right[0] && left[1] === right[1] && left[2] === right[2];
}

/**
 * The order to attempt. The simple LAN path goes first whenever this phone is on a
 * private Wi-Fi address; Wi-Fi Direct stays as the fallback for when there is no shared
 * network. `directOnly` exists for the user who explicitly wants the private link.
 */
export type Route = 'lan' | 'wifi-direct';

export function routeOrder(reading: LanReading, preferDirect: boolean): Route[] {
  if (preferDirect) return ['wifi-direct', 'lan'];
  if (reading.usable) return ['lan', 'wifi-direct'];
  return ['wifi-direct'];
}

/** What to say when the LAN attempt fails and Wi-Fi Direct is next. */
export function lanFallbackNote(reason: 'refused' | 'timeout' | 'wrong_network'): string {
  switch (reason) {
    case 'refused':
      return 'The other phone answered but refused the LAN transfer. Check that its Receive screen is on, or switch to Wi-Fi Direct.';
    case 'timeout':
      return 'No answer on this Wi-Fi network. Both phones must be on the same network; if they are not, use Wi-Fi Direct.';
    case 'wrong_network':
      return 'These phones are not on the same network. Join the same Wi-Fi, or use Wi-Fi Direct.';
  }
}

/**
 * The relative path a received file may be written to. Mirrors
 * `LanTransfer.safeRelativePath`: `..`, empty segments and control characters are
 * dropped, and segment separators are normalised, so a hostile sender cannot escape
 * the transfer folder. An empty result means the entry must be refused.
 */
export function safeRelativePath(raw: string | null | undefined): string {
  const value = String(raw ?? '').replace(/\\/g, '/');
  return value
    .split('/')
    .map((segment) =>
      segment
        .replace(/[\x00-\x1f]/g, '')
        .replace(/[\\:*?"<>|]/g, '_')
        .trim()
        .slice(0, 120),
    )
    .filter((segment) => segment && segment !== '.' && segment !== '..')
    .join('/');
}

/**
 * A join code for the LAN path. **Not used by the Android screen**, which gathers the address
 * and code in two separate inputs and dials from `LanTransfer`. It stays because it is the
 * compact form the phone-to-phone path would use if it ever moved to one field — and because
 * being unit-tested is not the same as being wired in, which is worth saying out loud rather
 * than leaving a reader to assume. See `docs/transfer-audit-all-platforms.md` §1.8.
 */
export function lanJoinCode(address: string, code: string): string {
  const reading = readLan(address, true);
  if (!reading.usable) return '';
  const normalised = String(code || '').toUpperCase().replace(/[\s-]/g, '');
  if (normalised.length < 4) return '';
  return reading.address + ' ' + normalised.slice(0, 5);
}
