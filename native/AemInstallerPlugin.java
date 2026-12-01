package com.aem.store;

import android.app.PendingIntent;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Notification;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.provider.Settings;
import android.content.ActivityNotFoundException;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.JSArray;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@CapacitorPlugin(name="AemInstaller")
public class AemInstallerPlugin extends Plugin {
    private static final int INSTALL_RESULT = 7412;
    private static final String PREFS = "aem_installer_state";
    private static final String NOTIFICATION_CHANNEL = "aem_downloads";
    private static final int NOTIFICATION_BASE = 38000;
    private android.content.BroadcastReceiver installReceiver;
    private android.content.BroadcastReceiver packageReceiver;
    /**
     * Held while any download worker is alive. The foreground service keeps the
     * process at foreground priority; this keeps the CPU awake through a screen-off
     * doze window, which is the difference between a download that finishes
     * overnight and one that silently stops at 40 %.
     */
    private android.os.PowerManager.WakeLock wakeLock;
    private int activeWorkers = 0;

    @Override public void load() {
        super.load();
        ensureNotificationChannel();
        // Rows written by a previous process are still authoritative for what the
        // shade shows; nothing is running for them, so they must not look live.
        reconcileInterruptedDownloads();
        installReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                String dlId = intent.getStringExtra("aem_download_id");
                JSObject out = new JSObject();
                out.put("downloadId", dlId);
                int status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_FAILURE);
                out.put("success", status == android.content.pm.PackageInstaller.STATUS_SUCCESS);
                out.put("status", status);
                out.put("message", intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE));
                if (dlId != null && !dlId.isEmpty()) {
                    DownloadSpec spec = downloadSpecs.remove(dlId);
                    AemActivityStore.Row row = store().get(dlId);
                    if (row != null && !row.isTerminal()) {
                        if (status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                            store().record(AemActivityStore.EVENT_COMPLETED, row, AemActivityStore.ORIGIN_SYSTEM);
                        } else {
                            AemActivityStore.Row failed = row.copy();
                            failed.error = intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE);
                            store().record(AemActivityStore.EVENT_FAILED, failed, AemActivityStore.ORIGIN_SYSTEM);
                        }
                        AemNotificationController.publishAll(getContext(), store());
                    } else if (row == null && spec != null && status == android.content.pm.PackageInstaller.STATUS_SUCCESS) {
                        // The row was removed from the app while Android finished;
                        // still give the user one result notice.
                        publishDownload(spec, AemActivityStore.EVENT_COMPLETED, AemActivityStore.STAGE_SAVING, -1L, -1L, "Installed", "");
                    }
                    AemTransferControl.unregister(dlId, downloadOwner);
                    getContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().remove("session_" + dlId).remove("path_" + dlId).apply();
                    AemTransferService.refresh(getContext());
                }
                notifyListeners("installResult", out);
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter("com.aem.store.INSTALL_RESULT");
        if (Build.VERSION.SDK_INT >= 33) getContext().registerReceiver(installReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED);
        else getContext().registerReceiver(installReceiver, filter);

        packageReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                Uri data = intent.getData();
                String pkg = data == null ? "" : data.getSchemeSpecificPart();
                JSObject out = new JSObject();
                out.put("packageName", pkg == null ? "" : pkg);
                out.put("action", intent.getAction() == null ? "" : intent.getAction());
                notifyListeners("packageChanged", out);
            }
        };
        android.content.IntentFilter pkgFilter = new android.content.IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addDataScheme("package");
        if (Build.VERSION.SDK_INT >= 33) getContext().registerReceiver(packageReceiver, pkgFilter, android.content.Context.RECEIVER_EXPORTED);
        else getContext().registerReceiver(packageReceiver, pkgFilter);
    }

    @Override protected void handleOnResume() {
        super.handleOnResume();
        notifyListeners("appResume", new JSObject());
    }

    @Override protected void handleOnDestroy() {
        if (installReceiver != null) {
            try { getContext().unregisterReceiver(installReceiver); } catch (Exception ignored) {}
            installReceiver = null;
        }
        if (packageReceiver != null) {
            try { getContext().unregisterReceiver(packageReceiver); } catch (Exception ignored) {}
            packageReceiver = null;
        }
        super.handleOnDestroy();
    }

    private final java.util.concurrent.ConcurrentHashMap<String, HttpURLConnection> activeDownloads = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> cancelledDownloads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> pausedDownloads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentHashMap<String, DownloadSpec> downloadSpecs = new java.util.concurrent.ConcurrentHashMap<>();
    // Downloads outlive this plugin instance when the web view is recreated; the
    // durable activity store is what the app and the notification both read.
    private AemActivityStore activityStore;
    private final AemTransferControl.Owner downloadOwner = new AemTransferControl.Owner() {
        @Override public void pause(String id) { pauseDownloadById(id); }
        @Override public void resume(String id) { resumeDownloadById(id); }
        @Override public void cancel(String id) { cancelDownloadById(id, AemActivityStore.ORIGIN_NOTIFICATION); }
    };
    private void ensureNotificationChannel() {
        // One controller owns the wording, the channels and the actions, so a
        // download notification and a transfer notification cannot disagree.
        AemNotificationController.ensureChannels(getContext());
    }

    private AemActivityStore store() {
        if (activityStore == null) activityStore = new AemActivityStore(getContext());
        return activityStore;
    }
    private int notificationId(String id) { return NOTIFICATION_BASE + Math.abs(id == null ? 0 : id.hashCode() % 10000); }

    private static JSObject activityJson(AemActivityStore.Row row) {
        JSObject out = new JSObject();
        out.put("id", row.id);
        out.put("key", row.key);
        out.put("attempt", row.attempt);
        out.put("kind", row.kind);
        out.put("direction", row.direction);
        out.put("peer", row.peer);
        out.put("name", row.name);
        out.put("size", row.size);
        out.put("offset", row.offset);
        out.put("stage", row.stage);
        out.put("state", row.state);
        out.put("startedAt", row.startedAt);
        out.put("updatedAt", row.updatedAt);
        out.put("terminalAt", row.terminalAt);
        out.put("completedAt", row.completedAt);
        out.put("cancelVia", row.cancelVia);
        out.put("detail", row.detail);
        out.put("error", row.error);
        out.put("sha256", row.sha256);
        out.put("appId", row.appId);
        out.put("packageIdentity", row.packageIdentity);
        out.put("versionName", row.versionName);
        out.put("versionCode", row.versionCode);
        out.put("resumable", row.resumable);
        out.put("title", row.title());
        out.put("description", row.detailLine());
        out.put("percent", row.percent());
        out.put("terminal", row.isTerminal());
        return out;
    }

    private void notifyActivityChanged(AemActivityStore.Row row) {
        try {
            JSObject out = row == null ? new JSObject() : activityJson(row);
            notifyListeners("activityChanged", out);
        } catch (Exception ignored) { }
    }

    /** The in-app list reads the same rows the notification shade shows. */
    @PluginMethod
    public void listActivity(PluginCall call) {
        JSArray rows = new JSArray();
        try {
            for (AemActivityStore.Row row : store().list()) rows.put(activityJson(row));
        } catch (Exception ignored) { }
        JSObject out = new JSObject();
        out.put("activity", rows);
        call.resolve(out);
    }

    /** Forget one finished row. Never deletes a file the user already received. */
    @PluginMethod
    public void removeActivity(PluginCall call) {
        String id = call.getString("id", "");
        if (id == null || id.isEmpty()) id = call.getString("downloadId", "");
        if (id == null || id.isEmpty()) { call.reject("Activity ID is required"); return; }
        AemActivityStore.Row row = store().get(id);
        if (row != null && row.isOpen()) { call.reject("Finish or cancel this download before removing it", null); return; }
        store().remove(id);
        AemNotificationController.cancelNotification(getContext(), id);
        AemNotificationController.publishAll(getContext(), store());
        call.resolve();
    }

    /** Clear the finished rows only; running downloads are untouched. */
    @PluginMethod
    public void clearFinishedActivity(PluginCall call) {
        int removed = store().clearFinished();
        for (AemActivityStore.Row row : store().list()) {
            if (row.isOpen()) AemNotificationController.publish(getContext(), store(), row.id);
        }
        AemNotificationController.publishAll(getContext(), store());
        JSObject out = new JSObject();
        out.put("removed", removed);
        call.resolve(out);
    }

    /** Called on the download thread: the process must stay awake until it ends. */
    private synchronized void workerStarted() {
        activeWorkers++;
        try {
            if (wakeLock == null) {
                android.os.PowerManager power = (android.os.PowerManager) getContext().getSystemService(android.content.Context.POWER_SERVICE);
                if (power != null) wakeLock = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "aem:download");
            }
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception ignored) {
            // A denied wake lock must never stop the download itself.
        }
    }

    private synchronized void workerFinished() {
        activeWorkers = Math.max(0, activeWorkers - 1);
        try {
            if (activeWorkers == 0 && wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
        if (activeWorkers == 0 && store().open().isEmpty()) AemTransferService.stop(getContext());
    }

    /**
     * Start the foreground service *before* the first byte is requested, so the
     * process is already protected when Android would otherwise freeze it. Returns
     * false when it could not start, which the caller reports instead of pretending
     * the download will survive the app going to the background.
     */
    private boolean ensureBackgroundWork() {
        if (AemTransferService.isForeground()) return true;
        try {
            String[] line = AemNotificationController.foregroundText(store());
            AemTransferService.start(getContext(), line[0], line[1]);
        } catch (Exception ignored) {
            // Fall through to the readiness check below.
        }
        return AemTransferService.isForeground();
    }

    /**
     * Publish one download row through the shared controller. `state`, `stage`
     * and `progress` describe the same fact the store keeps, so the shade and the
     * app can never show different directions or different percentages.
     */
    private void publishDownload(DownloadSpec spec, String state, String stage, long done, long total, String detail, String error) {
        if (spec == null || spec.downloadId == null || spec.downloadId.isEmpty()) return;
        AemActivityStore.Row row = new AemActivityStore.Row();
        row.id = spec.downloadId;
        row.key = AemActivityStore.activityKey(AemActivityStore.KIND_DOWNLOAD, AemActivityStore.DIRECTION_RECEIVE, spec.packageIdentity == null || spec.packageIdentity.isEmpty() ? "AEM Store" : spec.packageIdentity, spec.filename);
        row.kind = AemActivityStore.KIND_DOWNLOAD;
        row.direction = AemActivityStore.DIRECTION_RECEIVE;
        row.peer = spec.packageIdentity == null || spec.packageIdentity.isEmpty() ? "AEM Store" : spec.packageIdentity;
        row.name = spec.filename;
        row.size = Math.max(0L, total);
        row.offset = Math.max(0L, done);
        row.stage = stage == null ? AemActivityStore.STAGE_TRANSFERRING : stage;
        row.state = state;
        row.packageIdentity = spec.packageIdentity == null ? "" : spec.packageIdentity;
        row.sha256 = spec.sha256 == null ? "" : spec.sha256;
        row.versionCode = (int) Math.max(0L, spec.versionCode);
        row.detail = detail == null ? "" : detail;
        row.error = error == null ? "" : error;
        row.startedAt = spec.startedAt;
        if (AemActivityStore.EVENT_STARTED.equals(state)) {
            store().begin(row, AemActivityStore.ORIGIN_APP);
        } else {
            store().record(state, row, AemActivityStore.ORIGIN_APP);
        }
        AemNotificationController.publishAll(getContext(), store());
        AemTransferService.refresh(getContext());
        notifyActivityChanged(store().get(spec.downloadId));
    }

    private void clearDownloadNotification(String id) { AemNotificationController.cancelNotification(getContext(), id); }

    private static final class DownloadSpec {
        final String url, filename, mode, sha256, packageIdentity, signingCert, downloadId;
        final long versionCode;
        final boolean wifiOnly, allowDowngrade, allowSameVersion;
        final long startedAt;
        DownloadSpec(String url, String filename, String mode, String sha256, String packageIdentity, String signingCert, long versionCode, String downloadId, boolean wifiOnly, boolean allowDowngrade, boolean allowSameVersion) {
            this.url=url; this.filename=filename; this.mode=mode; this.sha256=sha256; this.packageIdentity=packageIdentity; this.signingCert=signingCert;
            this.versionCode=versionCode; this.downloadId=downloadId; this.wifiOnly=wifiOnly; this.allowDowngrade=allowDowngrade; this.allowSameVersion=allowSameVersion;
            this.startedAt=System.currentTimeMillis();
        }
    }
    private static final class DownloadPausedException extends IOException {
        DownloadPausedException() { super("Download paused"); }
    }

    @PluginMethod
    public void getInstalledVersions(PluginCall call) {
        JSArray apps = new JSArray();
        try {
            JSArray requested = call.getArray("packages");
            if (requested != null && requested.length() > 0) {
                for (int i = 0; i < requested.length(); i++) {
                    String packageName = requested.getString(i);
                    addInstalled(apps, packageName);
                }
            } else {
                android.content.pm.PackageManager pm = getContext().getPackageManager();
                List<android.content.pm.PackageInfo> installedPackages;
                if (Build.VERSION.SDK_INT >= 33) {
                    installedPackages = pm.getInstalledPackages(android.content.pm.PackageManager.PackageInfoFlags.of(Build.VERSION.SDK_INT >= 28 ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES : android.content.pm.PackageManager.GET_SIGNATURES));
                } else {
                    installedPackages = pm.getInstalledPackages(Build.VERSION.SDK_INT >= 28 ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES : android.content.pm.PackageManager.GET_SIGNATURES);
                }
                for (android.content.pm.PackageInfo p : installedPackages) {
                    JSObject item = new JSObject();
                    item.put("packageName", p.packageName);
                    item.put("versionName", p.versionName == null ? "" : p.versionName);
                    item.put("versionCode", Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode);
                    item.put("lastUpdateTime", p.lastUpdateTime);
                    item.put("firstInstallTime", p.firstInstallTime);
                    item.put("signingCertificateSha256", signingCertificateSha256(p));
                    apps.put(item);
                }
            }
        } catch (Exception ignored) {}
        JSObject out = new JSObject();
        out.put("apps", apps);
        call.resolve(out);
    }

    private void addInstalled(JSArray apps, String packageName) {
        try {
            int flags = Build.VERSION.SDK_INT >= 28 ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES : android.content.pm.PackageManager.GET_SIGNATURES;
            android.content.pm.PackageInfo p = getContext().getPackageManager().getPackageInfo(packageName, flags);
            JSObject item = new JSObject();
            item.put("packageName", p.packageName);
            item.put("versionName", p.versionName == null ? "" : p.versionName);
            item.put("versionCode", Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode);
            item.put("lastUpdateTime", p.lastUpdateTime);
            item.put("firstInstallTime", p.firstInstallTime);
            item.put("signingCertificateSha256", signingCertificateSha256(p));
            apps.put(item);
        } catch (Exception ignored) {}
    }

    @PluginMethod
    public void getInstallCapability(PluginCall call) {
        JSObject out = new JSObject();
        out.put("canRequestPackageInstalls", Build.VERSION.SDK_INT < 26 || getContext().getPackageManager().canRequestPackageInstalls());
        out.put("api", Build.VERSION.SDK_INT);
        call.resolve(out);
    }

    @PluginMethod
    public void openInstallPermission(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 26) {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getContext().getPackageName()));
            getContext().startActivity(i);
        }
        call.resolve();
    }

    @PluginMethod
    public void openInstalled(PluginCall call) {
        String packageName = call.getString("packageName", "");
        if (packageName.isEmpty()) { call.reject("Package name is required"); return; }
        try {
            Intent launch = getContext().getPackageManager().getLaunchIntentForPackage(packageName);
            if (launch == null) { call.reject("Installed application has no launch activity"); return; }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(launch);
            JSObject out = new JSObject();
            out.put("started", true);
            call.resolve(out);
        } catch (Exception e) {
            call.reject(e.getMessage() == null ? "Unable to open application" : e.getMessage(), e);
        }
    }

    @PluginMethod
    public void downloadAndInstall(PluginCall call) {
        final String url = call.getString("url");
        final String filename = call.getString("filename", "aem-download.apk");
        final String mode = call.getString("mode", "split");
        final String expectedSha256 = call.getString("sha256", "");
        final String expectedPackage = call.getString("packageIdentity", "");
        final String expectedSigningCert = call.getString("signingCertificateSha256", "");
        final Long requestedVersionCode = call.getLong("versionCode", -1L);
        final long expectedVersionCode = requestedVersionCode != null && requestedVersionCode > 0 ? requestedVersionCode : -1L;
        final String downloadId = call.getString("downloadId", "");
        final boolean wifiOnly = call.getBoolean("wifiOnly", false);
        final boolean allowDowngrade = call.getBoolean("allowDowngrade", false);
        final boolean allowSameVersion = call.getBoolean("allowSameVersion", false);

        if (url == null || url.isEmpty()) { call.reject("Download URL is required"); return; }
        if (Build.VERSION.SDK_INT >= 26 && !getContext().getPackageManager().canRequestPackageInstalls()) {
            JSObject out = new JSObject(); out.put("permissionRequired", true); call.resolve(out); return;
        }

        DownloadSpec spec = new DownloadSpec(url, filename, mode, expectedSha256, expectedPackage, expectedSigningCert, expectedVersionCode, downloadId, wifiOnly, allowDowngrade, allowSameVersion);
        if (!downloadId.isEmpty()) {
            // A finished or cancelled attempt is never restarted in place: the app
            // and the shade would otherwise show progress for a file that is gone.
            AemActivityStore.Row existing = store().get(downloadId);
            if (existing != null && existing.isTerminal()) {
                JSObject ended = new JSObject();
                ended.put("downloadId", downloadId);
                ended.put("cancelled", AemActivityStore.STATE_CANCELLED.equals(existing.state));
                ended.put("alreadyEnded", true);
                ended.put("message", existing.detailLine());
                call.resolve(ended);
                return;
            }
            cancelledDownloads.remove(downloadId);
            pausedDownloads.remove(downloadId);
            downloadSpecs.put(downloadId, spec);
            AemTransferControl.register(downloadId, downloadOwner);
            publishDownload(spec, AemActivityStore.EVENT_STARTED, AemActivityStore.STAGE_QUEUED, 0L, -1L, "Starting", "");
        }
        startDownloadAndInstall(spec, call);
    }

    private void startDownloadAndInstall(final DownloadSpec spec, final PluginCall call) {
        new Thread(() -> {
            workerStarted();
            boolean backgroundReady = ensureBackgroundWork();
            if (!backgroundReady) {
                // Be honest instead of downloading something that may be frozen
                // halfway: the app can still run it, it just cannot promise the OS
                // will keep the process alive while the screen is off.
                JSObject warning = new JSObject();
                warning.put("downloadId", spec.downloadId);
                warning.put("backgroundUnavailable", true);
                warning.put("message", "Android did not allow background download; keep AEM open until this finishes");
                notifyListeners("downloadWarning", warning);
            }
            try {
                // A cancel from the notification may have landed before this worker
                // started; never download bytes the user already cancelled.
                if (!spec.downloadId.isEmpty() && store().isTerminal(spec.downloadId)) {
                    AemActivityStore.Row ended = store().get(spec.downloadId);
                    JSObject out = new JSObject();
                    out.put("downloadId", spec.downloadId);
                    out.put("cancelled", ended != null && AemActivityStore.STATE_CANCELLED.equals(ended.state));
                    out.put("alreadyEnded", true);
                    call.resolve(out);
                    return;
                }
                pausedDownloads.remove(spec.downloadId);
                ensureInstalledCompatibility(spec.packageIdentity, spec.signingCert, spec.versionCode, spec.allowDowngrade, spec.allowSameVersion);
                File downloaded = download(spec.url, spec.filename, spec.sha256, spec.downloadId, spec.wifiOnly);
                if (isCancelled(spec.downloadId)) throw new IOException("Download cancelled");
                publishDownload(spec, AemActivityStore.EVENT_STAGE, AemActivityStore.STAGE_INSTALLING, downloaded.length(), downloaded.length(), "Android installer is processing", "");
                install(downloaded, spec.mode, spec.packageIdentity, spec.signingCert, spec.versionCode, spec.downloadId);
                downloadSpecs.remove(spec.downloadId);
                JSObject out = new JSObject();
                out.put("started", true);
                out.put("file", downloaded.getAbsolutePath());
                call.resolve(out);
            } catch (DownloadPausedException e) {
                AemTransferControl.unregister(spec.downloadId, downloadOwner);
                JSObject out = new JSObject(); out.put("paused", true); out.put("downloadId", spec.downloadId); call.resolve(out);
            } catch (Exception e) {
                AemTransferControl.unregister(spec.downloadId, downloadOwner);
                if (pausedDownloads.contains(spec.downloadId)) {
                    JSObject out = new JSObject(); out.put("paused", true); out.put("downloadId", spec.downloadId); call.resolve(out); return;
                }
                downloadSpecs.remove(spec.downloadId);
                if (cancelledDownloads.remove(spec.downloadId) || store().isTerminal(spec.downloadId)) {
                    // The row's terminal state was already written by whoever
                    // cancelled it, from the app or the notification. Report the
                    // stored outcome instead of inventing a second one.
                    JSObject out = new JSObject(); out.put("cancelled", true); out.put("downloadId", spec.downloadId); call.resolve(out); return;
                }
                publishDownload(spec, AemActivityStore.EVENT_FAILED, AemActivityStore.STAGE_TRANSFERRING, 0L, -1L, "", e.getMessage() == null ? "Installation failed" : e.getMessage());
                call.reject(e.getMessage() == null ? "Installation failed" : e.getMessage(), e);
            } finally {
                // Release the wake lock on every exit path (success, pause, cancel,
                // failure) so a finished download cannot keep the CPU awake.
                workerFinished();
            }
        }, "aem-installer").start();
    }

    /**
     * After a process restart nothing is downloading. A row that still says
     * "active" is therefore a lie the user would act on (pause a ghost), so it is
     * closed once, here, with an honest reason.
     */
    private void reconcileInterruptedDownloads() {
        try {
            boolean changed = false;
            for (AemActivityStore.Row row : store().list()) {
                if (!AemActivityStore.KIND_DOWNLOAD.equals(row.kind) || !row.isOpen()) continue;
                if (downloadSpecs.containsKey(row.id)) continue;
                AemActivityStore.Row failed = row.copy();
                failed.error = "AEM was closed before this download finished";
                failed.detail = "AEM was closed before this download finished";
                store().record(AemActivityStore.EVENT_FAILED, failed, AemActivityStore.ORIGIN_SYSTEM);
                changed = true;
            }
            if (changed) AemNotificationController.publishAll(getContext(), store());
        } catch (Exception ignored) { }
    }

    private boolean isCancelled(String id) {
        return id != null && (cancelledDownloads.contains(id) || store().isTerminal(id) && AemActivityStore.STATE_CANCELLED.equals(store().get(id).state));
    }

    @PluginMethod
    public void reopenInstall(PluginCall call) {
        String id=call.getString("downloadId","");
        if(id.isEmpty()){call.reject("Download ID is required");return;}
        try {
            Intent confirm = InstallConfirmationActivity.pendingConfirmation(id);
            if (confirm == null) {
                call.reject("Android's confirmation is no longer available. Check the Android installer; if needed, start the download again.");
                return;
            }
            Intent launch = new Intent(confirm);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(launch);
            call.resolve();
        } catch (Exception e) { call.reject("Could not reopen Android's installer. Start the download again if needed.", e); }
    }
    @PluginMethod
    public void pauseDownload(PluginCall call) {
        String id = call.getString("downloadId", "");
        if (id.isEmpty()) { call.reject("Download ID is required"); return; }
        AemActivityStore.Row row = store().get(id);
        if (row != null && row.isTerminal()) { call.reject("That download already " + row.state, null); return; }
        pauseDownloadById(id);
        JSObject out = new JSObject(); out.put("paused", true); call.resolve(out);
    }

    /** Shared by the app button and the notification action. */
    void pauseDownloadById(String id) {
        if (id == null || id.isEmpty()) return;
        pausedDownloads.add(id);
        HttpURLConnection connection = activeDownloads.remove(id);
        if (connection != null) connection.disconnect();
        DownloadSpec spec = downloadSpecs.get(id);
        if (spec != null) publishDownload(spec, AemActivityStore.EVENT_PAUSED, AemActivityStore.STAGE_TRANSFERRING, -1L, -1L, "Paused", "");
    }

    @PluginMethod
    public void resumeDownload(PluginCall call) {
        String id = call.getString("downloadId", "");
        if (id.isEmpty()) { call.reject("Download ID is required"); return; }
        AemActivityStore.Row row = store().get(id);
        if (row != null && row.isTerminal()) { call.reject("That download already " + row.state + "; start it again instead", null); return; }
        DownloadSpec spec = downloadSpecs.get(id);
        if (spec == null) { call.reject("No resumable download session found"); return; }
        resumeDownloadById(id);
        JSObject out = new JSObject(); out.put("started", true); call.resolve(out);
    }

    void resumeDownloadById(String id) {
        DownloadSpec spec = downloadSpecs.get(id);
        if (spec == null) return;
        pausedDownloads.remove(id);
        AemTransferControl.register(id, downloadOwner);
        publishDownload(spec, AemActivityStore.EVENT_RESUMED, AemActivityStore.STAGE_TRANSFERRING, -1L, -1L, "Resuming", "");
        startDownloadAndInstall(spec, null);
    }

    @PluginMethod
    public void cancelDownload(PluginCall call) {
        String id = call.getString("downloadId", "");
        if (id.isEmpty()) { call.reject("Download ID is required"); return; }
        cancelDownloadById(id, AemActivityStore.ORIGIN_APP);
        JSObject out = new JSObject(); out.put("cancelled", true); call.resolve(out);
    }

    /**
     * One cancel path for the app button and the notification action. The durable
     * row is written first, so a download thread that was about to report success
     * finds a terminal row and reports "cancelled" instead of overwriting it.
     */
    void cancelDownloadById(String id, String origin) {
        if (id == null || id.isEmpty()) return;
        AemActivityStore.Row row = store().get(id);
        if (row != null && row.isTerminal()) return;
        cancelledDownloads.add(id);
        pausedDownloads.remove(id);
        if (row != null) store().record(AemActivityStore.EVENT_CANCELLED, row, origin);
        HttpURLConnection connection = activeDownloads.remove(id);
        if (connection != null) connection.disconnect();
        DownloadSpec spec = downloadSpecs.remove(id);
        if (spec != null) deletePartial(spec);
        AemTransferControl.unregister(id, downloadOwner);
        AemNotificationController.publishAll(getContext(), store());
        AemTransferService.refresh(getContext());
    }

    private void deletePartial(DownloadSpec spec) {
        try {
            File dir = new File(getContext().getCacheDir(), "aem-downloads");
            File partial = new File(dir, spec.filename.replaceAll("[^A-Za-z0-9._-]", "_") + "." + spec.downloadId.replaceAll("[^A-Za-z0-9._-]", "_") + ".part");
            if (partial.exists()) partial.delete();
        } catch (Exception ignored) { }
    }


    private File download(String source, String filename, String expectedSha256, String downloadId, boolean wifiOnly) throws Exception {
        DownloadSpec activeSpec = downloadSpecs.get(downloadId);
        if (wifiOnly && !isWifiConnected()) throw new IOException("Network unavailable: Wi-Fi-only downloads are enabled.");
        URL parsedUrl = new URL(source);
        if (!"https".equalsIgnoreCase(parsedUrl.getProtocol())) throw new IOException("Only HTTPS package URLs are supported");
        String safeId = downloadId == null ? "" : downloadId;
        File dir = new File(getContext().getCacheDir(), "aem-downloads");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create download directory");
        File partial = new File(dir, filename.replaceAll("[^A-Za-z0-9._-]", "_") + "." + safeId.replaceAll("[^A-Za-z0-9._-]", "_") + ".part");
        long existing = partial.exists() ? partial.length() : 0L;

        HttpURLConnection c = (HttpURLConnection) parsedUrl.openConnection();
        if (!safeId.isEmpty()) activeDownloads.put(safeId, c);
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(30000);
        // Without a socket-level timeout a radio that went to sleep mid-body can
        // block a read forever: the wake lock then holds the CPU for a download
        // that will never finish. 90 s of silence is a dead connection, not slow Wi-Fi.
        c.setReadTimeout(90000);
        c.setRequestProperty("User-Agent", "AEM Store");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (existing > 0) c.setRequestProperty("Range", "bytes=" + existing + "-");
        c.connect();
        int status = c.getResponseCode();
        if (status == 416 && existing > 0) {
            c.disconnect();
            partial.delete();
            existing = 0L;
            c = (HttpURLConnection) parsedUrl.openConnection();
            if (!safeId.isEmpty()) activeDownloads.put(safeId, c);
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(30000);
            c.setReadTimeout(90000);
            c.setRequestProperty("User-Agent", "AEM Store");
            c.setRequestProperty("Accept-Encoding", "identity");
            c.connect();
            status = c.getResponseCode();
        }
        if (status < 200 || status >= 300) {
            activeDownloads.remove(safeId);
            c.disconnect();
            throw new IOException("Network error: HTTP " + status);
        }

        boolean append = existing > 0 && status == HttpURLConnection.HTTP_PARTIAL;
        if (!append) existing = 0L;
        long total = c.getContentLengthLong();
        if (total > 0 && append) total += existing;
        if (activeSpec != null) publishDownload(activeSpec, AemActivityStore.EVENT_PROGRESS, AemActivityStore.STAGE_TRANSFERRING, existing, total, "Downloading", "");
        long done = existing, lastEmit = 0, lastNotify = 0;
        try (InputStream in = new BufferedInputStream(c.getInputStream());
             OutputStream os = new BufferedOutputStream(new FileOutputStream(partial, append))) {
            byte[] buf = new byte[1024 * 64];
            int n;
            while ((n = in.read(buf)) >= 0) {
                // A paused row keeps its .part file; the next attempt sends a Range
                // header and continues from `existing` instead of restarting.
                if (n == 0) continue;
                if (cancelledDownloads.contains(downloadId) || isCancelled(downloadId)) throw new IOException("Download cancelled");
                if (pausedDownloads.contains(downloadId)) throw new DownloadPausedException();
                os.write(buf, 0, n);
                done += n;
                long now = System.currentTimeMillis();
                // One notification update every 500 ms: the shade stays live without
                // the framework dropping frames on a slow phone.
                if (activeSpec != null && now - lastNotify >= 500L) {
                    lastNotify = now;
                    publishDownload(activeSpec, AemActivityStore.EVENT_PROGRESS, AemActivityStore.STAGE_TRANSFERRING, done, total, "Downloading", "");
                }
                if (now - lastEmit >= 250 || (total > 0 && done >= total)) {
                    JSObject progress = new JSObject();
                    progress.put("downloadId", downloadId);
                    progress.put("bytesDownloaded", done);
                    progress.put("totalBytes", total);
                    notifyListeners("downloadProgress", progress);
                    lastEmit = now;
                }
            }
        } finally {
            activeDownloads.remove(downloadId);
            c.disconnect();
        }
        if (cancelledDownloads.contains(downloadId) || isCancelled(downloadId)) throw new IOException("Download cancelled");
        if (pausedDownloads.contains(downloadId)) throw new DownloadPausedException();

        String fileId = java.util.UUID.nameUUIDFromBytes(safeId.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        File out = new File(dir, fileId + "-" + filename.replaceAll("[^A-Za-z0-9._-]", "_"));
        if (out.exists()) out.delete();
        if (!partial.renameTo(out)) throw new IOException("Unable to finalize downloaded package");
        if (expectedSha256 != null && !expectedSha256.isEmpty()) {
            String actual = sha256(out);
            if (!actual.equalsIgnoreCase(expectedSha256)) {
                if (!out.delete()) out.deleteOnExit();
                throw new IOException("Package integrity check failed");
            }
        }
        // Downloading is finished, not installing: the row stays open (and the
        // notification stays live) until Android reports the install outcome.
        if (activeSpec != null) publishDownload(activeSpec, AemActivityStore.EVENT_STAGE, AemActivityStore.STAGE_VERIFYING, out.length(), out.length(), "Verified · waiting for the Android installer", "");
        return out;
    }

    private boolean isWifiConnected() {
        ConnectivityManager cm = (ConnectivityManager) getContext().getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network n = cm.getActiveNetwork();
        if (n == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(n);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buf = new byte[1024 * 64];
            int n;
            while ((n = in.read(buf)) >= 0) digest.update(buf, 0, n);
        }
        StringBuilder out = new StringBuilder();
        for (byte b : digest.digest()) out.append(String.format(Locale.US, "%02x", b));
        return out.toString();
    }

    private void install(File file, String mode, String expectedPackage, String expectedSigningCert, long expectedVersionCode, String expectedDownloadId) throws Exception {
        List<File> apks = new ArrayList<>();
        String lower = file.getName().toLowerCase(Locale.US);
        File splitStaging = null;
        try {

        if (lower.endsWith(".apk")) {
            apks.add(file);
        } else if (lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || lower.endsWith(".zip")) {
            File dir = new File(file.getParentFile(), "parts-" + System.nanoTime());
            if (!dir.mkdirs()) throw new IOException("Cannot create split staging directory");
            splitStaging = dir;
            apks.addAll(AemPackageArchive.extract(file, dir));
        } else throw new IOException("Unsupported installer file: " + file.getName());

        // PackageManager cannot parse isolated config splits on every Android version.
        // Preflight readable base metadata; PackageInstaller atomically verifies every split/signature.
        boolean readableBase = false;
        for (File apk : apks) {
            android.content.pm.PackageInfo readable = getContext().getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (readable != null) {
                validatePackage(apk, expectedPackage, expectedSigningCert, expectedVersionCode);
                readableBase = true;
            }
        }
        if (!readableBase) throw new IOException("No readable base APK; obtain a complete device-compatible package set");

        if ("system".equalsIgnoreCase(mode)) {
            if (!lower.endsWith(".apk")) throw new IOException("Android system installer mode supports .apk only; use AEM Split Installer for split-package archives.");
            long prevUpdated = 0L;
            long prevCode = -1L;
            if (expectedPackage != null && !expectedPackage.isEmpty()) {
                try {
                    android.content.pm.PackageInfo existingPkg = getContext().getPackageManager().getPackageInfo(expectedPackage, 0);
                    prevUpdated = existingPkg.lastUpdateTime;
                    prevCode = Build.VERSION.SDK_INT >= 28 ? existingPkg.getLongVersionCode() : existingPkg.versionCode;
                } catch (Exception ignored) {}
            }
            Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", file);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try { getContext().startActivity(intent); }
            catch (ActivityNotFoundException e) { throw new IOException("No Android package installer is available on this device.", e); }
            AemTransferControl.unregister(expectedDownloadId, downloadOwner);
            monitorSystemInstall(expectedPackage, expectedVersionCode, expectedDownloadId, prevUpdated, prevCode);
            return;
        }

        PackageInstaller installer = getContext().getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        long total = 0;
        for (File apk : apks) total += apk.length();
        params.setSize(total);
        if (Build.VERSION.SDK_INT >= 21 && expectedPackage != null && !expectedPackage.isEmpty()) params.setAppPackageName(expectedPackage);
        if (Build.VERSION.SDK_INT >= 31) params.setInstallScenario(android.content.pm.PackageManager.INSTALL_SCENARIO_FAST);
        if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE);

        int id = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(id);
        try {
            int i = 0;
            for (File apk : apks) {
                String name = "apk-" + (i++) + "-" + apk.getName();
                try (InputStream in = new BufferedInputStream(new FileInputStream(apk));
                     OutputStream out = session.openWrite(name, 0, apk.length())) {
                    byte[] buf = new byte[1024 * 64];
                    int n; while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                    session.fsync(out);
                }
            }
            Intent status = new Intent(getContext(), InstallConfirmationActivity.class);
            status.setAction("com.aem.store.INSTALL_STATUS");
            status.putExtra("aem_download_path", file.getAbsolutePath());
            status.putExtra("aem_download_id", expectedDownloadId);
            int requestCode = INSTALL_RESULT + (expectedDownloadId != null && !expectedDownloadId.isEmpty()
                    ? ((expectedDownloadId.hashCode() & 0x7fffffff) % 10000)
                    : (id % 10000));
            PendingIntent pi = PendingIntent.getActivity(
                    getContext(),
                    requestCode,
                    status,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
            );
            getContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putInt("session_" + expectedDownloadId, id).putString("path_" + expectedDownloadId, file.getAbsolutePath()).apply();
            session.commit(pi.getIntentSender());
        } finally {
            session.close();
        }
        } finally { AemPackageArchive.deleteTree(splitStaging); }
    }

    private void monitorSystemInstall(final String packageName, final long targetVersionCode, final String downloadId, final long previousUpdatedTime, final long previousCode) {
        if (packageName == null || packageName.isEmpty() || targetVersionCode < 0) return;
        new Thread(() -> {
            boolean installed = false;
            for (int attempt = 0; attempt < 90; attempt++) {
                try {
                    android.content.pm.PackageInfo p = getContext().getPackageManager().getPackageInfo(packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES);
                    long code = Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
                    boolean sameCodeFresh = code == targetVersionCode && (previousCode != targetVersionCode || p.lastUpdateTime > previousUpdatedTime);
                    if (sameCodeFresh) { installed = true; break; }
                } catch (Exception ignored) {}
                try { Thread.sleep(1000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            AemActivityStore.Row row = downloadId == null ? null : store().get(downloadId);
            if (row != null && !row.isTerminal()) {
                if (installed) store().record(AemActivityStore.EVENT_COMPLETED, row, AemActivityStore.ORIGIN_SYSTEM);
                else {
                    AemActivityStore.Row failed = row.copy();
                    failed.error = "Installation was not completed";
                    store().record(AemActivityStore.EVENT_FAILED, failed, AemActivityStore.ORIGIN_SYSTEM);
                }
                AemNotificationController.publishAll(getContext(), store());
                AemTransferService.refresh(getContext());
            }
            JSObject out = new JSObject();
            out.put("downloadId", downloadId);
            out.put("success", installed);
            out.put("status", installed ? PackageInstaller.STATUS_SUCCESS : PackageInstaller.STATUS_FAILURE);
            out.put("message", installed ? "Installation completed" : "Installation was not completed");
            notifyListeners("installResult", out);
        }, "aem-system-install-monitor").start();
    }

    private void validatePackage(File file, String expectedPackage, String expectedSigningCert, long expectedVersionCode) throws Exception {
        if (expectedPackage == null || expectedPackage.isEmpty()) return;
        String lower = file.getName().toLowerCase(Locale.US);
        File inspect = file;
        android.content.pm.PackageManager pm = getContext().getPackageManager();
        android.content.pm.PackageInfo info = pm.getPackageArchiveInfo(
                inspect.getAbsolutePath(),
                Build.VERSION.SDK_INT >= 28 ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES : android.content.pm.PackageManager.GET_SIGNATURES
        );
        if (info == null || info.packageName == null) throw new IOException("Downloaded package metadata could not be read");
        if (!expectedPackage.equals(info.packageName)) throw new IOException("Package identity mismatch: expected " + expectedPackage + " but downloaded " + info.packageName);
        long actualVersionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        if (expectedVersionCode >= 0 && actualVersionCode != expectedVersionCode) {
            throw new IOException("Version code mismatch: expected " + expectedVersionCode + " but downloaded " + actualVersionCode);
        }
        if (expectedSigningCert != null && !expectedSigningCert.isEmpty()) {
            android.content.pm.Signature[] signers = null;
            if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
                signers = info.signingInfo.hasMultipleSigners()
                        ? info.signingInfo.getApkContentsSigners()
                        : info.signingInfo.getSigningCertificateHistory();
            }
            // Some Android releases/devices do not populate PackageInfo.signingInfo when
            // inspecting an APK archive. Fall back to the legacy archive signature field;
            // this still reads the certificate embedded in the APK and lets us validate it.
            if (signers == null || signers.length == 0) {
                signers = info.signatures;
            }
            if (signers == null || signers.length == 0) {
                android.content.pm.PackageInfo legacy = pm.getPackageArchiveInfo(
                        inspect.getAbsolutePath(),
                        android.content.pm.PackageManager.GET_SIGNATURES
                );
                if (legacy != null) signers = legacy.signatures;
            }
            if (signers == null || signers.length == 0) {
                throw new IOException("Downloaded APK signature could not be read on this Android device");
            }
            boolean match = false;
            for (android.content.pm.Signature signer : signers) {
                if (expectedSigningCert.replace(":", "").equalsIgnoreCase(certSha256(signer.toByteArray()))) {
                    match = true;
                    break;
                }
            }
            if (!match) throw new IOException("Signing certificate mismatch: downloaded APK is signed by a different key.");
        }
    }

    private void ensureInstalledCompatibility(String packageName, String expectedCert, long expectedVersionCode, boolean allowDowngrade, boolean allowSameVersion) throws Exception {
        if (packageName == null || packageName.isEmpty()) return;
        try {
            int flags = Build.VERSION.SDK_INT >= 28 ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES : android.content.pm.PackageManager.GET_SIGNATURES;
            android.content.pm.PackageInfo installed = getContext().getPackageManager().getPackageInfo(packageName, flags);
            long installedCode = Build.VERSION.SDK_INT >= 28 ? installed.getLongVersionCode() : installed.versionCode;
            if (!allowDowngrade && expectedVersionCode >= 0 && (installedCode > expectedVersionCode || (!allowSameVersion && installedCode == expectedVersionCode))) {
                throw new IOException("Installed version code " + installedCode + " is already at or newer than store version " + expectedVersionCode);
            }
            if (expectedCert != null && !expectedCert.isEmpty()) {
                if (Build.VERSION.SDK_INT >= 28) {
                    if (!getContext().getPackageManager().hasSigningCertificate(packageName, hexBytes(expectedCert), android.content.pm.PackageManager.CERT_INPUT_SHA256)) {
                        throw new IOException("Installed package signature is incompatible with this update.");
                    }
                } else {
                    String actual = signingCertificateSha256(installed);
                    if (!actual.isEmpty() && !expectedCert.replace(":", "").replace(" ", "").equalsIgnoreCase(actual)) {
                        throw new IOException("Installed package signature is incompatible with this update.");
                    }
                }
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
    }

    private String signingCertificateSha256(android.content.pm.PackageInfo p) {
        try {
            android.content.pm.Signature[] signers = null;
            if (Build.VERSION.SDK_INT >= 28 && p.signingInfo != null) {
                signers = p.signingInfo.getApkContentsSigners();
            }
            if (signers == null || signers.length == 0) signers = p.signatures;
            if (signers == null || signers.length == 0) return "";
            return certSha256(signers[0].toByteArray());
        } catch (Exception ignored) { return ""; }
    }

    private String certSha256(byte[] bytes) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        byte[] digest = d.digest(bytes);
        StringBuilder out = new StringBuilder();
        for (byte b : digest) out.append(String.format(Locale.US, "%02x", b));
        return out.toString();
    }

    private byte[] hexBytes(String value) {
        String h = value.replace(":", "").replace(" ", "").trim();
        if ((h.length() & 1) != 0) throw new IllegalArgumentException("Invalid signing certificate digest");
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
}
