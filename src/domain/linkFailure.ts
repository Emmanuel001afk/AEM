/**
 * Why the Wi-Fi Direct link failed, and what AEM does about it.
 *
 * The transfer used to be device-selective for a structural reason: the sender
 * assumed the receiver would win every group-owner negotiation. `WifiP2pManager`
 * does not promise that. `groupOwnerIntent` is a *hint* — 0 means "rather not",
 * 15 means "rather" — and several ROMs (notably Samsung, LG and some XOS builds)
 * ignore it or renegotiate when the two phones propose equal intents. When the
 * sender became group owner, AEM saw `isGroupOwner == true`, declared a role
 * mismatch and stopped, so the pair worked in one direction and on some phones
 * and failed on others.
 *
 * The link now works whichever phone owns the group, which removes the device
 * and direction dependence. This module holds the decision itself so it can be
 * tested without two phones:
 *
 *  - a formed group is never a failure on its own;
 *  - the receiver serves if it is the owner, otherwise it dials the owner;
 *  - the sender dials the owner if it is the client, otherwise it listens;
 *  - a repeated negotiation that returns the same owner is not retried forever;
 *  - a failure is named after the stage that failed, not the distance between
 *    the phones.
 */

/** How a group owner was decided, which is what the UI and logs report. */
export type GroupRole = 'owner' | 'client';

export interface GroupInfo {
  formed: boolean;
  /** `info.isGroupOwner` as Android reported it (may lag a renegotiation). */
  isGroupOwner: boolean;
  /** `info.groupOwnerAddress` — null/empty means Android has not filled it in yet. */
  groupOwnerAddress: string | null;
}

export type Intent = 'send' | 'receive';

export type NextStep =
  /** Nobody has to do anything yet: the group is not formed. */
  | {kind: 'wait'; reason: string}
  /** Ask Android for the connection info again; a renegotiation is in flight. */
  | {kind: 'recheck'; reason: string}
  /** This phone must own the group, and does not. */
  | {kind: 'become_owner'; reason: string}
  /** Open the TCP server on the group address. */
  | {kind: 'listen'; address: string}
  /** Dial the group owner on the transfer port. */
  | {kind: 'dial'; address: string}
  /**
   * Drop the group and negotiate again with the weakest claim on the owner role.
   * Protocol 6 only carries bytes over a connection the *sender* dials, so a
   * sender that Android made the owner cannot push them; asking again is the only
   * lever the framework gives, and a repeated refusal is a real failure.
   */
  | {kind: 'renegotiate'; reason: string};

const ACTIONABLE_REASONS = new Set(['group_ok', 'no_group', 'address_pending', 'role_mismatch']);

export interface PlanOptions {
  /** True when this phone already asked to own the group (receiver) or not (sender). */
  wantsOwner: boolean;
  /**
   * How many times Android has reported this same owner for the current attempt.
   * Guards the one case that really cannot work: both phones insist on owning.
   */
  sameOwnerReports?: number;
  /** The address this phone already dialled/listened on, if any. */
  currentAddress?: string | null;
}

/**
 * What to do next with the connection info Android just delivered.
 *
 * Both intents use the same rule — whoever is not the owner connects to whoever
 * is — so a phone that lost, kept or shadowed the negotiation still transfers.
 */
export function planGroupAction(intent: Intent, info: GroupInfo, options: PlanOptions): NextStep {
  if (!info.formed) {
    return intent === 'send' ? {kind: 'wait', reason: 'no_group'} : {kind: 'wait', reason: 'no_group'};
  }
  const address = normalizeAddress(info.groupOwnerAddress);
  const isOwner = info.isGroupOwner;

  if (address === '') {
    // Android forms the group before it publishes the owner address. Treating
    // this as "no host" is what made the screen sit on "Connecting" forever on
    // slower ROMs; re-ask instead.
    return {kind: 'recheck', reason: 'address_pending'};
  }

  if (intent === 'receive') {
    // Receiving needs the server, and the server is only reachable at a stable
    // address if this phone owns the group.
    return isOwner
      ? {kind: 'listen', address}
      : {kind: 'become_owner', reason: 'role_mismatch'};
  }

  if (!isOwner) return {kind: 'dial', address};

  // The sender was given the owner role. It cannot serve a protocol-6 transfer, so
  // renegotiate while the budget lasts, then stop with an honest reason.
  const reports = options.sameOwnerReports ?? 0;
  if (reports >= NEGOTIATION_BUDGET || (intent === 'send' && options.wantsOwner)) {
    return {kind: 'become_owner', reason: 'owner_refused'};
  }
  return {kind: 'renegotiate', reason: 'sender_was_owner'};
}

/** How many times a sender asks Android for the client role before giving up. */
export const NEGOTIATION_BUDGET = 2;

/** The recoverable case: the sending phone owned the group but has no server yet. */
/** True when the next step is the group renegotiation described above. */
export function needsRenegotiation(intent: Intent, info: GroupInfo, options: PlanOptions): boolean {
  return planGroupAction(intent, info, options).kind === 'renegotiate';
}

function normalizeAddress(value: string | null | undefined): string {
  if (!value) return '';
  const trimmed = String(value).trim();
  if (!trimmed || trimmed === '0.0.0.0' || trimmed === '::' || trimmed === '/0.0.0.0') return '';
  return trimmed;
}

/**
 * A connect/listen failure, sorted by where it happened. This replaces the
 * "move closer" message for failures that have nothing to do with distance —
 * a group owner that changed mid-negotiation, a busy port, or a server that is
 * not up yet are different problems with different next actions.
 */
export type FailureStage =
  | 'no_group'
  | 'role_mismatch'
  | 'address_missing'
  | 'refused'
  | 'timeout'
  | 'unreachable'
  | 'port_busy'
  | 'declined'
  | 'cancelled'
  | 'protocol'
  | 'storage'
  | 'unknown';

export interface FailureAdvice {
  stage: FailureStage;
  title: string;
  detail: string;
  /** Offer Retry and, when the link itself is stale, Disconnect first. */
  retry: boolean;
  resetLink: boolean;
  /** Logged so a device-specific failure can be identified from adb. */
  event: string;
}

const ADVICE: Record<FailureStage, Omit<FailureAdvice, 'stage' | 'event'>> = {
  no_group: {
    title: 'The link was never formed',
    detail: 'The two phones did not finish setting up Wi-Fi Direct. Keep both screens on and scan again.',
    retry: true,
    resetLink: true,
  },
  role_mismatch: {
    title: 'The other phone changed its Wi-Fi Direct role',
    detail: 'AEM now supports either phone owning the link. Tap Retry to finish the setup with the new role.',
    retry: true,
    resetLink: false,
  },
  address_missing: {
    title: 'The link has no address yet',
    detail: 'Android formed the group but has not published the address to reach it. Tap Retry in a moment.',
    retry: true,
    resetLink: false,
  },
  refused: {
    title: 'The other phone refused the connection',
    detail: 'This usually means the AEM transfer screen was closed on the receiving phone. Make sure it is still receiving.',
    retry: true,
    resetLink: false,
  },
  timeout: {
    title: 'The other phone did not answer',
    detail: 'The link exists but nothing accepted the connection. Make sure the other phone shows AEM receiving, then retry.',
    retry: true,
    resetLink: true,
  },
  unreachable: {
    title: 'The link dropped',
    detail: 'One phone left Wi-Fi Direct or the group was torn down. Scan again to rebuild the link.',
    retry: true,
    resetLink: true,
  },
  port_busy: {
    title: 'The receiver could not open its port',
    detail: 'Another app is using AEM’s transfer port. Close other transfer apps, or disconnect and retry.',
    retry: true,
    resetLink: true,
  },
  declined: {
    title: 'The transfer was declined',
    detail: 'The other phone declined this transfer. Ask them to accept, then send again.',
    retry: false,
    resetLink: false,
  },
  cancelled: {
    title: 'The transfer was cancelled',
    detail: 'Nothing on the other phone was kept unless it had already been verified.',
    retry: false,
    resetLink: false,
  },
  protocol: {
    title: 'Different AEM version',
    detail: 'Both phones must run the same transfer protocol. Update AEM on both, then try again.',
    retry: true,
    resetLink: false,
  },
  storage: {
    title: 'The receiving phone could not save the file',
    detail: 'Its storage is full or unavailable. Free space, then retry; already verified files are not sent again.',
    retry: true,
    resetLink: false,
  },
  unknown: {
    title: 'The transfer stopped',
    detail: 'Tap Retry. If it keeps stopping on one phone, capture the transfer log from both phones.',
    retry: true,
    resetLink: false,
  },
};

export function failureAdvice(stage: FailureStage): FailureAdvice {
  const known = ADVICE[stage] ?? ADVICE.unknown;
  const key = (ADVICE[stage] ? stage : 'unknown') as FailureStage;
  return {...known, stage: key, event: `link_failed_${key}`};
}

/**
 * Sort a thrown error into a stage. Kept careful: `ConnectException` is a refusal
 * (usually the receiver is gone), while `SocketTimeoutException` is silence.
 */
export function classifyFailure(error: unknown): FailureStage {
  const name = String((error as {name?: string} | null)?.name || '');
  const message = String((error as {message?: string} | null)?.message || '');
  const text = `${name} ${message}`.toLowerCase();
  if (name === 'FatalTransferException' || text.includes('declined')) return 'declined';
  if (text.includes('cancel') || text.includes('stopped')) return 'cancelled';
  if (text.includes('protocol') || text.includes('version')) return 'protocol';
  if (text.includes('eacces') || text.includes('enospc') || text.includes('space') || text.includes('storage') || text.includes('permission denied')) return 'storage';
  if (text.includes('eaddrinuse') || text.includes('port') && text.includes('unavailable')) return 'port_busy';
  if (name === 'ConnectException' || text.includes('refused')) return 'refused';
  if (name === 'SocketTimeoutException' || text.includes('timed out') || text.includes('timeout')) return 'timeout';
  if (text.includes('unreachable') || text.includes('ehostunreach') || text.includes('enetunreach')) return 'unreachable';
  if (text.includes('no route') || text.includes('enetdown')) return 'no_group';
  return 'unknown';
}

/** Only actionable reasons should stop the UI; the rest are transient. */
export function isActionable(reason: string): boolean {
  return ACTIONABLE_REASONS.has(reason);
}
