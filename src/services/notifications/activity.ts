/**
 * How the in-app activity list is organised.
 *
 * The notification shade shows one card per transfer; the app has to show the
 * same rows as a *list a person can use*: things that are happening now first,
 * then what happened to them, grouped by the app or the peer they involve, and
 * each group can be cleared without touching the rows still moving.
 *
 * Everything here is pure. The React panel only renders what these functions
 * return, so "Cancel then Remove" and "Clear finished" can be tested without a
 * device, and the ordering cannot drift between the two surfaces.
 *
 * This file is mirrored byte-for-byte at `electron/notifications/activity.ts`
 * because the Node test runner reads the compiled copy, and a drift guard in
 * `tests/notifications-activity.test.mjs` fails if the two ever differ. Edit this
 * copy, then `cp` it over the mirror.
 */

export type ActivityDirection = 'send' | 'receive';
export type ActivityKind = 'transfer' | 'download';
export type ActivityState =
  | 'active'
  | 'paused'
  | 'completed'
  | 'cancelled'
  | 'failed'
  | 'declined';

/** A row as the native store writes it (see native/AemActivityStore.java). */
export interface ActivityRow {
  id: string;
  key: string;
  attempt: number;
  kind: ActivityKind | string;
  direction: ActivityDirection | string;
  peer?: string;
  name: string;
  size: number;
  offset: number;
  stage?: string;
  state: ActivityState | string;
  startedAt: number;
  updatedAt: number;
  terminalAt?: number;
  detail?: string;
  error?: string;
  appId?: string;
  origin?: string;
  cancelVia?: string;
  resumable?: boolean;
}

export type ActivityGroupKey = 'now' | 'finished' | 'failed';

export interface ActivityGroup {
  key: ActivityGroupKey;
  title: string;
  /** Present tense for live work, past tense for the rest: never "0 B of 0 B". */
  subtitle: string;
  rows: ActivityRow[];
  /** Rows that a "clear" action may delete; live rows are always excluded. */
  clearableIds: string[];
}

const TERMINAL = new Set(['completed', 'cancelled', 'failed', 'declined']);

export function isTerminal(state: string | undefined): boolean {
  return TERMINAL.has(String(state || ''));
}

/** Last-write wins on time, so a list cannot reorder itself between renders. */
function newestFirst(a: ActivityRow, b: ActivityRow): number {
  const at = Number(a.terminalAt || a.updatedAt || a.startedAt || 0);
  const bt = Number(b.terminalAt || b.updatedAt || b.startedAt || 0);
  if (bt !== at) return bt - at;
  return String(a.id).localeCompare(String(b.id));
}

export function formatBytes(bytes: number): string {
  const value = Number(bytes) || 0;
  if (value <= 0) return '';
  const units = ['B', 'KB', 'MB', 'GB'];
  let size = value;
  let unit = 0;
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
    unit += 1;
  }
  const rounded = size >= 100 || unit === 0 ? Math.round(size) : Math.round(size * 10) / 10;
  return `${rounded} ${units[unit]}`;
}

/**
 * Which side of the transfer this row is. Direction is read from the row and
 * never inferred from the stage or the wording: a file that arrives is a
 * receive even after it is installed, and an upload is a send even when it fails.
 */
export function directionLabel(row: ActivityRow): 'Incoming' | 'Outgoing' {
  return String(row.direction) === 'send' ? 'Outgoing' : 'Incoming';
}

export function activityTitle(row: ActivityRow): string {
  if (isTerminal(row.state)) {
    switch (row.state) {
      case 'completed':
        return 'Completed';
      case 'cancelled':
        return 'Cancelled';
      case 'declined':
        return 'Declined';
      default:
        return 'Failed';
    }
  }
  if (row.state === 'paused') return 'Paused';
  return directionLabel(row) === 'Outgoing' ? 'Sending' : 'Receiving';
}

/** One line that says what is happening, in the app's words, from the row alone. */
export function activityDetail(row: ActivityRow): string {
  if (row.error) return String(row.error);
  if (row.detail) return String(row.detail);
  if (row.stage === 'verifying') return 'Checking the package signature';
  if (row.stage === 'installing') return 'Android installer is processing it';
  if (row.stage === 'saving') return 'Saving to this device';
  if (isTerminal(row.state)) return activityTitle(row);
  const total = formatBytes(Number(row.size));
  const done = formatBytes(Number(row.offset));
  if (total && done) return `${done} of ${total}`;
  if (total) return total;
  return directionLabel(row) === 'Outgoing' ? `To ${row.peer || 'a nearby device'}` : `From ${row.peer || 'a nearby device'}`;
}

/**
 * The app is named in the group title when the row knows it, otherwise the peer,
 * otherwise the kind. Two rows about the same thing belong together even when the
 * user started them from different screens.
 */
export function groupLabel(row: ActivityRow): string {
  if (row.kind === 'download') return 'App downloads';
  if (row.peer) return `Files with ${row.peer}`;
  return directionLabel(row) === 'Outgoing' ? 'Files you sent' : 'Files you received';
}

export function groupKey(row: ActivityRow): string {
  return `${row.kind === 'download' ? 'download' : 'transfer'}:${row.peer || ''}`;
}

/** Stable de-duplication: native retries keep the same row id, a retry does not. */
export function dedupe(rows: ActivityRow[]): ActivityRow[] {
  const seen = new Map<string, ActivityRow>();
  for (const row of rows) {
    if (!row || !row.id) continue;
    const previous = seen.get(row.id);
    if (!previous) {
      seen.set(row.id, row);
      continue;
    }
    // A terminal row is never replaced by a live one with the same id: that would
    // resurrect a cancelled transfer in the list after a stray progress event.
    if (isTerminal(previous.state) && !isTerminal(row.state)) continue;
    seen.set(row.id, row);
  }
  return [...seen.values()];
}

/**
 * Now / Finished / Needs attention, with live work always on top and never
 * clearable. `failed` covers failures and declines: both need the person to
 * decide something before they disappear.
 */
export function groupActivity(rows: ActivityRow[]): ActivityGroup[] {
  const list = dedupe(rows);
  const live = list.filter((row) => !isTerminal(row.state)).sort(newestFirst);
  const failed = list.filter((row) => row.state === 'failed' || row.state === 'declined').sort(newestFirst);
  const finished = list
    .filter((row) => (row.state === 'completed' || row.state === 'cancelled'))
    .sort(newestFirst);

  const groups: ActivityGroup[] = [
    {
      key: 'now',
      title: 'Happening now',
      subtitle: live.length ? `${live.length} in progress` : 'Nothing is transferring',
      rows: live,
      clearableIds: [],
    },
    {
      key: 'failed',
      title: 'Needs attention',
      subtitle: failed.length ? `${failed.length} did not finish` : 'Nothing needs attention',
      rows: failed,
      clearableIds: failed.map((row) => row.id),
    },
    {
      key: 'finished',
      title: 'Finished',
      subtitle: finished.length ? `${finished.length} finished` : 'Nothing finished yet',
      rows: finished,
      clearableIds: finished.map((row) => row.id),
    },
  ];
  return groups.filter((group) => group.rows.length > 0 || group.key === 'now');
}

/** Ids a "clear finished" action may remove: never a live row. */
export function clearableIds(rows: ActivityRow[]): string[] {
  return dedupe(rows)
    .filter((row) => isTerminal(row.state))
    .map((row) => row.id);
}

/**
 * Can the user delete this row? A live row is cancelled first — deleting it would
 * hide work that is still running and leave the notification pointing at nothing.
 */
export function canRemove(row: ActivityRow): boolean {
  return isTerminal(row.state);
}

/** What a per-row action should say, so a label can never promise a wrong result. */
export function rowAction(row: ActivityRow): { action: 'cancel' | 'remove'; label: string } {
  if (canRemove(row)) return { action: 'remove', label: 'Remove from list' };
  return { action: 'cancel', label: 'Cancel' };
}

/** Rows of one group, newest first, ready for the panel to render. */
export function groupRows(rows: ActivityRow[]): { key: string; title: string; rows: ActivityRow[] }[] {
  const buckets = new Map<string, ActivityRow[]>();
  for (const row of dedupe(rows)) {
    const key = groupKey(row);
    const bucket = buckets.get(key);
    if (bucket) bucket.push(row);
    else buckets.set(key, [row]);
  }
  return [...buckets.entries()]
    .map(([key, bucket]) => ({
      key,
      title: groupLabel(bucket[0]),
      rows: bucket.sort(newestFirst),
    }))
    .sort((a, b) => newestFirst(a.rows[0], b.rows[0]));
}
