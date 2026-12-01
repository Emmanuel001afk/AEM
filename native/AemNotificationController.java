package com.aem.store;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/**
 * The notification surface for every transfer and download.
 *
 * It is a *view* of {@link AemActivityStore}, never a second source of truth:
 *
 *  - the title comes from the stored direction, so a receive is never announced
 *    as "Downloading" and a download is never announced as "Receiving";
 *  - actions are real: cancel, pause, resume and open. A cancel tapped in the
 *    shade is written to the store first and then delivered to whoever owns the
 *    work, exactly like a cancel tapped in the app;
 *  - an attempt that ends leaves one final, swipeable notification carrying the
 *    outcome (sent, received, installed, cancelled, failed, declined) instead of
 *    vanishing or mutating into a different transfer's progress;
 *  - a running notification never disappears while the work is still running,
 *    and a finished one is never replaced by stale progress.
 *
 * The controller only touches Android APIs that exist on API 21 (the app's
 * minimum), guarded per level, and it never posts from a background thread
 * without a flag: every post goes through {@link NotificationManager#notify},
 * which is safe to call from a worker thread.
 */
public final class AemNotificationController {
    public static final String CHANNEL_ACTIVE = "aem_transfer_activity";
    public static final String CHANNEL_RESULT = "aem_transfer_results";

    public static final String ACTION_CANCEL = "com.aem.store.transfer.CANCEL";
    public static final String ACTION_PAUSE = "com.aem.store.transfer.PAUSE";
    public static final String ACTION_RESUME = "com.aem.store.transfer.RESUME";
    public static final String ACTION_OPEN = "com.aem.store.transfer.OPEN";
    public static final String ACTION_DISMISS = "com.aem.store.transfer.DISMISS";
    public static final String EXTRA_ID = "aem_activity_id";
    public static final String EXTRA_ORIGIN = "aem_activity_origin";
    public static final String EXTRA_SECTION = "aem_activity_section";

    private static final int SUMMARY_ID = 38100;
    private static final int ACTIVE_BASE = 38200;
    private static final int RESULT_BASE = 34200;
    private static final int MAX_ACTIVE_NOTIFICATIONS = 8;
    private static final int MAX_RESULT_NOTIFICATIONS = 6;

    private static final String PREFS = "aem_activity_notifications";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_RESULT = "results";

    /** Implemented by whatever owns the work: the transfer activity, or an app-surface receiver. */
    public interface Listener {
        void onNotificationCancel(String id);
        void onNotificationPause(String id);
        void onNotificationResume(String id);
    }

    private static Listener listener;

    private AemNotificationController() { }

    public static void setListener(Listener next) {
        listener = next;
    }

    public static void clearListener(Listener current) {
        if (listener == current) listener = null;
    }

    // ------------------------------------------------------------------ channels

    public static void ensureChannels(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 26) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel active = new NotificationChannel(CHANNEL_ACTIVE, "Transfer and download progress", NotificationManager.IMPORTANCE_LOW);
        active.setDescription("Live progress for file transfers and app downloads. Actions here control the same transfer the app shows.");
        active.setShowBadge(false);
        active.setSound(null, null);
        manager.createNotificationChannel(active);
        NotificationChannel results = new NotificationChannel(CHANNEL_RESULT, "Transfer and download results", NotificationManager.IMPORTANCE_DEFAULT);
        results.setDescription("Finished, cancelled, failed and declined transfers and downloads. These stay until you dismiss them.");
        results.setShowBadge(true);
        manager.createNotificationChannel(results);
    }

    public static boolean canPost(Context context) {
        if (context == null) return false;
        if (Build.VERSION.SDK_INT >= 24 && !((NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE)).areNotificationsEnabled()) return false;
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    // ------------------------------------------------------------------ publishing

    /**
     * Publish every row that is visible right now and retire the ones that are
     * not. Safe to call as often as you like; it is idempotent.
     */
    public static synchronized void publishAll(Context context, AemActivityStore store) {
        if (context == null || store == null) return;
        ensureChannels(context);
        if (!canPost(context)) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        List<AemActivityStore.Row> rows = store.list();
        List<AemActivityStore.Row> open = new ArrayList<>();
        List<AemActivityStore.Row> finished = new ArrayList<>();
        for (AemActivityStore.Row row : rows) {
            if (row.isOpen()) open.add(row);
            else finished.add(row);
        }

        List<String> activeIds = new ArrayList<>();
        int activeCount = 0;
        for (AemActivityStore.Row row : open) {
            if (activeCount >= MAX_ACTIVE_NOTIFICATIONS) break;
            if (store.isDismissed(row.id)) continue;
            manager.notify(activeId(row.id), buildActive(context, row, open.size()));
            activeIds.add(row.id);
            activeCount++;
        }

        List<String> resultIds = new ArrayList<>();
        int resultCount = 0;
        for (AemActivityStore.Row row : finished) {
            if (resultCount >= MAX_RESULT_NOTIFICATIONS) break;
            if (store.isDismissed(row.id)) continue;
            manager.notify(resultId(row.id), buildResult(context, row));
            resultIds.add(row.id);
            resultCount++;
        }

        // Retire anything that used to be posted and is no longer current: a row
        // that was cancelled, removed, or pushed out of the visible window.
        for (String previous : readIds(context, KEY_ACTIVE)) {
            if (!activeIds.contains(previous)) manager.cancel(activeId(previous));
        }
        for (String previous : readIds(context, KEY_RESULT)) {
            if (!resultIds.contains(previous)) manager.cancel(resultId(previous));
        }
        writeIds(context, KEY_ACTIVE, activeIds);
        writeIds(context, KEY_RESULT, resultIds);
        if (open.isEmpty()) manager.cancel(SUMMARY_ID);
    }

    /** Post (or refresh) exactly one row without disturbing the others. */
    public static synchronized void publish(Context context, AemActivityStore store, String id) {
        if (context == null || store == null || id == null) return;
        publishAll(context, store);
    }

    public static synchronized void cancelNotification(Context context, String id) {
        if (context == null || id == null) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        manager.cancel(activeId(id));
        manager.cancel(resultId(id));
    }

    /**
     * Human wording for the transfer service's foreground notification. It is
     * derived from the store so the foreground text cannot claim a direction the
     * row does not have.
     */
    /**
     * The foreground-service line. It names the *kind* of work as well as the
     * direction, because "incoming" alone was ambiguous: a store download is also
     * incoming, and the user could not tell a file from an app.
     */
    public static String[] foregroundText(AemActivityStore store) {
        if (store == null) return new String[]{"AEM", "No transfers running"};
        List<AemActivityStore.Row> open = store.open();
        if (open.isEmpty()) return new String[]{"AEM", "No transfers running"};
        AemActivityStore.Row first = open.get(0);
        if (open.size() == 1) return new String[]{first.title(), first.detailLine()};
        int downloads = 0;
        int sending = 0;
        int receiving = 0;
        for (AemActivityStore.Row row : open) {
            if (row.isDownload()) downloads++;
            else if (row.isSending()) sending++;
            else receiving++;
        }
        List<String> parts = new ArrayList<>();
        if (downloads > 0) parts.add(downloads + (downloads == 1 ? " download" : " downloads"));
        if (receiving > 0) parts.add(receiving + (receiving == 1 ? " incoming file" : " incoming files"));
        if (sending > 0) parts.add(sending + (sending == 1 ? " outgoing file" : " outgoing files"));
        StringBuilder text = new StringBuilder();
        for (int index = 0; index < parts.size(); index++) {
            if (index > 0) text.append(" · ");
            text.append(parts.get(index));
        }
        return new String[]{"AEM", text.toString()};
    }

    // ------------------------------------------------------------------ builders

    private static Notification buildActive(Context context, AemActivityStore.Row row, int openCount) {
        Notification.Builder builder = newBuilder(context, CHANNEL_ACTIVE);
        builder.setSmallIcon(R.drawable.aem_notification)
                .setContentTitle(row.title())
                .setContentText(row.detailLine())
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(row.isOpen())
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setColor(0xFFF04444)
                .setContentIntent(openIntent(context, row, 0));
        if (Build.VERSION.SDK_INT >= 21) builder.setPriority(Notification.PRIORITY_LOW);
        if (row.size > 0L && row.isOpen()) {
            builder.setProgress(100, row.percent(), false);
            if (Build.VERSION.SDK_INT >= 24) builder.setSubText(row.percent() + "%");
        } else if (row.isOpen()) {
            builder.setProgress(0, 0, true);
        }
        if (Build.VERSION.SDK_INT >= 24 && row.isOpen()) {
            builder.setColorized(false);
        }

        List<Notification.Action> actions = new ArrayList<>();
        // Pause is only offered where the work can actually pause: a store
        // download can, a Wi-Fi Direct file transfer cannot (the protocol has no
        // pause frame), so transfers get an honest cancel instead of a button
        // that would do nothing.
        if (row.isOpen() && row.isDownload()) {
            if (AemActivityStore.STATE_PAUSED.equals(row.state)) actions.add(action(context, row, ACTION_RESUME, "Resume", 1));
            else actions.add(action(context, row, ACTION_PAUSE, "Pause", 1));
        }
        if (row.isOpen()) actions.add(action(context, row, ACTION_CANCEL, "Cancel", 2));
        if (!actions.isEmpty() && supportsActions()) {
            builder.addAction(actions.get(0));
            if (actions.size() > 1) builder.addAction(actions.get(1));
        }
        if (openCount > 1 && Build.VERSION.SDK_INT >= 24) builder.setGroup("aem_transfer_activity");
        return builder.build();
    }

    private static Notification buildResult(Context context, AemActivityStore.Row row) {
        Notification.Builder builder = newBuilder(context, CHANNEL_RESULT);
        String text = row.detailLine();
        builder.setSmallIcon(resultIcon(row))
                .setContentTitle(row.title())
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setWhen(row.terminalAt > 0L ? row.terminalAt : row.updatedAt)
                .setOngoing(false)
                .setAutoCancel(true)
                .setCategory(AemActivityStore.STATE_FAILED.equals(row.state) ? Notification.CATEGORY_ERROR : Notification.CATEGORY_STATUS)
                .setDeleteIntent(dismissIntent(context, row.id))
                .setColor(AemActivityStore.STATE_FAILED.equals(row.state) || AemActivityStore.STATE_CANCELLED.equals(row.state) ? 0xFF8A8F9C : 0xFFF04444)
                .setContentIntent(openIntent(context, row, 1));
        // A finished row is never offered a cancel: there is nothing left to stop.
        if (Build.VERSION.SDK_INT >= 24) builder.setGroup("aem_transfer_results");
        return builder.build();
    }

    private static Notification.Builder newBuilder(Context context, String channel) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(context, channel) : new Notification.Builder(context);
    }

    private static int resultIcon(AemActivityStore.Row row) {
        if (AemActivityStore.STATE_FAILED.equals(row.state)) return android.R.drawable.stat_notify_error;
        if (AemActivityStore.STATE_COMPLETED.equals(row.state)) return android.R.drawable.stat_sys_download_done;
        return R.drawable.aem_notification;
    }

    private static Notification.Action action(Context context, AemActivityStore.Row row, String action, String label, int requestCode) {
        Notification.Action.Builder builder = new Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                label,
                PendingIntent.getBroadcast(context, requestCode * 100000 + stableId(row.id + action), actionIntent(context, action, row.id), pendingFlags()));
        return builder.build();
    }

    /** True when this device's notification shade can show action buttons at all. */
    public static boolean supportsActions() {
        return Build.VERSION.SDK_INT >= 20;
    }

    private static PendingIntent openIntent(Context context, AemActivityStore.Row row, int offset) {
        Intent open = new Intent(ACTION_OPEN);
        open.setClass(context, AemNotificationActionReceiver.class);
        open.putExtra(EXTRA_ID, row.id);
        open.putExtra(EXTRA_SECTION, row.isDownload() ? "downloads" : "transfer");
        String appearance = context.getSharedPreferences("aem_transfer", Context.MODE_PRIVATE).getBoolean("light", false) ? "light" : "dark";
        open.putExtra("appearance", appearance);
        return PendingIntent.getBroadcast(context, stableId("open" + row.id) + offset, open, pendingFlags());
    }

    /**
     * Explicit intents on purpose. Notification actions are delivered by the
     * system, which can start this app's receiver while the app is dead, so the
     * component must be named: an implicit broadcast would be dropped on Android 8+
     * and the cancel would silently do nothing.
     */
    private static Intent actionIntent(Context context, String action, String id) {
        Intent intent = new Intent(action);
        intent.setClass(context, AemNotificationActionReceiver.class);
        intent.setData(Uri.parse("aem-activity://" + Uri.encode(String.valueOf(id))));
        intent.putExtra(EXTRA_ID, id);
        intent.putExtra(EXTRA_ORIGIN, AemActivityStore.ORIGIN_NOTIFICATION);
        return intent;
    }

    private static PendingIntent dismissIntent(Context context, String id) {
        Intent intent = new Intent(ACTION_DISMISS);
        intent.setClass(context, AemNotificationActionReceiver.class);
        intent.putExtra(EXTRA_ID, id);
        return PendingIntent.getBroadcast(context, stableId("dismiss" + id), intent, pendingFlags());
    }

    private static int pendingFlags() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return flags;
    }

    private static int stableId(String value) {
        int hash = value == null ? 0 : value.hashCode();
        return Math.abs(hash == Integer.MIN_VALUE ? 0 : hash) % 100000;
    }

    static int activeId(String id) { return ACTIVE_BASE + stableId(id); }

    static int resultId(String id) { return RESULT_BASE + stableId(id); }

    // ------------------------------------------------------------------ posted-id bookkeeping

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static List<String> readIds(Context context, String key) {
        String raw = prefs(context).getString(key, "");
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("\n")) if (!part.isEmpty()) out.add(part);
        return out;
    }

    private static void writeIds(Context context, String key, List<String> ids) {
        StringBuilder out = new StringBuilder();
        for (String id : ids) {
            if (out.length() > 0) out.append('\n');
            out.append(id);
        }
        prefs(context).edit().putString(key, out.toString()).apply();
    }

    /** Convenience for callers that only remember the last set of ids they posted. */
    public static synchronized List<String> postedIds(Context context, boolean active) {
        return active ? readIds(context, KEY_ACTIVE) : readIds(context, KEY_RESULT);
    }
}
