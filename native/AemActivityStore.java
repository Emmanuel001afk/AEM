package com.aem.store;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One durable record of every transfer and store download this phone is doing.
 *
 * The app screen and the notification shade are two views of this store, never
 * two opinions. Before it existed, a cancel from the notification only told the
 * download thread to stop; the download thread then reported "complete" to the
 * app, so the notification vanished while the app showed a finished download, or
 * the reverse. Now every observer calls {@link #record} and renders what comes
 * back, so:
 *
 *  - a cancellation in the shade and a cancellation in the app are one row;
 *  - an attempt can end exactly once (first end wins, by the time it ended);
 *  - the direction (send/receive) and the kind (transfer/download) belong to the
 *    row and can never be re-guessed from a later callback;
 *  - finished rows survive a restart long enough to be read and deleted.
 *
 * The rules mirror `src/domain/activity.ts` (byte-identical in
 * `electron/transfer/activity.ts` for the desktop build), and
 * `tests/native/AemActivityStoreTest.java` checks them on a plain JVM.
 */
public final class AemActivityStore {
    public static final String KIND_TRANSFER = "transfer";
    public static final String KIND_DOWNLOAD = "download";
    public static final String DIRECTION_SEND = "send";
    public static final String DIRECTION_RECEIVE = "receive";

    public static final String STAGE_QUEUED = "queued";
    public static final String STAGE_TRANSFERRING = "transferring";
    public static final String STAGE_VERIFYING = "verifying";
    public static final String STAGE_INSTALLING = "installing";
    public static final String STAGE_SAVING = "saving";

    public static final String STATE_ACTIVE = "active";
    public static final String STATE_PAUSED = "paused";
    public static final String STATE_COMPLETED = "completed";
    public static final String STATE_CANCELLED = "cancelled";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_DECLINED = "declined";

    public static final String EVENT_STARTED = "started";
    public static final String EVENT_PROGRESS = "progress";
    public static final String EVENT_STAGE = "stage";
    public static final String EVENT_PAUSED = "paused";
    public static final String EVENT_RESUMED = "resumed";
    public static final String EVENT_COMPLETED = "completed";
    public static final String EVENT_CANCELLED = "cancelled";
    public static final String EVENT_FAILED = "failed";
    public static final String EVENT_DECLINED = "declined";

    public static final String ORIGIN_APP = "app";
    public static final String ORIGIN_NOTIFICATION = "notification";
    public static final String ORIGIN_SYSTEM = "system";
    public static final String ORIGIN_REMOTE = "remote";

    private static final String PREFS = "aem_activity";
    private static final String LIST_KEY = "rows";
    private static final String DISMISSED_KEY = "dismissed";
    private static final int MAX_ROWS = 200;
    private static final int MAX_DISMISSED = 200;
    private static final long TERMINAL_TTL_MS = 7L * 24L * 60L * 60L * 1000L;

    /**
     * On-disk format: one row per line, 26 unit-separator-delimited fields in this
     * order. Plain text on purpose — the same approach the existing transfer
     * history uses — so the rows can be inspected with adb and the store needs no
     * JSON library at all. Appending a field keeps older rows readable.
     */
    private static final char SEP = '\u001f';
    private static final char ROW = '\n';
    private static final int FIELD_COUNT = 26;
    private static final Pattern CONTROL = Pattern.compile("[\\u0000-\\u001f]+");

    private final SharedPreferences prefs;
    private final LinkedHashMap<String, Row> rows = new LinkedHashMap<>();
    private boolean loaded = false;

    public AemActivityStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        load();
    }

    // ------------------------------------------------------------------ model

    public static final class Row {
        public String id = "";
        public String key = "";
        public int attempt = 1;
        public String kind = KIND_TRANSFER;
        public String direction = DIRECTION_RECEIVE;
        public String peer = "";
        public String name = "";
        public long size;
        public long offset;
        public String stage = STAGE_TRANSFERRING;
        public String state = STATE_ACTIVE;
        public long startedAt;
        public long updatedAt;
        public long terminalAt;
        public long completedAt;
        public long cancelAt;
        public String cancelVia = "";
        public String origin = ORIGIN_APP;
        public String detail = "";
        public String error = "";
        public String sha256 = "";
        public String appId = "";
        public String packageIdentity = "";
        public String versionName = "";
        public int versionCode;
        public boolean resumable;

        public Row copy() {
            Row out = new Row();
            out.id = id; out.key = key; out.attempt = attempt; out.kind = kind; out.direction = direction;
            out.peer = peer; out.name = name; out.size = size; out.offset = offset; out.stage = stage;
            out.state = state; out.startedAt = startedAt; out.updatedAt = updatedAt; out.terminalAt = terminalAt;
            out.completedAt = completedAt; out.cancelAt = cancelAt; out.cancelVia = cancelVia; out.origin = origin;
            out.detail = detail; out.error = error; out.sha256 = sha256; out.appId = appId;
            out.packageIdentity = packageIdentity; out.versionName = versionName; out.versionCode = versionCode;
            out.resumable = resumable;
            return out;
        }

        public boolean isTerminal() {
            return isTerminalState(state);
        }

        public boolean isOpen() {
            return STATE_ACTIVE.equals(state) || STATE_PAUSED.equals(state);
        }

        public boolean isDownload() {
            return KIND_DOWNLOAD.equals(kind);
        }

        public boolean isSending() {
            return DIRECTION_SEND.equals(direction);
        }

        public int percent() {
            if (STATE_COMPLETED.equals(state)) return 100;
            if (size <= 0L) return 0;
            long clamped = Math.max(0L, Math.min(offset, size));
            return (int) Math.max(0L, Math.min(100L, clamped * 100L / size));
        }

        /** Direction-correct, which is the whole point of storing it. */
        public String title() {
            if (isDownload()) {
                if (STATE_COMPLETED.equals(state)) return "Installed";
                if (STATE_CANCELLED.equals(state)) return "Download cancelled";
                if (STATE_FAILED.equals(state)) return "Download failed";
                if (STATE_PAUSED.equals(state)) return "Download paused";
                if (STAGE_INSTALLING.equals(stage)) return "Installing";
                if (STAGE_VERIFYING.equals(stage)) return "Verifying download";
                return "Downloading";
            }
            boolean sending = isSending();
            if (STATE_COMPLETED.equals(state)) return sending ? "Sent" : "Received";
            if (STATE_CANCELLED.equals(state)) return sending ? "Sending cancelled" : "Receiving cancelled";
            if (STATE_FAILED.equals(state)) return sending ? "Sending interrupted" : "Receiving interrupted";
            if (STATE_DECLINED.equals(state)) return sending ? "Declined by the other phone" : "Declined";
            if (STATE_PAUSED.equals(state)) return sending ? "Sending paused" : "Receiving paused";
            if (STAGE_VERIFYING.equals(stage)) return sending ? "Verifying sent file" : "Verifying received file";
            return sending ? "Sending" : "Receiving";
        }

        public String detailLine() {
            String sizeText = size > 0L ? formatBytes(size) : "";
            String progress = size > 0L ? percent() + "% · " + formatBytes(Math.max(0L, Math.min(offset, size))) + " of " + sizeText : "";
            if (STATE_COMPLETED.equals(state)) {
                if (isDownload()) return name + (versionName.isEmpty() ? "" : " " + versionName) + (detail.isEmpty() ? "" : " · " + detail);
                return name + (sizeText.isEmpty() ? "" : " · " + sizeText) + " · SHA-256 verified";
            }
            if (STATE_CANCELLED.equals(state)) {
                String where = ORIGIN_NOTIFICATION.equals(cancelVia) ? "cancelled from the notification" : ORIGIN_APP.equals(cancelVia) ? "cancelled in the app" : "cancelled";
                return name + " · " + where;
            }
            if (STATE_FAILED.equals(state)) return name + " · " + (error.isEmpty() ? "interrupted" : error);
            if (STATE_DECLINED.equals(state)) return name + " · nothing was saved";
            if (STATE_PAUSED.equals(state)) return name + " · paused" + (resumable ? " · resumable" : "");
            String target = peer.isEmpty() ? "another device" : peer;
            return name + (progress.isEmpty() ? "" : " · " + progress) + " · " + (isSending() ? "to " : "from ") + target;
        }
    }

    // ------------------------------------------------------------------ static helpers

    public static boolean isTerminalState(String state) {
        return STATE_COMPLETED.equals(state) || STATE_CANCELLED.equals(state) || STATE_FAILED.equals(state) || STATE_DECLINED.equals(state);
    }

    public static String activityId(String key, int attempt) {
        return key + "#" + Math.max(1, attempt);
    }

    public static String activityKey(String kind, String direction, String peer, String name) {
        return kind + ":" + direction + ":" + clean(peer) + "|" + clean(name);
    }

    private static String clean(String value) {
        if (value == null) return "";
        String trimmed = value.replaceAll("[\\u0000-\\u001f|#]+", " ").trim();
        return trimmed.length() > 120 ? trimmed.substring(0, 120) : trimmed;
    }

    public static String formatBytes(long bytes) {
        double value = Math.max(0L, bytes);
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int unit = 0;
        while (value >= 1024d && unit < units.length - 1) { value /= 1024d; unit++; }
        return unit == 0 ? Math.round(value) + " B" : String.format(Locale.US, "%.1f %s", value, units[unit]);
    }

    // ------------------------------------------------------------------ persistence

    private synchronized void load() {
        if (loaded) return;
        loaded = true;
        rows.clear();
        String raw = prefs.getString(LIST_KEY, "");
        if (raw == null || raw.isEmpty()) return;
        try {
            for (String line : raw.split("\n")) {
                Row row = deserialize(line);
                if (row == null || row.id.isEmpty()) continue;
                rows.put(row.id, row);
            }
        } catch (Exception ignored) { /* a corrupt list must never block a new transfer */ }
    }

    private synchronized void persist(boolean synchronous) {
        StringBuilder out = new StringBuilder();
        List<Row> ordered = sorted();
        int keep = Math.min(MAX_ROWS, ordered.size());
        for (int index = 0; index < keep; index++) {
            if (out.length() > 0) out.append(ROW);
            out.append(serialize(ordered.get(index)));
        }
        SharedPreferences.Editor editor = prefs.edit().putString(LIST_KEY, out.toString());
        if (synchronous) editor.commit();
        else editor.apply();
    }

    private static String field(String value) {
        if (value == null) return "";
        return CONTROL.matcher(value).replaceAll(" ");
    }

    private static String serialize(Row row) {
        StringBuilder out = new StringBuilder();
        String[] values = {
                field(row.id), field(row.key), String.valueOf(row.attempt), field(row.kind), field(row.direction),
                field(row.peer), field(row.name), String.valueOf(row.size), String.valueOf(row.offset), field(row.stage),
                field(row.state), String.valueOf(row.startedAt), String.valueOf(row.updatedAt),
                String.valueOf(row.terminalAt), String.valueOf(row.completedAt), String.valueOf(row.cancelAt),
                field(row.cancelVia), field(row.origin), field(row.detail), field(row.error), field(row.sha256),
                field(row.appId), field(row.packageIdentity), field(row.versionName),
                String.valueOf(row.versionCode), row.resumable ? "1" : "0",
        };
        for (int index = 0; index < values.length; index++) {
            if (index > 0) out.append(SEP);
            out.append(values[index]);
        }
        return out.toString();
    }

    private static Row deserialize(String line) {
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(String.valueOf(SEP), -1);
        if (parts.length < FIELD_COUNT) return null;
        Row row = new Row();
        row.id = parts[0];
        row.key = parts[1];
        row.attempt = parseInt(parts[2], 1);
        row.kind = KIND_DOWNLOAD.equals(parts[3]) ? KIND_DOWNLOAD : KIND_TRANSFER;
        row.direction = DIRECTION_SEND.equals(parts[4]) ? DIRECTION_SEND : DIRECTION_RECEIVE;
        row.peer = parts[5];
        row.name = parts[6];
        row.size = parseLong(parts[7], 0L);
        row.offset = parseLong(parts[8], 0L);
        row.stage = parts[9];
        row.state = parts[10];
        row.startedAt = parseLong(parts[11], 0L);
        row.updatedAt = parseLong(parts[12], row.startedAt);
        row.terminalAt = parseLong(parts[13], 0L);
        row.completedAt = parseLong(parts[14], 0L);
        row.cancelAt = parseLong(parts[15], 0L);
        row.cancelVia = parts[16];
        row.origin = parts[17];
        row.detail = parts[18];
        row.error = parts[19];
        row.sha256 = parts[20];
        row.appId = parts[21];
        row.packageIdentity = parts[22];
        row.versionName = parts[23];
        row.versionCode = parseInt(parts[24], 0);
        row.resumable = "1".equals(parts[25]);
        return normalize(row);
    }

    private static long parseLong(String value, long fallback) {
        try { return Long.parseLong(value.trim()); } catch (Exception error) { return fallback; }
    }

    private static int parseInt(String value, int fallback) {
        try { return Integer.parseInt(value.trim()); } catch (Exception error) { return fallback; }
    }

    // ------------------------------------------------------------------ normalization

    private static String normalizeState(String state) {
        if (isTerminalState(state) || STATE_PAUSED.equals(state)) return state;
        return STATE_ACTIVE;
    }

    private static String normalizeStage(String stage) {
        if (STAGE_QUEUED.equals(stage) || STAGE_VERIFYING.equals(stage) || STAGE_INSTALLING.equals(stage) || STAGE_SAVING.equals(stage)) return stage;
        return STAGE_TRANSFERRING;
    }

    /** Every row the store hands out has been through here, so callers never re-check bounds. */
    static Row normalize(Row input) {
        Row row = input == null ? new Row() : input.copy();
        row.key = row.key == null ? "" : row.key.trim();
        if (row.key.isEmpty()) row.key = "activity:unknown";
        row.attempt = Math.max(1, row.attempt);
        row.size = Math.max(0L, row.size);
        row.startedAt = row.startedAt > 0L ? row.startedAt : (row.updatedAt > 0L ? row.updatedAt : System.currentTimeMillis());
        row.updatedAt = Math.max(row.startedAt, row.updatedAt);
        row.kind = KIND_DOWNLOAD.equals(row.kind) ? KIND_DOWNLOAD : KIND_TRANSFER;
        row.direction = DIRECTION_SEND.equals(row.direction) ? DIRECTION_SEND : DIRECTION_RECEIVE;
        row.stage = normalizeStage(row.stage);
        row.state = normalizeState(row.state);
        row.offset = Math.max(0L, Math.min(row.offset, row.size));
        if (row.id == null || row.id.trim().isEmpty()) row.id = activityId(row.key, row.attempt);
        if (row.peer == null || row.peer.trim().isEmpty()) row.peer = row.isSending() ? "another device" : "this device";
        if (row.name == null || row.name.trim().isEmpty()) row.name = "Untitled item";
        if (row.detail == null) row.detail = "";
        if (row.error == null) row.error = "";
        if (row.cancelVia == null) row.cancelVia = "";
        if (row.sha256 == null) row.sha256 = "";
        if (row.appId == null) row.appId = "";
        if (row.packageIdentity == null) row.packageIdentity = "";
        if (row.versionName == null) row.versionName = "";
        if (row.origin == null) row.origin = ORIGIN_SYSTEM;
        if (isTerminalState(row.state)) {
            if (row.terminalAt <= 0L) row.terminalAt = row.updatedAt;
            // A finished row's "last update" is the moment it finished, so the row
            // is identical no matter which observer reported the end first.
            row.updatedAt = Math.max(row.startedAt, row.terminalAt);
            if (STATE_COMPLETED.equals(row.state)) {
                row.offset = row.size;
                if (row.completedAt <= 0L) row.completedAt = row.terminalAt;
            } else {
                row.completedAt = 0L;
            }
            if (STATE_CANCELLED.equals(row.state)) {
                if (row.cancelAt <= 0L) row.cancelAt = row.terminalAt;
                row.terminalAt = row.cancelAt;
                row.resumable = false;
            } else {
                row.cancelAt = 0L;
                row.cancelVia = "";
            }
        } else {
            row.terminalAt = 0L;
            row.completedAt = 0L;
            row.cancelAt = 0L;
            row.cancelVia = "";
        }
        return row;
    }

    // ------------------------------------------------------------------ merging

    private static long terminalTimestamp(Row row) {
        long at = row.terminalAt;
        if (STATE_CANCELLED.equals(row.state) && row.cancelAt > 0L) at = at > 0L ? Math.min(at, row.cancelAt) : row.cancelAt;
        if (STATE_COMPLETED.equals(row.state) && row.completedAt > 0L) at = at > 0L ? Math.min(at, row.completedAt) : row.completedAt;
        return at > 0L ? at : row.updatedAt;
    }

    private static int terminalRank(String state) {
        if (STATE_CANCELLED.equals(state)) return 0;
        if (STATE_DECLINED.equals(state)) return 1;
        if (STATE_FAILED.equals(state)) return 2;
        return 3;
    }

    private static Row preferTerminal(Row left, Row right) {
        long leftAt = terminalTimestamp(left);
        long rightAt = terminalTimestamp(right);
        if (leftAt != rightAt) return leftAt < rightAt ? left : right;
        // Cancelling beats a completion that claims the same instant.
        int leftRank = terminalRank(left.state);
        int rightRank = terminalRank(right.state);
        if (leftRank != rightRank) return leftRank < rightRank ? left : right;
        return left.updatedAt >= right.updatedAt ? left : right;
    }

    /** Identity belongs to the attempt: a later observation can never relabel it. */
    private static Row preserveIdentity(Row base, Row next) {
        Row row = next.copy();
        row.id = base.id;
        row.key = base.key;
        row.attempt = base.attempt;
        row.kind = base.kind;
        row.direction = base.direction;
        row.startedAt = Math.min(base.startedAt, next.startedAt);
        if (!base.peer.isEmpty() && !"this device".equals(base.peer) && !"another device".equals(base.peer)) row.peer = base.peer;
        if (!base.name.isEmpty() && !"Untitled item".equals(base.name)) row.name = base.name;
        if (isTerminalState(base.state)) {
            row.terminalAt = base.terminalAt;
            row.completedAt = base.completedAt;
            row.cancelAt = base.cancelAt;
            row.cancelVia = base.cancelVia;
        }
        return row;
    }

    static Row merge(Row previous, Row next) {
        Row right = normalize(next);
        if (previous == null) return right;
        Row left = normalize(previous);
        if (!left.id.equals(right.id)) return right;
        boolean leftTerminal = left.isTerminal();
        boolean rightTerminal = right.isTerminal();
        if (leftTerminal && rightTerminal) {
            Row winner = preferTerminal(left, right);
            Row loser = winner == left ? right : left;
            Row merged = preserveIdentity(left, winner);
            if (merged.detail.isEmpty()) merged.detail = loser.detail;
            if (merged.error.isEmpty()) merged.error = loser.error;
            if (merged.cancelVia.isEmpty()) merged.cancelVia = loser.cancelVia;
            return normalize(merged);
        }
        if (leftTerminal != rightTerminal) {
            Row terminal = leftTerminal ? left : right;
            Row open = leftTerminal ? right : left;
            Row merged = preserveIdentity(left, terminal);
            if (merged.detail.isEmpty()) merged.detail = open.detail;
            if (merged.error.isEmpty()) merged.error = open.error;
            return normalize(merged);
        }
        Row winner = left.updatedAt > right.updatedAt ? left : (left.updatedAt == right.updatedAt && left.offset >= right.offset ? left : right);
        Row loser = winner == left ? right : left;
        Row merged = preserveIdentity(left, winner);
        merged.offset = Math.max(left.offset, right.offset);
        if (merged.detail.isEmpty()) merged.detail = loser.detail;
        return normalize(merged);
    }

    // ------------------------------------------------------------------ public API

    /** Rows in display order: running first (newest first), then finished (newest first). */
    public synchronized List<Row> list() {
        load();
        List<Row> out = new ArrayList<>();
        for (Row row : sorted()) out.add(row.copy());
        return out;
    }

    public synchronized List<Row> open() {
        List<Row> out = new ArrayList<>();
        for (Row row : list()) if (row.isOpen()) out.add(row);
        return out;
    }

    public synchronized Row get(String id) {
        load();
        Row row = rows.get(id);
        return row == null ? null : row.copy();
    }

    public synchronized boolean isTerminal(String id) {
        Row row = get(id);
        return row != null && row.isTerminal();
    }

    private List<Row> sorted() {
        List<Row> out = new ArrayList<>(rows.values());
        Collections.sort(out, new Comparator<Row>() {
            @Override public int compare(Row left, Row right) {
                int leftOpen = left.isOpen() ? 0 : 1;
                int rightOpen = right.isOpen() ? 0 : 1;
                if (leftOpen != rightOpen) return leftOpen - rightOpen;
                if (left.updatedAt != right.updatedAt) return Long.compare(right.updatedAt, left.updatedAt);
                return left.id.compareTo(right.id);
            }
        });
        return out;
    }

    public synchronized Row begin(Row row, String origin) {
        Row incoming = normalize(row);
        if (incoming.id.isEmpty()) incoming.id = activityId(incoming.key, incoming.attempt);
        incoming.state = STATE_ACTIVE;
        incoming.terminalAt = 0L;
        incoming.completedAt = 0L;
        incoming.cancelAt = 0L;
        incoming.cancelVia = "";
        incoming.origin = origin == null ? ORIGIN_APP : origin;
        incoming.updatedAt = Math.max(System.currentTimeMillis(), incoming.startedAt);
        // A new attempt can carry the same id (a caller may reset the counter), so
        // any "already answered" notification tap for it must be forgotten.
        AemTransferControl.reset(incoming.id);
        Row existing = rows.get(incoming.id);
        Row stored;
        if (existing == null) {
            stored = incoming;
        } else if (existing.isTerminal()) {
            // A cancelled or finished attempt is never reused in place: retrying
            // means a new attempt, otherwise the bar would restart over a file
            // that was already deleted.
            return existing.copy();
        } else {
            stored = merge(existing, incoming);
            stored.state = STATE_ACTIVE;
        }
        rows.put(stored.id, stored);
        trim();
        persist(false);
        return stored.copy();
    }

    /**
     * Record one observation. This is the only way a row changes, so the app and
     * the notification cannot disagree about the outcome.
     */
    public synchronized Row record(String event, Row row, String origin) {
        load();
        Row incoming = normalize(row);
        if (incoming.id.isEmpty()) incoming.id = activityId(incoming.key, incoming.attempt);
        incoming.origin = origin == null ? ORIGIN_SYSTEM : origin;
        long now = System.currentTimeMillis();
        incoming.updatedAt = Math.max(now, incoming.updatedAt);
        Row base = rows.get(incoming.id);
        // Refuse an impossible observation before it reaches the merge: `normalize`
        // bounds offsets, and a clamp here would read as a finished transfer.
        if (EVENT_PROGRESS.equals(event) && row != null && row.size > 0L && row.offset > row.size) {
            if (base != null) return base.copy();
        }
        Row stored;
        if (base == null) {
            incoming = applyTerminalOrOpen(incoming, event, now, origin);
            stored = incoming;
        } else {
            incoming = preserveIdentity(base, incoming);
            if (EVENT_STARTED.equals(event)) {
                if (base.isTerminal()) {
                    if (STATE_CANCELLED.equals(base.state) || STATE_COMPLETED.equals(base.state)) return base.copy();
                    stored = merge(base, incoming);
                    stored.state = STATE_ACTIVE;
                    stored.terminalAt = 0L;
                    stored.completedAt = 0L;
                    stored.cancelAt = 0L;
                    stored.cancelVia = "";
                    stored.error = "";
                    stored.updatedAt = Math.max(base.updatedAt, now);
                } else {
                    stored = merge(base, incoming);
                    stored.state = STATE_ACTIVE;
                }
            } else if (EVENT_PROGRESS.equals(event) || EVENT_STAGE.equals(event)) {
                if (base.isTerminal()) return base.copy();
                stored = merge(base, incoming);
                stored.state = base.state;
                if (EVENT_PROGRESS.equals(event)) stored.stage = base.stage;
                if (!incoming.detail.isEmpty()) stored.detail = incoming.detail;
            } else if (EVENT_PAUSED.equals(event) || EVENT_RESUMED.equals(event)) {
                if (base.isTerminal()) return base.copy();
                stored = merge(base, incoming);
                stored.state = EVENT_PAUSED.equals(event) ? STATE_PAUSED : STATE_ACTIVE;
                stored.updatedAt = Math.max(base.updatedAt, now);
                stored.origin = incoming.origin;
            } else {
                stored = applyTerminalOrOpen(merge(base, incoming), event, now, origin);
            }
        }
        stored = normalize(stored);
        rows.put(stored.id, stored);
        if (stored.isOpen()) forgetDismissal(stored.id);
        trim();
        persist(stored.isTerminal());
        return stored.copy();
    }

    /** The four end states are terminal; anything else leaves the attempt open. */
    private Row applyTerminalOrOpen(Row entry, String event, long now, String origin) {
        Row row = normalize(entry);
        // "First end wins" is decided by when the attempt ended, not by which end
        // arrived first, so replaying two ends in either order is stable.
        if (row.isTerminal() && terminalTimestamp(row) <= now) return row;
        if (EVENT_COMPLETED.equals(event)) {
            row.state = STATE_COMPLETED;
            row.stage = STAGE_SAVING;
            row.offset = row.size;
            row.terminalAt = now;
            row.completedAt = now;
            row.cancelAt = 0L;
            row.cancelVia = "";
            row.error = "";
            row.resumable = false;
        } else if (EVENT_CANCELLED.equals(event)) {
            long cancelAt = row.cancelAt > 0L ? Math.min(row.cancelAt, now) : now;
            row.state = STATE_CANCELLED;
            row.terminalAt = cancelAt;
            row.cancelAt = cancelAt;
            if (row.cancelVia.isEmpty()) row.cancelVia = ORIGIN_NOTIFICATION.equals(origin) ? ORIGIN_NOTIFICATION : (ORIGIN_APP.equals(origin) ? ORIGIN_APP : ORIGIN_SYSTEM);
            row.completedAt = 0L;
            row.resumable = false;
            if (row.detail.isEmpty()) row.detail = "Cancelled";
        } else if (EVENT_DECLINED.equals(event)) {
            row.state = STATE_DECLINED;
            row.terminalAt = now;
            row.completedAt = 0L;
            row.cancelAt = 0L;
            row.cancelVia = "";
        } else if (EVENT_FAILED.equals(event)) {
            row.state = STATE_FAILED;
            row.terminalAt = now;
            row.completedAt = 0L;
            row.cancelAt = 0L;
            row.cancelVia = "";
            if (row.error.isEmpty()) row.error = "Interrupted";
        } else {
            row.state = EVENT_PAUSED.equals(event) ? STATE_PAUSED : STATE_ACTIVE;
            row.terminalAt = 0L;
            row.completedAt = 0L;
            row.cancelAt = 0L;
            row.cancelVia = "";
        }
        row.updatedAt = Math.max(row.updatedAt, now);
        row.origin = origin == null ? ORIGIN_SYSTEM : origin;
        return normalize(row);
    }

    /**
     * Cancel from any surface. Returns the resulting row, or null when the attempt
     * had already ended — the caller must not post a "cancelled" notice for a
     * transfer that had already finished.
     */
    public synchronized Row cancel(String id, String origin) {
        Row row = get(id);
        if (row == null) return null;
        if (row.isTerminal()) return row;
        row.state = STATE_CANCELLED;
        row.origin = origin;
        row.updatedAt = System.currentTimeMillis();
        return record(EVENT_CANCELLED, row, origin);
    }

    /**
     * Remove one finished row. It never touches the bytes on disk, and it refuses a
     * running row: deleting work that is still writing would hide a transfer from
     * the app while the notification kept showing it.
     */
    public synchronized boolean remove(String id) {
        load();
        Row row = rows.get(id);
        if (row == null || !row.isTerminal()) return false;
        rows.remove(id);
        forgetDismissal(id);
        persist(true);
        return true;
    }

    /** Remove every finished row, leaving running work alone. */
    public synchronized int clearFinished() {
        load();
        List<String> remove = new ArrayList<>();
        for (Row row : rows.values()) if (row.isTerminal()) remove.add(row.id);
        for (String id : remove) rows.remove(id);
        if (!remove.isEmpty()) persist(true);
        return remove.size();
    }

    public synchronized void dismissNotification(String id) {
        Set<String> dismissed = dismissed();
        dismissed.add(id);
        List<String> trimmed = new ArrayList<>(dismissed);
        while (trimmed.size() > MAX_DISMISSED) trimmed.remove(0);
        prefs.edit().putString(DISMISSED_KEY, join(trimmed)).apply();
    }

    public synchronized boolean isDismissed(String id) {
        return dismissed().contains(id);
    }

    private void forgetDismissal(String id) {
        Set<String> dismissed = dismissed();
        if (dismissed.remove(id)) prefs.edit().putString(DISMISSED_KEY, join(new ArrayList<>(dismissed))).apply();
    }

    private Set<String> dismissed() {
        Set<String> out = new HashSet<>();
        String raw = prefs.getString(DISMISSED_KEY, "");
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("\n")) if (!part.isEmpty()) out.add(part);
        return out;
    }

    private static String join(List<String> values) {
        StringBuilder out = new StringBuilder();
        for (String value : values) {
            if (out.length() > 0) out.append('\n');
            out.append(value);
        }
        return out.toString();
    }

    /**
     * True when a newer attempt of the same thing has already started. Uploading
     * the screen's live rows must not resurrect the attempt the notification
     * cancelled once a retry exists.
     */
    public synchronized boolean isSuperseded(String id) {
        Row row = get(id);
        if (row == null) return false;
        for (Row other : rows.values()) {
            if (other.key.equals(row.key) && other.attempt > row.attempt) return true;
        }
        return false;
    }

    /** Refresh the given rows as one batch, for screens that own a live set. */
    public synchronized void sync(List<Row> live, String origin) {
        if (live == null) return;
        boolean changed = false;
        for (Row row : live) {
            if (row == null) continue;
            Row incoming = normalize(row);
            if (isSuperseded(incoming.id)) continue;
            Row stored = canonical(incoming.id);
            if (stored == null || stored.isTerminal()) continue;
            Row merged = merge(stored, incoming);
            if (merged.updatedAt == stored.updatedAt && merged.offset == stored.offset && merged.state.equals(stored.state)) continue;
            rows.put(merged.id, merged);
            changed = true;
        }
        if (changed) {
            trim();
            persist(false);
        }
    }

    /** The durable row for an id, whatever the caller's snapshot said. */
    public synchronized Row canonical(String id) {
        Row row = get(id);
        return row == null ? null : row.copy();
    }

    /** A new attempt counter for this key, so a retry never reuses a finished row. */
    public synchronized int nextAttempt(String key) {
        int attempt = 1;
        for (Row row : rows.values()) if (row.key.equals(key)) attempt = Math.max(attempt, row.attempt + 1);
        return attempt;
    }

    private void trim() {
        if (rows.size() <= MAX_ROWS) {
            // Still age out stale finished rows so the list stays useful.
            long now = System.currentTimeMillis();
            List<String> stale = new ArrayList<>();
            for (Row row : rows.values()) {
                if (row.isTerminal() && now - terminalTimestamp(row) > TERMINAL_TTL_MS) stale.add(row.id);
            }
            for (String id : stale) rows.remove(id);
            return;
        }
        List<Row> ordered = sorted();
        for (int index = MAX_ROWS; index < ordered.size(); index++) {
            Row row = ordered.get(index);
            if (row.isTerminal()) rows.remove(row.id);
        }
    }
}
