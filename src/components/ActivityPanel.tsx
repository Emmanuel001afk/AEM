import {useCallback, useEffect, useMemo, useRef, useState} from "react";
import {
  activityDetail,
  activityTitle,
  canRemove,
  clearableIds,
  directionLabel,
  groupActivity,
  groupRows,
  isTerminal,
} from "../services/notifications/activity";
import type {ActivityRow} from "../services/notifications/activity";
import type {NativeActivity} from "../services/notifications/native";

/**
 * "Transfers" panel: the same rows the notification shade shows, as a list the
 * person can act on.
 *
 * Two things it deliberately does not do:
 *  - delete a running row (it offers Cancel instead, because hiding work that is
 *    still writing to the disk is a lie the OS notification cannot keep up with);
 *  - reorder itself between reads (the store's times decide the order, so a row
 *    does not jump under the finger that is about to tap it).
 */

type TabKey = "now" | "failed" | "finished";

export interface ActivityPanelProps {
  /** Null on desktop and in the browser, where there is no native store. */
  activity: NativeActivity | null;
  /** Re-read when another part of the app starts or ends something. */
  refreshKey?: unknown;
  onClose?: () => void;
  onOpenTransferScreen?: () => void;
  /** Lets the app count live rows in the header badge. */
  onCounts?: (counts: {live: number; failed: number; finished: number}) => void;
}

export default function ActivityPanel({activity, refreshKey, onClose, onOpenTransferScreen, onCounts}: ActivityPanelProps) {
  const [rows, setRows] = useState<ActivityRow[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState("");
  const [tab, setTab] = useState<TabKey>("now");
  const [confirmClear, setConfirmClear] = useState(false);
  const mounted = useRef(true);

  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  const read = useCallback(async () => {
    if (!activity) return;
    setLoading(true);
    try {
      const next = await activity.list();
      if (!mounted.current) return;
      setRows(next);
      setError("");
    } catch (e) {
      if (mounted.current) setError(e instanceof Error ? e.message : "Could not read transfer activity");
    } finally {
      if (mounted.current) setLoading(false);
    }
  }, [activity]);

  useEffect(() => { void read(); }, [read, refreshKey]);

  useEffect(() => {
    if (!activity) return;
    // A row change is broadcast by the native plugin; re-read rather than patch,
    // so a cancel that landed in the shade is visible here immediately.
    const unsubscribe = activity.subscribe(() => { void read(); });
    return unsubscribe;
  }, [activity, read]);

  const groups = useMemo(() => groupActivity(rows), [rows]);
  const sections = useMemo(() => groupRows(rows), [rows]);
  const live = rows.filter((row) => !isTerminal(row.state));
  const failed = rows.filter((row) => row.state === "failed" || row.state === "declined");
  const finished = rows.filter((row) => row.state === "completed" || row.state === "cancelled");
  const removable = clearableIds(rows);

  useEffect(() => {
    onCounts?.({live: live.length, failed: failed.length, finished: finished.length});
  }, [onCounts, live.length, failed.length, finished.length]);

  useEffect(() => {
    // Land on a tab that has something in it, without moving the user later.
    if (tab === "now" && live.length === 0 && failed.length > 0) setTab("failed");
  }, [tab, live.length, failed.length]);

  const act = async (row: ActivityRow, action: string) => {
    if (!activity || busy) return;
    setBusy(`${row.id}:${action}`);
    setError("");
    try {
      if (action === "remove") await activity.remove(row);
      else await activity.cancel(row);
      await read();
    } catch (e) {
      setError(e instanceof Error ? e.message : "That action did not complete");
    } finally {
      if (mounted.current) setBusy("");
    }
  };

  const clearFinished = async () => {
    if (!activity || busy) return;
    setBusy("clear");
    setError("");
    try {
      await activity.clearFinished();
      setConfirmClear(false);
      await read();
    } catch (e) {
      setError(e instanceof Error ? e.message : "Could not clear the finished transfers");
    } finally {
      if (mounted.current) setBusy("");
    }
  };

  const visible = tab === "now" ? live : tab === "failed" ? failed : finished;
  const visibleGroups = sections
    .map((section) => ({...section, rows: section.rows.filter((row) => visible.some((v) => v.id === row.id))}))
    .filter((section) => section.rows.length > 0);

  return (
    <section className="notification-panel activity-panel" aria-label="Transfers and downloads">
      <div className="notification-heading">
        <b>Transfers &amp; downloads</b>
        <small>
          The same rows as the Android notification. Incoming and outgoing files, and app downloads, in one list.
        </small>
      </div>

      <div className="activity-tabs" role="tablist" aria-label="Filter transfer activity">
        {([
          ["now", `Now${live.length ? ` · ${live.length}` : ""}`],
          ["failed", `Needs attention${failed.length ? ` · ${failed.length}` : ""}`],
          ["finished", `Finished${finished.length ? ` · ${finished.length}` : ""}`],
        ] as [TabKey, string][]).map(([key, label]) => (
          <button
            key={key}
            role="tab"
            aria-selected={tab === key}
            className={tab === key ? "activity-tab active" : "activity-tab"}
            onClick={() => { setTab(key); setConfirmClear(false); }}
          >
            {label}
          </button>
        ))}
      </div>

      {error && <p className="activity-error" role="alert">{error}</p>}

      {!activity ? (
        <p className="activity-empty">
          Transfer activity is shown on Android, where the notification lives. On this device, use Downloads and Download history.
        </p>
      ) : loading && rows.length === 0 ? (
        <p className="activity-empty">Reading transfer activity…</p>
      ) : visible.length === 0 ? (
        <p className="activity-empty">{emptyText(tab)}</p>
      ) : (
        <div className="activity-groups">
          {visibleGroups.map((section) => (
            <div key={section.key} className="activity-group">
              <h3>{section.title}</h3>
              {section.rows.map((row) => (
                <ActivityCard
                  key={row.id}
                  row={row}
                  busy={busy === `${row.id}:cancel` || busy === `${row.id}:remove`}
                  onCancel={() => act(row, "cancel")}
                  onRemove={() => act(row, "remove")}
                />
              ))}
            </div>
          ))}
        </div>
      )}

      {groups.some((group) => group.key === "finished" && group.rows.length > 0) && (
        <div className="activity-footer">
          {confirmClear ? (
            <>
              <span>Remove {removable.length} finished {removable.length === 1 ? "row" : "rows"}? The files stay on this device.</span>
              <button className="choice" onClick={() => setConfirmClear(false)}>Keep</button>
              <button className="choice danger-choice" disabled={busy === "clear"} onClick={clearFinished}>Remove</button>
            </>
          ) : (
            <button className="choice" onClick={() => setConfirmClear(true)}>Clear finished</button>
          )}
        </div>
      )}

      <div className="activity-footer">
        {onOpenTransferScreen && (
          <button className="choice" onClick={onOpenTransferScreen}>Open transfer screen</button>
        )}
        {onClose && <button className="choice" onClick={onClose}>Close</button>}
      </div>
    </section>
  );
}

function emptyText(tab: TabKey): string {
  if (tab === "now") return "Nothing is transferring right now. Started transfers appear here, with whether they are incoming or outgoing.";
  if (tab === "failed") return "Nothing needs attention. Failed and declined transfers stay here until you remove them.";
  return "Nothing has finished yet. Completed and cancelled transfers stay here until you clear them.";
}

function ActivityCard({row, busy, onCancel, onRemove}: {row: ActivityRow; busy: boolean; onCancel: () => void; onRemove: () => void}) {
  const percent = row.size > 0 ? Math.min(100, Math.max(0, Math.round((row.offset / row.size) * 100))) : 0;
  const determinate = row.size > 0 && !isTerminal(row.state);
  const state = String(row.state);
  const removable = canRemove(row);
  return (
    <article className={`activity-row state-${state}`}>
      <div className="activity-row-main">
        <span className={`direction-badge ${row.direction === "send" ? "outgoing" : "incoming"}`}>
          {directionLabel(row)}
        </span>
        <div className="activity-row-text">
          <strong>{row.name || "Transfer"}</strong>
          <small>{activityTitle(row)} · {activityDetail(row)}</small>
          {determinate && (
            <div className="activity-progress" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}>
              <span style={{width: `${percent}%`}} />
            </div>
          )}
        </div>
        {row.kind === "download" && <span className="activity-kind">App download</span>}
      </div>
      <div className="activity-row-actions">
        <button className={removable ? "choice" : "choice danger-choice"} disabled={busy} onClick={removable ? onRemove : onCancel}>
          {busy ? "…" : removable ? "Remove" : "Cancel"}
        </button>
      </div>
    </article>
  );
}
