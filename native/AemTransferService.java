package com.aem.store;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps a receive session (and an in-flight transfer) alive while AEM is in the
 * background, and gives the user one live foreground notification that opens
 * Transfer.
 *
 * The wording is no longer hard-coded here. It is derived from
 * {@link AemActivityStore#open()} through
 * {@link AemNotificationController#foregroundText}, so the foreground line, the
 * per-transfer notifications and the in-app list can never disagree about what
 * is happening or in which direction. Older code posted the literal text
 * "Receiving files" even while the phone was sending, which is exactly the
 * confusion the store now prevents.
 */
public class AemTransferService extends Service {
    private static final String CHANNEL_ID = AemNotificationController.CHANNEL_ACTIVE;
    private static final int NOTIFICATION_ID = 38177;
    private static final String EXTRA_TITLE = "aem_transfer_title";
    private static final String EXTRA_TEXT = "aem_transfer_text";
    private static final String EXTRA_TICKER = "aem_transfer_ticker";

    private static AemTransferService instance;
    /**
     * Whether a foreground service is really running. The installer asks this
     * before it downloads: without a foreground service Android may freeze or
     * kill the process mid-download, and the app would only find out later.
     */
    private static volatile boolean foreground = false;

    private String title = "AEM Transfer";
    private String text = "Waiting for a nearby phone";
    private String ticker = "";
    private boolean quiet = false;

    /**
     * Start or reuse the foreground service. A later call never resets a running
     * transfer to "waiting": the default text is only used when the store has
     * nothing open.
     */
    public static void start(Context context, String title, String text) {
        if (context == null) return;
        AemTransferService service = instance;
        if (service != null) {
            service.publish(title, text);
            return;
        }
        try {
            Intent intent = new Intent(context, AemTransferService.class);
            intent.putExtra(EXTRA_TITLE, title);
            intent.putExtra(EXTRA_TEXT, text);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Exception ignored) {
            // The service is a convenience; the transfer keeps running in the activity if it cannot start.
        }
    }

    public static void update(String title, String text) {
        AemTransferService service = instance;
        if (service != null) service.publish(title, text);
    }

    /**
     * Re-derive the foreground text from the durable store. Called whenever a row
     * changes, so a cancel from the notification immediately rewrites the
     * foreground line instead of leaving it on the cancelled transfer.
     */
    public static void refresh(Context context) {
        AemTransferService service = instance;
        if (service != null) {
            String[] line = AemNotificationController.foregroundText(new AemActivityStore(service));
            service.publish(line[0], line[1]);
            return;
        }
        if (context == null) return;
        try {
            if (new AemActivityStore(context).open().isEmpty()) return;
            Intent intent = new Intent(context, AemTransferService.class);
            intent.putExtra(EXTRA_TICKER, "");
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Exception ignored) { }
    }

    /** True when a foreground service is keeping this process alive right now. */
    public static boolean isForeground() {
        return foreground && instance != null;
    }

    public static void stop(Context context) {
        foreground = false;
        if (context == null) return;
        try { context.stopService(new Intent(context, AemTransferService.class)); }
        catch (Exception ignored) { }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        foreground = true;
        AemNotificationController.ensureChannels(this);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Transfer and download progress", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Shows live file transfer and app download progress.");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        String[] line = AemNotificationController.foregroundText(new AemActivityStore(this));
        if (line[0] != null) title = line[0];
        if (line[1] != null) text = line[1];
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification());
            }
        } catch (Exception error) {
            stopSelf();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String nextTitle = intent.getStringExtra(EXTRA_TITLE);
            String nextText = intent.getStringExtra(EXTRA_TEXT);
            String nextTicker = intent.getStringExtra(EXTRA_TICKER);
            // Only trust the caller's literals while the store agrees there is work
            // in progress; otherwise the durable row wins.
            String[] line = AemNotificationController.foregroundText(new AemActivityStore(this));
            if (line[0] != null && line[1] != null) {
                title = line[0];
                text = line[1];
                quiet = false;
            } else {
                if (nextTitle != null) title = nextTitle;
                if (nextText != null) text = nextText;
            }
            if (nextTicker != null) ticker = nextTicker;
            publish(title, text);
        }
        return START_NOT_STICKY;
    }

    private void publish(String nextTitle, String nextText) {
        if (nextTitle != null && !nextTitle.trim().isEmpty()) title = nextTitle;
        if (nextText != null) text = nextText;
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(NOTIFICATION_ID, buildNotification());
        } catch (Exception ignored) { }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, AemTransferActivity.class);
        boolean light = getSharedPreferences("aem_transfer", MODE_PRIVATE).getBoolean("light", false);
        open.putExtra("appearance", light ? "light" : "dark");
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(this, 0, open, pendingFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.aem_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setColor(0xFFF04444);
        if (ticker != null && !ticker.trim().isEmpty() && Build.VERSION.SDK_INT < 26) builder.setTicker(ticker);
        // setSilent() only exists on NotificationCompat.Builder; a platform Builder would
        // need setGroupAlertBehavior. Keep the platform builder and drop the alert instead.
        if (quiet && Build.VERSION.SDK_INT < 26) builder.setDefaults(0);
        if (Build.VERSION.SDK_INT >= 21) builder.setPriority(Notification.PRIORITY_LOW);
        return builder.build();
    }

    @Override public void onDestroy() {
        foreground = false;
        instance = null;
        try { stopForeground(true); } catch (Exception ignored) { }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
