import type {ActivityRow} from './activity';
import {dedupe, isTerminal} from './activity';

/**
 * The bridge to the native activity store (`native/AemActivityStore.java`).
 *
 * The store is the only place a transfer's outcome is decided; this module never
 * guesses one. Two rules keep it honest:
 *
 *  - a delete is only attempted for a terminal row (the UI asks first), and
 *  - after any change the list is re-read from the store rather than patched
 *    locally, so the panel cannot show a row the notification has already ended.
 */

export interface ActivityBridge {
  listActivity(): Promise<{activity: ActivityRow[]}>;
  removeActivity(options: {id: string}): Promise<void>;
  clearFinishedActivity(): Promise<{removed: number}>;
  cancelDownload(options: {downloadId: string}): Promise<unknown>;
  addListener(
    event: 'activityChanged',
    handler: (row: ActivityRow) => void,
  ): Promise<{remove(): void}> | {remove(): void};
}

function toRow(raw: any): ActivityRow | null {
  if (!raw || typeof raw !== 'object' || !raw.id) return null;
  return {
    id: String(raw.id),
    key: String(raw.key || raw.id),
    attempt: Number(raw.attempt || 1),
    kind: raw.kind === 'download' ? 'download' : 'transfer',
    direction: raw.direction === 'send' ? 'send' : 'receive',
    peer: raw.peer ? String(raw.peer) : '',
    name: String(raw.name || ''),
    size: Math.max(0, Number(raw.size || 0)),
    offset: Math.max(0, Number(raw.offset || 0)),
    stage: raw.stage ? String(raw.stage) : undefined,
    state: String(raw.state || 'active'),
    startedAt: Number(raw.startedAt || 0),
    updatedAt: Number(raw.updatedAt || 0),
    terminalAt: raw.terminalAt ? Number(raw.terminalAt) : undefined,
    detail: raw.detail ? String(raw.detail) : undefined,
    error: raw.error ? String(raw.error) : undefined,
    appId: raw.appId ? String(raw.appId) : undefined,
    origin: raw.origin ? String(raw.origin) : undefined,
    cancelVia: raw.cancelVia ? String(raw.cancelVia) : undefined,
    resumable: Boolean(raw.resumable),
  };
}

/** Accepts a bare array or the plugin's `{activity: [...]}` envelope. */
export function readActivity(response: any): ActivityRow[] {
  const list = Array.isArray(response) ? response : response?.activity;
  if (!Array.isArray(list)) return [];
  return dedupe(list.map(toRow).filter((row): row is ActivityRow => row !== null));
}

export class NativeActivity {
  private readonly bridge: ActivityBridge;
  private readonly canCancel: boolean;

  constructor(bridge: ActivityBridge, options: {canCancel?: boolean} = {}) {
    this.bridge = bridge;
    this.canCancel = options.canCancel !== false;
  }

  list(): Promise<ActivityRow[]> {
    return this.bridge.listActivity().then(readActivity);
  }

  /**
   * Remove one row. Live work is refused here as well as in the UI: deleting a
   * running row would hide a transfer that is still writing to the disk.
   */
  async remove(row: Pick<ActivityRow, 'id' | 'state'>): Promise<void> {
    if (!isTerminal(row.state)) throw new Error('Cancel this transfer before removing it');
    await this.bridge.removeActivity({id: row.id});
  }

  async clearFinished(): Promise<number> {
    const result: any = await this.bridge.clearFinishedActivity();
    const removed = Number(result?.removed);
    return Number.isFinite(removed) ? removed : 0;
  }

  /** A download stops through the same store-first cancel path the notification uses. */
  async cancel(row: Pick<ActivityRow, 'id' | 'kind' | 'state'>): Promise<void> {
    if (!this.canCancel) throw new Error('Cancelling from the app is not available on this device');
    if (isTerminal(row.state)) return;
    if (row.kind !== 'download') {
      throw new Error('Cancel this file transfer from the transfer screen');
    }
    await this.bridge.cancelDownload({downloadId: row.id});
  }

  /**
   * Subscribe to row changes. Returns a no-op unsubscribe when the platform cannot
   * deliver events, so callers never need to branch.
   */
  subscribe(handler: (row: ActivityRow) => void): () => void {
    try {
      const handle = this.bridge.addListener('activityChanged', (row) => {
        const parsed = toRow(row);
        if (parsed) handler(parsed);
      }) as any;
      return () => handle?.remove?.();
    } catch {
      return () => {};
    }
  }
}
