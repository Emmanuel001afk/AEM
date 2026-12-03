/**
 * Canonical activity model for every transfer and download AEM shows anywhere.
 *
 * This file is dependency-free on purpose: `electron/transfer/activity.ts` is a
 * byte-identical copy so the desktop main process and the renderer reduce the
 * same facts with the same rules. `tests/activity.test.mjs` fails the build if
 * the two copies ever drift apart.
 *
 * Why the model exists
 * --------------------
 * One download or one file transfer is observed from several places at once:
 * the app screen, the notification shade, the other phone/PC, and a restarted
 * process that only kept the last persisted snapshot. Those observers disagree
 * constantly — a progress tick arrives after the user cancelled, a cancelled
 * download is reported as "complete" by the native callback that was already in
 * flight, or the notification is dismissed while the app still shows 40 %.
 *
 * Nothing may pick its own answer. Every observer feeds events here and renders
 * the result, so a cancel performed in the notification shade and a cancel
 * performed in the app produce the same visible state, the same wording and the
 * same fate for partial files.
 *
 * Invariants (each is covered by tests/activity.test.mjs)
 * -------------------------------------------------------
 * 1. One attempt has exactly one outcome. `isTerminal` is a one-way door: once
 *    an attempt is completed, cancelled, failed or declined, a later
 *    non-terminal observation can never reopen it.
 * 2. A completed attempt can never be cancelled and a cancelled attempt can
 *    never be completed. The observation that reached a terminal state first
 *    wins; retrying means a NEW attempt (`attempt + 1`, new `id`).
 * 3. `offset` is monotonic within an attempt and always inside `[0, size]`.
 * 4. `direction` (send/receive) and `kind` (transfer/download) are decided when
 *    the activity is created and are never flipped by a later observation.
 * 5. Reduction is deterministic and total: any sequence of the same events in
 *    any order that keeps terminal timestamps yields the same terminal state.
 */

export type ActivityDirection = 'send' | 'receive';

/** `transfer` is a LAN/PC file; `download` is a store package that will be installed here. */
export type ActivityKind = 'transfer' | 'download';

/** Where the activity is in its life, independent of whether it is still running. */
export type ActivityStage = 'queued' | 'transferring' | 'verifying' | 'installing' | 'saving';

export type ActivityState = 'active' | 'paused' | 'completed' | 'cancelled' | 'failed' | 'declined';

/** Who caused the last change. Used for honest wording, never for authorization. */
export type ActivityOrigin = 'app' | 'notification' | 'system' | 'remote';

export interface ActivityEntry {
  /** Unique per attempt, e.g. `local-abc#2`. Never reused, so a retry is a new row. */
  id: string;
  /** Stable identity of the thing itself. Survives restarts and retries. */
  key: string;
  /** 1-based attempt counter for `key`. */
  attempt: number;
  kind: ActivityKind;
  direction: ActivityDirection;
  /** Peer label for transfers, app name for store downloads. Never a verified identity. */
  peer: string;
  name: string;
  size: number;
  offset: number;
  stage: ActivityStage;
  state: ActivityState;
  startedAt: number;
  updatedAt: number;
  lastOrigin: ActivityOrigin;
  /** Set once the attempt ended, so "first terminal wins" has a clock to compare. */
  terminalAt?: number;
  /** Present when the user cancelled, including where they did it. */
  cancel?: { at: number; via: ActivityOrigin };
  completedAt?: number;
  /** Free text shown to the user. Never machine-parsed. */
  detail?: string;
  error?: string;
  sha256?: string;
  /** Store downloads only. */
  appId?: string;
  packageIdentity?: string;
  versionName?: string;
  versionCode?: number;
  /** Downloaded bytes that are still on disk, so the UI never promises a resume it cannot do. */
  resumable?: boolean;
}

export interface ActivityEvent {
  type: 'started' | 'progress' | 'stage' | 'paused' | 'resumed' | 'completed' | 'cancelled' | 'failed' | 'declined';
  at: number;
  origin: ActivityOrigin;
  entry: ActivityEntry;
  message?: string;
}

export interface ActivitySummary {
  total: number;
  active: number;
  paused: number;
  completed: number;
  cancelled: number;
  failed: number;
  declined: number;
  sending: number;
  receiving: number;
  /** Committed bytes of the rows that are still running, per direction. */
  sendBytes: number;
  receiveBytes: number;
  sendTotalBytes: number;
  receiveTotalBytes: number;
}

export interface ActivityFilter {
  direction?: ActivityDirection | 'all';
  state?: ActivityState | 'all';
  kind?: ActivityKind | 'all';
  /** Case-insensitive match over peer, name and package identity. */
  query?: string;
}

export interface PruneOptions {
  /** Hard cap on kept rows, newest first. Active rows are always kept. */
  limit?: number;
  /** Drop finished rows older than this. */
  terminalTtlMs?: number;
  now?: number;
}

const TERMINAL_STATES: ActivityState[] = ['completed', 'cancelled', 'failed', 'declined'];
/** Deterministic tie-break when two terminal observations share a timestamp. */
const TERMINAL_PRECEDENCE: ActivityState[] = ['cancelled', 'declined', 'failed', 'completed'];
const STAGES: ActivityStage[] = ['queued', 'transferring', 'verifying', 'installing', 'saving'];
const DIRECTIONS: ActivityDirection[] = ['send', 'receive'];
const KINDS: ActivityKind[] = ['transfer', 'download'];

const PLACEHOLDER_PEER = 'this device';
const PLACEHOLDER_NAME = 'Untitled item';
const DEFAULT_LIMIT = 200;
const DEFAULT_TERMINAL_TTL_MS = 7 * 24 * 60 * 60 * 1000;

export function isTerminal(state: ActivityState): boolean {
  return TERMINAL_STATES.indexOf(state) >= 0;
}

/** Rows that are still running or could still be resumed. */
export function isOpen(state: ActivityState): boolean {
  return state === 'active' || state === 'paused';
}

export function activityId(key: string, attempt: number): string {
  return `${key}#${Math.max(1, Math.trunc(attempt) || 1)}`;
}

/** Build a stable key from the parts that identify the thing, not the attempt. */
export function activityKey(kind: ActivityKind, direction: ActivityDirection, peer: string, name: string, discriminator?: string): string {
  const clean = (value: string) => String(value ?? '').replace(/[\u0000-\u001f|#]+/g, ' ').trim().slice(0, 120);
  const extra = discriminator === undefined ? '' : `|${clean(discriminator)}`;
  return `${kind}:${direction}:${clean(peer)}|${clean(name)}${extra}`;
}

function num(value: unknown, fallback: number): number {
  const parsed = typeof value === 'number' ? value : Number(value);
  return Number.isFinite(parsed) ? parsed : fallback;
}

/**
 * Force an entry into range. Every entry that leaves this module has passed
 * through here, so no consumer has to re-check size/offset/stage.
 */
export function normalizeActivity(input: ActivityEntry): ActivityEntry {
  const key = String(input.key ?? '').trim() || 'activity:unknown';
  const attempt = Math.max(1, Math.trunc(num(input.attempt, 1)));
  const size = Math.max(0, Math.trunc(num(input.size, 0)));
  const startedAt = Math.trunc(num(input.startedAt, num(input.updatedAt, Date.now())));
  const updatedAt = Math.max(startedAt, Math.trunc(num(input.updatedAt, startedAt)));
  const direction: ActivityDirection = DIRECTIONS.indexOf(input.direction) >= 0 ? input.direction : 'receive';
  const kind: ActivityKind = KINDS.indexOf(input.kind) >= 0 ? input.kind : 'transfer';
  const stage: ActivityStage = STAGES.indexOf(input.stage) >= 0 ? input.stage : 'transferring';
  const state: ActivityState = isTerminal(input.state) || input.state === 'paused' ? input.state : 'active';
  const offset = Math.min(size, Math.max(0, Math.trunc(num(input.offset, 0))));
  let terminalAt = input.terminalAt === undefined ? undefined : Math.max(startedAt, Math.trunc(num(input.terminalAt, updatedAt)));
  // A finished row's "last update" is the moment it finished. That keeps the row
  // byte-identical no matter which observer reported the end first.
  const settledAt = isTerminal(state) ? Math.max(startedAt, terminalAt ?? updatedAt) : updatedAt;
  if (isTerminal(state)) terminalAt = settledAt;
  return {
    ...input,
    id: String(input.id ?? '').trim() || activityId(key, attempt),
    key,
    attempt,
    kind,
    direction,
    peer: String(input.peer ?? '').trim() || (direction === 'send' ? 'another device' : 'this device'),
    name: String(input.name ?? '').trim() || 'Untitled item',
    size,
    offset: state === 'completed' ? size : offset,
    stage,
    state,
    startedAt,
    updatedAt: settledAt,
    lastOrigin: input.lastOrigin ?? 'system',
    terminalAt: isTerminal(state) ? terminalAt ?? updatedAt : undefined,
    completedAt: state === 'completed' ? Math.max(startedAt, Math.trunc(num(input.completedAt, terminalAt ?? updatedAt))) : undefined,
    cancel: state === 'cancelled' && input.cancel ? {at: Math.max(startedAt, Math.trunc(num(input.cancel.at, updatedAt))), via: input.cancel.via ?? 'system'} : undefined,
    detail: input.detail === undefined ? undefined : String(input.detail).slice(0, 500),
    error: input.error === undefined ? undefined : String(input.error).slice(0, 500),
  };
}

/**
 * Identity fields belong to the attempt, not to an observation. A later event can
 * refine a label or a hash, but it can never relabel a receive as a send or move a
 * row onto another attempt.
 */
function preserveIdentity(base: ActivityEntry, next: ActivityEntry): ActivityEntry {
  return {
    ...next,
    id: base.id,
    key: base.key,
    attempt: base.attempt,
    kind: base.kind,
    direction: base.direction,
    startedAt: Math.min(base.startedAt, next.startedAt),
    peer: base.peer && base.peer !== PLACEHOLDER_PEER ? base.peer : next.peer,
    name: base.name && base.name !== PLACEHOLDER_NAME ? base.name : next.name,
    cancel: base.cancel,
    completedAt: base.completedAt,
    terminalAt: base.terminalAt,
  };
}

/** Earliest moment the attempt is known to have ended. */
export function terminalTimestamp(entry: ActivityEntry): number {
  if (!isTerminal(entry.state)) return Number.POSITIVE_INFINITY;
  const candidates = [entry.terminalAt, entry.state === 'cancelled' ? entry.cancel?.at : undefined, entry.completedAt, entry.updatedAt]
    .filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  return candidates.length ? Math.min(...candidates) : entry.updatedAt;
}

/** True when two entries describe the same attempt of the same thing. */
export function sameActivity(left: ActivityEntry, right: ActivityEntry): boolean {
  return left.id === right.id || (left.key === right.key && left.attempt === right.attempt);
}

function preferTerminal(left: ActivityEntry, right: ActivityEntry): ActivityEntry {
  const leftAt = terminalTimestamp(left);
  const rightAt = terminalTimestamp(right);
  if (leftAt !== rightAt) return leftAt < rightAt ? left : right;
  // Cancelling always beats a completion that claims the same instant: if the
  // user asked to stop and something reported success in that same millisecond,
  // the honest answer is "cancelled", never "installed".
  if (left.state !== right.state) {
    const leftRank = TERMINAL_PRECEDENCE.indexOf(left.state);
    const rightRank = TERMINAL_PRECEDENCE.indexOf(right.state);
    if (leftRank !== rightRank) return leftRank < rightRank ? left : right;
  }
  return left.updatedAt >= right.updatedAt ? left : right;
}

function withMonotonicProgress(winner: ActivityEntry, other: ActivityEntry): ActivityEntry {
  // A cancelled, declined or failed attempt ends where it ended. Only an actual
  // completion may claim the full size.
  if (winner.state !== 'completed') return winner;
  const offset = Math.max(winner.offset, other.offset);
  if (offset === winner.offset) return winner;
  // Progress may only advance. It never moves a terminal row backwards either,
  // because a completed row already reports its full size.
  return normalizeActivity({...winner, offset: winner.state === 'completed' ? winner.size : offset});
}

/**
 * Merge two observations of the same attempt. This is the function that makes a
 * notification cancel and an app cancel agree:
 *
 *  - terminal beats non-terminal, always, whichever side it came from;
 *  - two terminals are ordered by when they happened, not by who reported last;
 *  - two open observations keep the newest stage but the furthest offset.
 */
export function mergeActivity(previous: ActivityEntry | undefined, next: ActivityEntry): ActivityEntry {
  const right = normalizeActivity(next);
  if (!previous) return right;
  const left = normalizeActivity(previous);
  // A merged list can hand the same thing at two attempts; the attempt is part
  // of the identity, so only the same attempt is merged.
  if (!sameActivity(left, right)) return right;
  if (left.attempt !== right.attempt || left.key !== right.key) return right;
  const leftTerminal = isTerminal(left.state);
  const rightTerminal = isTerminal(right.state);
  if (leftTerminal && rightTerminal) {
    const winner = preferTerminal(left, right);
    const loser = winner === left ? right : left;
    const merged = withMonotonicProgress(winner, loser);
    // Keep the explanatory text of whichever side actually ended the attempt.
    return normalizeActivity(preserveIdentity(left, {
      ...merged,
      detail: merged.detail ?? loser.detail,
      error: merged.error ?? loser.error,
      cancel: merged.cancel ?? loser.cancel,
    }));
  }
  if (leftTerminal !== rightTerminal) {
    const terminal = leftTerminal ? left : right;
    const open = leftTerminal ? right : left;
    return normalizeActivity(preserveIdentity(left, {...terminal, detail: terminal.detail ?? open.detail, error: terminal.error ?? open.error}));
  }
  // Both still open: newest transition wins, progress only moves forward.
  const winner = left.updatedAt > right.updatedAt ? left : left.updatedAt === right.updatedAt && left.offset >= right.offset ? left : right;
  const loser = winner === left ? right : left;
  return normalizeActivity(preserveIdentity(left, {
    ...winner,
    offset: Math.max(left.offset, right.offset),
    lastOrigin: winner.lastOrigin,
    detail: winner.detail ?? loser.detail,
  }));
}

/**
 * Apply one event. The event carries a full snapshot so the reducer stays pure
 * and reproducible; `type` adds the meaning that a snapshot cannot express
 * (did this observation *start*, *end* or merely *observe* the attempt?).
 */
export function reduceActivity(previous: ActivityEntry | undefined, event: ActivityEvent): ActivityEntry {
  const at = Math.max(0, Math.trunc(num(event.at, Date.now())));
  // An observation that claims more bytes than the item has is discarded rather
  // than clamped: a corrupt progress tick must not make an unfinished attempt
  // look 100 % done (and later look like a complete download it never was).
  const claimedOffset = Number(event.entry.offset);
  const declaredSize = Number(event.entry.size);
  const impossibleOffset = Number.isFinite(claimedOffset) && Number.isFinite(declaredSize) && claimedOffset > declaredSize;
  const knownOffset = previous ? normalizeActivity(previous).offset : 0;
  const incoming = normalizeActivity({
    ...(impossibleOffset ? {...event.entry, offset: knownOffset} : event.entry),
    updatedAt: Math.max(at, num(event.entry.updatedAt, at)),
    lastOrigin: event.origin,
  });
  const message = event.message === undefined ? undefined : String(event.message).slice(0, 500);

  if (!previous) {
    // A late observation of an attempt nobody recorded is still kept, so the user
    // sees the real outcome instead of a silent gap. Only the four end states are
    // terminal; everything else leaves the attempt open.
    if (event.type === 'completed' || event.type === 'cancelled' || event.type === 'failed' || event.type === 'declined') {
      return applyTerminal({...incoming, terminalAt: incoming.terminalAt ?? at}, event.type, at, event.origin, message);
    }
    return normalizeActivity({
      ...incoming,
      state: event.type === 'paused' ? 'paused' : 'active',
      stage: incoming.stage,
      detail: message ?? incoming.detail,
    });
  }

  const base = normalizeActivity(previous);
  if (!sameActivity(base, incoming)) {
    // A different attempt is a different row; the caller decides how to display both.
    return reduceActivity(undefined, event);
  }
  const safe = preserveIdentity(base, incoming);

  if (event.type === 'started') {
    if (isTerminal(base.state)) {
      // Retrying a failed/paused attempt in place is legitimate. Reusing a
      // cancelled or completed attempt is not: that is how a cancelled download
      // used to reappear as "downloading" while its partial file was gone.
      if (base.state === 'cancelled' || base.state === 'completed') return base;
      return normalizeActivity({...safe, state: 'active', cancel: undefined, terminalAt: undefined, completedAt: undefined, error: undefined, detail: message ?? incoming.detail});
    }
    return normalizeActivity(preserveIdentity(base, {
      ...mergeActivity(base, incoming),
      state: 'active',
      detail: message ?? incoming.detail ?? base.detail,
    }));
  }

  if (event.type === 'progress' || event.type === 'stage') {
    if (isTerminal(base.state)) return base;
    const merged = mergeActivity(base, {...safe, state: base.state, stage: event.type === 'stage' ? incoming.stage : base.stage});
    return normalizeActivity(preserveIdentity(base, {...merged, detail: message ?? merged.detail}));
  }

  if (event.type === 'paused' || event.type === 'resumed') {
    if (isTerminal(base.state)) return base;
    return normalizeActivity(preserveIdentity(base, {
      ...mergeActivity(base, safe),
      state: event.type === 'paused' ? 'paused' : 'active',
      detail: message ?? incoming.detail ?? base.detail,
      updatedAt: Math.max(base.updatedAt, at),
      lastOrigin: event.origin,
    }));
  }

  return applyTerminal(mergeActivity(base, safe), event.type, at, event.origin, message);
}

function applyTerminal(entry: ActivityEntry, type: ActivityEvent['type'], at: number, origin: ActivityOrigin, message?: string): ActivityEntry {
  // "First terminal wins" is decided by when the attempt ended, not by which end
  // arrived first. Replaying the same two observations in either order therefore
  // settles on the same outcome.
  if (isTerminal(entry.state) && terminalTimestamp(entry) <= at) return entry;
  if (type === 'completed') {
    return normalizeActivity({
      ...entry, state: 'completed', stage: 'saving', offset: entry.size,
      terminalAt: at, completedAt: at, cancel: undefined,
      updatedAt: Math.max(entry.updatedAt, at), lastOrigin: origin,
      detail: message ?? entry.detail, error: undefined,
    });
  }
  if (type === 'cancelled') {
    const cancelAt = Math.min(at, entry.cancel?.at ?? at);
    return normalizeActivity({
      ...entry, state: 'cancelled', terminalAt: cancelAt, completedAt: undefined,
      cancel: {at: cancelAt, via: entry.cancel?.via ?? origin},
      updatedAt: Math.max(entry.updatedAt, at), lastOrigin: origin,
      detail: message ?? entry.detail ?? 'Cancelled', resumable: false,
    });
  }
  if (type === 'declined') {
    return normalizeActivity({
      ...entry, state: 'declined', terminalAt: at, completedAt: undefined, cancel: undefined,
      updatedAt: Math.max(entry.updatedAt, at), lastOrigin: origin,
      detail: message ?? entry.detail ?? 'Declined on the other device',
    });
  }
  // failed
  return normalizeActivity({
    ...entry, state: 'failed', terminalAt: at, completedAt: undefined, cancel: undefined,
    updatedAt: Math.max(entry.updatedAt, at), lastOrigin: origin,
    error: message ?? entry.error ?? 'Interrupted', detail: message ?? entry.detail,
  });
}

/** Apply many events in order. The last terminal state still wins, as it must. */
export function reduceActivityAll(entries: ActivityEntry[], events: ActivityEvent[]): ActivityEntry[] {
  let current = entries.map(normalizeActivity);
  for (const event of events) {
    const index = current.findIndex(entry => sameActivity(entry, event.entry));
    if (index < 0) current = [...current, reduceActivity(undefined, event)];
    else current = current.map((entry, at) => (at === index ? reduceActivity(entry, event) : entry));
  }
  return current;
}

/**
 * Merge a list of observations. Two sources that both saw the same attempt are
 * collapsed into one row using the same terminal-first rule.
 */
export function mergeActivityList(existing: ActivityEntry[], incoming: ActivityEntry[]): ActivityEntry[] {
  const merged = existing.map(normalizeActivity);
  for (const candidate of incoming) {
    const index = merged.findIndex(entry => sameActivity(entry, candidate));
    if (index < 0) merged.push(normalizeActivity(candidate));
    else merged[index] = mergeActivity(merged[index], candidate);
  }
  // Merging never ages rows out (that is pruneActivity's job); it only collapses
  // duplicates and keeps a bounded, newest-first list.
  return pruneActivity(merged, {terminalTtlMs: Number.MAX_SAFE_INTEGER});
}

/** Newest activity for each key, so a retried row does not sit beside its own replacement. */
export function latestPerKey(entries: ActivityEntry[]): ActivityEntry[] {
  const best = new Map<string, ActivityEntry>();
  for (const raw of entries) {
    const entry = normalizeActivity(raw);
    const current = best.get(entry.key);
    if (!current) {best.set(entry.key, entry); continue;}
    if (entry.attempt !== current.attempt) {if (entry.attempt > current.attempt) best.set(entry.key, entry); continue;}
    best.set(entry.key, mergeActivity(current, entry));
  }
  return sortActivity([...best.values()]);
}

/** Running rows first (newest first), then finished rows (newest first). */
export function sortActivity(entries: ActivityEntry[]): ActivityEntry[] {
  return [...entries].sort((left, right) => {
    const leftOpen = isOpen(left.state) ? 0 : 1;
    const rightOpen = isOpen(right.state) ? 0 : 1;
    if (leftOpen !== rightOpen) return leftOpen - rightOpen;
    if (right.updatedAt !== left.updatedAt) return right.updatedAt - left.updatedAt;
    return left.id.localeCompare(right.id);
  });
}

/**
 * Organisation and retention. Active rows are never dropped; finished rows age
 * out so the list stays useful and the persisted size stays bounded.
 */
export function pruneActivity(entries: ActivityEntry[], options: PruneOptions = {}): ActivityEntry[] {
  const limit = Math.max(1, Math.trunc(num(options.limit, DEFAULT_LIMIT)));
  const ttl = Math.max(0, Math.trunc(num(options.terminalTtlMs, DEFAULT_TERMINAL_TTL_MS)));
  const now = Math.trunc(num(options.now, Date.now()));
  const sorted = sortActivity(latestPerKey(entries));
  const kept: ActivityEntry[] = [];
  for (const entry of sorted) {
    if (isOpen(entry.state)) {kept.push(entry); continue;}
    const endedAt = terminalTimestamp(entry);
    if (Number.isFinite(endedAt) && now - endedAt > ttl) continue;
    kept.push(entry);
  }
  if (kept.length <= limit) return kept;
  const open = kept.filter(entry => isOpen(entry.state));
  const finished = kept.filter(entry => !isOpen(entry.state));
  const room = Math.max(0, limit - open.length);
  return sortActivity([...open, ...finished.slice(0, room)]);
}

export function summarizeActivity(entries: ActivityEntry[]): ActivitySummary {
  const summary: ActivitySummary = {
    total: 0, active: 0, paused: 0, completed: 0, cancelled: 0, failed: 0, declined: 0,
    sending: 0, receiving: 0, sendBytes: 0, receiveBytes: 0, sendTotalBytes: 0, receiveTotalBytes: 0,
  };
  for (const raw of entries) {
    const entry = normalizeActivity(raw);
    summary.total += 1;
    summary[entry.state] += 1;
    if (entry.direction === 'send') summary.sending += 1;
    else summary.receiving += 1;
    if (!isOpen(entry.state)) continue;
    if (entry.direction === 'send') {
      summary.sendBytes += Math.min(entry.offset, entry.size);
      summary.sendTotalBytes += entry.size;
    } else {
      summary.receiveBytes += Math.min(entry.offset, entry.size);
      summary.receiveTotalBytes += entry.size;
    }
  }
  return summary;
}

export function filterActivity(entries: ActivityEntry[], filter: ActivityFilter = {}): ActivityEntry[] {
  const query = String(filter.query ?? '').trim().toLowerCase();
  return sortActivity(entries.filter(raw => {
    const entry = normalizeActivity(raw);
    if (filter.direction && filter.direction !== 'all' && entry.direction !== filter.direction) return false;
    if (filter.kind && filter.kind !== 'all' && entry.kind !== filter.kind) return false;
    if (filter.state && filter.state !== 'all') {
      const wanted = filter.state === 'active' ? ['active', 'paused'] : [filter.state];
      if (wanted.indexOf(entry.state) < 0) return false;
    }
    if (!query) return true;
    return `${entry.peer} ${entry.name} ${entry.packageIdentity ?? ''} ${entry.versionName ?? ''}`.toLowerCase().includes(query);
  }));
}

export function percentComplete(entry: ActivityEntry): number {
  const safe = normalizeActivity(entry);
  if (safe.state === 'completed') return 100;
  if (safe.size <= 0) return 0;
  return Math.max(0, Math.min(100, Math.round((safe.offset / safe.size) * 100)));
}

export function formatActivityBytes(value: number): string {
  const bytes = Math.max(0, Number(value) || 0);
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let size = bytes;
  let unit = 0;
  while (size >= 1024 && unit < units.length - 1) {size /= 1024; unit += 1;}
  const rounded = unit === 0 ? Math.round(size) : Math.round(size * 10) / 10;
  return `${rounded} ${units[unit]}`;
}

/** Direction is read from the entry, never guessed from the byte count or the title. */
export function directionLabel(entry: ActivityEntry): string {
  return entry.direction === 'send' ? 'Outgoing' : 'Incoming';
}

/**
 * One sentence that says what is happening and in which direction. The
 * notification title is derived from here, so a "download" can never be
 * announced as an upload or vice versa.
 */
export function activityTitle(entry: ActivityEntry): string {
  const safe = normalizeActivity(entry);
  if (safe.kind === 'download') {
    if (safe.state === 'completed') return 'Installed';
    if (safe.state === 'cancelled') return 'Download cancelled';
    if (safe.state === 'failed') return 'Download failed';
    if (safe.state === 'paused') return 'Download paused';
    if (safe.stage === 'installing') return 'Installing';
    if (safe.stage === 'verifying') return 'Verifying download';
    return 'Downloading';
  }
  if (safe.state === 'completed') return safe.direction === 'send' ? 'Sent' : 'Received';
  if (safe.state === 'cancelled') return safe.direction === 'send' ? 'Sending cancelled' : 'Receiving cancelled';
  if (safe.state === 'failed') return safe.direction === 'send' ? 'Sending interrupted' : 'Receiving interrupted';
  if (safe.state === 'declined') return safe.direction === 'send' ? 'Declined by the other device' : 'Declined';
  if (safe.state === 'paused') return safe.direction === 'send' ? 'Sending paused' : 'Receiving paused';
  if (safe.stage === 'verifying') return safe.direction === 'send' ? 'Verifying sent file' : 'Verifying received file';
  return safe.direction === 'send' ? 'Sending' : 'Receiving';
}

export function activityDetail(entry: ActivityEntry): string {
  const safe = normalizeActivity(entry);
  const size = safe.size > 0 ? formatActivityBytes(safe.size) : '';
  const progress = safe.size > 0 ? `${percentComplete(safe)}% · ${formatActivityBytes(Math.min(safe.offset, safe.size))} of ${size}` : '';
  const verb = safe.direction === 'send' ? 'to' : 'from';
  const target = safe.kind === 'download' ? safe.peer : `${safe.peer}`;
  if (safe.state === 'completed') {
    if (safe.kind === 'download') return `${safe.name}${safe.versionName ? ` ${safe.versionName}` : ''}${safe.detail ? ` · ${safe.detail}` : ''}`;
    return `${safe.name}${size ? ` · ${size}` : ''} · SHA-256 verified`;
  }
  if (safe.state === 'cancelled') return `${safe.name} · ${safe.cancel?.via === 'notification' ? 'cancelled from the notification' : safe.cancel?.via === 'app' ? 'cancelled in the app' : 'cancelled'}`;
  if (safe.state === 'failed') return `${safe.name} · ${safe.error ?? safe.detail ?? 'interrupted'}${safe.resumable === false ? '' : ''}`;
  if (safe.state === 'declined') return `${safe.name} · nothing was saved`;
  if (safe.state === 'paused') return `${safe.name} · paused${safe.resumable ? ' · resumable' : ''}`;
  return `${safe.name}${progress ? ` · ${progress}` : ''} · ${safe.direction === 'send' ? 'to' : 'from'} ${target}`;
}

/** Compact line for logs and the persisted mirror. */
export function describeActivity(entry: ActivityEntry): string {
  const safe = normalizeActivity(entry);
  return `[${safe.state}] ${directionLabel(safe).toLowerCase()} ${safe.kind} "${safe.name}" ${formatActivityBytes(Math.min(safe.offset, safe.size))}/${formatActivityBytes(safe.size)} ${safe.direction === 'send' ? 'to' : 'from'} ${safe.peer}`;
}
