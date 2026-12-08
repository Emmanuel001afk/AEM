package com.aem.store;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * AEM Transfer: direct phone-to-phone transfer over Wi-Fi Direct.
 *
 * The screen is a first-class part of the AEM Store experience: same palette, type
 * scale, card language and section navigation. The wire protocol is deliberately
 * small and defensive: a handshake token is required before any bytes flow, the
 * receiver explicitly accepts the transfer, every file is verified with SHA-256,
 * and interrupted transfers resume from the receiver's reported offsets.
 */
public class AemTransferActivity extends Activity {
    private static final int PORT = 38177;
    /** A dropped local service is common while the group is still forming; retry a few times. */
    private static final int MAX_ADVERTISEMENT_ATTEMPTS = 3;
    private static final int PROTOCOL = 6;
    private static final int PERM_NEARBY = 7001;
    private static final int PERM_MEDIA = 7002;
    private static final int PERM_NOTIFICATIONS = 7003;
    private static final int REQ_FILES = 7010;
    private static final int REQ_FOLDER = 7011;

    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private static final String PREFS = "aem_transfer";
    private static final String HISTORY_PREFS = "aem_transfer_history";
    private static final String HISTORY_KEY = "items";
    private static final String TRANSFER_FOLDER = "AEM Transfer";
    /**
     * What every surface says about where a received file lives. Received files are written
     * inside the app's own storage (`Android/data/com.aem.store/files/Download/AEM Transfer/`),
     * which is what a transfer needs to work without asking for storage permission on every
     * Android version. That path is not what a person means by "Downloads", so a verified file
     * is also copied, best effort, into the public `Download/AEM Transfer/` folder, and the
     * wording is derived from one constant instead of forty string literals.
     */
    private static final String SAVED_WHERE = "Downloads/AEM Transfer";
    private static final String ACTION_INSTALL_STATUS = "com.aem.store.AEM_TRANSFER_INSTALL";
    /** Key the notification actions use to reach this screen's transfer owner. */
    private static final String OWNER_KEY = "aem.transfer.activity";
    /** Notification actions arrive here through {@link AemTransferControl}. */
    static final String ACTION_NOTIFICATION_CONTROL = "com.aem.store.transfer.CONTROL";
    private static final String TIMING_TAG = "AEM_TRANSFER_TIMING";

    private static final long MAX_ITEM_BYTES = 50L * 1024L * 1024L * 1024L;
    private static final long MAX_TOTAL_BYTES = 200L * 1024L * 1024L * 1024L;
    private static final int MAX_ITEMS = 2000;

    private static final int TONE_ACCENT = 0;
    private static final int TONE_SUCCESS = 1;
    private static final int TONE_WARNING = 2;
    private static final int TONE_DANGER = 3;

    // ------------------------------------------------------------------ state

    private boolean lightTheme = false;
    private boolean uiBuilt = false;
    private SharedPreferences prefs;

    private String section = "Transfer";           // Transfer | Downloads | History
    private String category = "Apps";               // Apps | Photos | Videos | Music | Files
    private volatile boolean receiveMode = false;
    private volatile boolean nearby = false;        // discovery screen
    private volatile boolean scanning = false;
    private volatile boolean receivePreparing = false;
    private volatile boolean receiving = false;
    private volatile boolean receiveArmed = false;
    private volatile boolean connected = false;
    /** True only when this start was sent with a high `groupOwnerIntent` on purpose. */
    private boolean senderWantsGroupOwner = false;
    /** How many times Android reported this phone as the group owner for one attempt. */
    private int ownerReports = 0;
    /** The last connection info Android delivered, so the receiver can read its role. */
    private volatile WifiP2pInfo lastGroupInfo = null;
    /** Set when this start went out as the client; the server retries symmetrically. */
    private volatile boolean senderServesLink = false;
    /** "High speed" band preference; on unless the user turns it off. */
    /** The band Android actually gave the group: "5ghz", "2.4ghz", or "" if unknown. */
    private volatile String actualBand = "";
    /** The peer this link attempt targets, kept so a group renegotiation can retry it. */
    private volatile Peer connectPeer = null;
    /** Address/port from a typed or pasted code, used when discovery never worked. */
    private volatile String manualHost = null;
    private volatile int manualPort = PORT;
    /** The group owner address last reported by Android, shown in the receiver's code. */
    private volatile String groupOwnerAddress = null;

    private volatile boolean senderRole = false;
    private volatile String activeHost = null;
    private volatile String remoteName = null;
    private volatile String remoteToken = null;
    private volatile String localToken = null;
    private volatile String senderToken = null;
    /** How many times the advertisement was retried before telling the person. */
    private int advertisementAttempts = 0;
    private volatile boolean receiverGroupPolling = false;

    // ---- the simple path: a plain socket over the Wi-Fi these phones already share.
    /** "auto" (LAN first, Wi-Fi Direct as fallback) or "direct" (the private link only). */
    private String transferRoute = "auto";
    private volatile LanTransfer.Server lanServer = null;
    private volatile String lanAddress = "";
    private volatile boolean lanReceiving = false;
    /**
     * How long the code on screen stays a key. The Wi-Fi Direct code is protected by the
     * group; a LAN code faces every phone on the network, and five characters is only 33
     * million possibilities — small enough to walk with a script. Re-issuing it after five
     * minutes bounds the window without asking the person to do anything.
     */
    private static final long LAN_CODE_LIFETIME_MS = 5L * 60L * 1000L;
    private volatile long localCodeIssuedAt = 0L;
    /** Wrong guesses since the last good handshake, and how many one sender may make. */
    private static final int LAN_CODE_ATTEMPTS = 5;
    private volatile int lanCodeFailures = 0;
    /**
     * DNS-SD plumbing. `_aemlan._tcp` has been a constant since the LAN path was written,
     * but nothing registered or resolved it, so "On this Wi-Fi" made people read an IP
     * address off the other phone. The receiver now advertises itself and the sender
     * lists what it finds; the five-character code stays the thing that proves intent.
     */
    private NsdManager nsdManager = null;
    private NsdManager.RegistrationListener lanRegistration = null;
    private NsdManager.DiscoveryListener lanDiscovery = null;
    /** Phones found on this Wi-Fi while discovery runs. Guarded by itself. */
    private final java.util.LinkedHashMap<String, String> lanPeers = new java.util.LinkedHashMap<>();
    private volatile boolean lanDiscovering = false;
    /**
     * `NsdManager` allows one resolve at a time and throws for a second, so finds are
     * queued and resolved one after another rather than fired from the callback thread.
     */
    private final java.util.ArrayDeque<NsdServiceInfo> lanResolveQueue = new java.util.ArrayDeque<>();
    private volatile boolean lanResolving = false;
    private final ArrayList<Socket> lanSockets = new ArrayList<>();
    private Runnable lanPoll = null;

    /** The nearby phone the person tapped, so a typed code has a route to attach to. */
    private volatile Peer codePeer = null;
    private volatile String transferId = null;

    private final AtomicBoolean sendingNow = new AtomicBoolean(false);
    private final AtomicBoolean sessionActive = new AtomicBoolean(false);
    private volatile boolean connectPending = false;
    private volatile boolean sendAborted = false;
    private Runnable activeTransferCancel = null;

    private final ArrayList<Item> selected = new ArrayList<>();
    private final HashSet<String> selectedKeys = new HashSet<>();
    private final HashSet<String> exporting = new HashSet<>();

    private final ArrayList<AppEntry> installedApps = new ArrayList<>();
    private long installedAppsAt = 0L;
    private boolean installedAppsLoading = false;
    private static final int INITIAL_APP_ROWS = 36;
    private static final int APP_ROW_PAGE_SIZE = 36;
    private int appDisplayLimit = INITIAL_APP_ROWS;
    private String appQuery = "";
    private EditText appSearch;
    private TextView appCount;
    private LinearLayout appRows;

    private String pendingPermissionAction = null;   // send | receive
    private String pendingMediaCategory = null;
    private boolean waitingForWifi = false;
    private boolean waitingForLocation = false;

    private final LinkedHashMap<String, Peer> peers = new LinkedHashMap<>();
    private Runnable peerRefreshRunnable;
    private Runnable discoveryLoop;
    private WifiP2pManager.PeerListListener peerListListener;
    private long discoveryStartedAt = 0L;
    private boolean firstPeerTimingLogged = false;
    private boolean firstDnsServiceTimingLogged = false;
    private boolean firstReceiverRecordInvalidLogged = false;
    private boolean firstReceiverTimingLogged = false;
    private long p2pConnectStartedAt = 0L;
    private Runnable busyConnectRetry;
    private static final int MAX_P2P_BUSY_RETRIES = 2;
    private static final long DISCOVERY_INTERVAL_MS = 2800L;
    private final ArrayList<ActiveReceive> activeReceives = new ArrayList<>();
    /** The rows the notification shade and the in-app list both read. */
    private AemActivityStore activityStore;
    private String transferActivityId;
    private String receiveActivityId;
    private String installActivityId;
    private int transferAttempt;
    private int receiveAttempt;
    private int installAttempt;
    private final AemTransferControl.Owner transferOwner = new AemTransferControl.Owner() {
        @Override public void pause(String id) { runOnUiThread(new Runnable() { @Override public void run() {
            toast("A file transfer cannot pause; cancel it instead");
        } }); }
        @Override public void resume(String id) { runOnUiThread(new Runnable() { @Override public void run() { startSendingSelection(); } }); }
        @Override public void cancel(String id) { runOnUiThread(new Runnable() { @Override public void run() { cancelTransferRow(id); } }); }
    };

    private static final class ActiveReceive {
        String sender;
        long total;
        volatile long done;
        int count;
        long startedAt;
        volatile boolean completed;
        TextView pctView;
        TextView detailView;
        ProgressBar progressBar;
    }

    // Bound decoded media thumbnails to a small fraction of the Java heap on low-RAM phones.
    private final LruCache<String, Bitmap> thumbnails = new LruCache<String, Bitmap>(
            (int) Math.max(1024L * 1024L, Math.min(8L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 16L))) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
    };
    private final LruCache<String, Drawable> appIcons = new LruCache<String, Drawable>(24);

    // Keep metadata/file tasks bounded; media listing can enqueue many thumbnail requests.
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final ExecutorService thumbnailIo = Executors.newFixedThreadPool(2);
    // The accept loop, an incoming request and a sender must be able to progress concurrently.
    private final ExecutorService transferIo = Executors.newFixedThreadPool(4);
    // Package exports and icon decoding are serialized to keep transient memory and CPU use low on Android Go phones.
    private final ExecutorService appExportIo = Executors.newSingleThreadExecutor();
    private final ExecutorService appIconIo = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Set<Socket> openSockets = Collections.synchronizedSet(new HashSet<Socket>());
    /** Live inbound senders; a counter, because more than one is allowed at a time. */
    private final java.util.concurrent.atomic.AtomicInteger inboundSenders = new java.util.concurrent.atomic.AtomicInteger(0);
    private final Object serverLock = new Object();

    private WifiP2pManager p2p;
    private WifiP2pManager.Channel p2pChannel;
    private BroadcastReceiver p2pReceiver;
    private BroadcastReceiver installReceiver;
    private WifiP2pDnsSdServiceInfo localService;
    private WifiP2pDnsSdServiceRequest serviceRequest;
    private ServerSocket server;

    private volatile String acceptedTransferId = null;
    private volatile String acceptedHost = null;
    private volatile Socket activeSendSocket = null;
    private AlertDialog incomingDialog;
    private File pendingInstall = null;
    private String installingName = null;

    // fixed chrome
    private FrameLayout page;
    private LinearLayout column;
    private LinearLayout tabsBar;
    private LinearLayout banner;
    private LinearLayout bannerRow;
    private View bannerDot;
    private TextView bannerTitle;
    private TextView bannerDetail;
    private TextView bannerAction;
    private ProgressBar bannerProgress;
    private ScrollView contentScroll;
    private LinearLayout content;
    private LinearLayout bottomBar;
    private TextView bottomSummary;
    private TextView bottomSend;
    private TextView bottomClear;
    private TextView bottomReview;
    private TextView headerTitle;
    private TextView headerSubtitle;

    private int bannerToken = 0;
    private long lastProgressPaint = 0L;
    private int mediaGeneration = 0;
    private Runnable appFilterRunnable;

    // ------------------------------------------------------------------ models

    private static final class Item {
        final String key;
        final String path;
        final long size;
        final Uri uri;
        final File file;

        private Item(String key, String path, long size, Uri uri, File file) {
            this.key = key;
            this.path = path;
            this.size = Math.max(0L, size);
            this.uri = uri;
            this.file = file;
        }

        static Item fromUri(Uri uri, String path, long size) {
            return new Item("uri:" + uri, path, size, uri, null);
        }

        static Item fromFile(File file, String path) {
            return new Item("file:" + file.getAbsolutePath(), path, file.length(), null, file);
        }

        String label() {
            int slash = path.lastIndexOf('/');
            return slash < 0 ? path : path.substring(slash + 1);
        }

        String extension() {
            String name = label();
            int dot = name.lastIndexOf('.');
            return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.US);
        }
    }

    private static final class AppEntry {
        final String packageName;
        final String label;
        boolean iconLoading;
        final ArrayList<ImageView> iconTargets = new ArrayList<>();
        final boolean system;

        AppEntry(String packageName, String label, boolean system) {
            this.packageName = packageName;
            this.label = label;
            this.system = system;
        }
    }

    private static final class Peer {
        final String address;
        final String name;
        final String token;
        final boolean compatible;

        Peer(String address, String name, String token, boolean compatible) {
            this.address = address;
            this.name = name;
            this.token = token;
            this.compatible = compatible;
        }
    }

    private static final class Header {
        final String path;
        final long size;

        Header(String path, long size) {
            this.path = path;
            this.size = size;
        }
    }

    /** How many times a sender renegotiates a group Android gave it, before failing. */
    private static final int MAX_GROUP_RENEGOTIATIONS = 2;

    /** Extra attempts granted for a link blip; the receiver resumes, so no bytes are repeated. */
    private static final int MAX_RESUMABLE_BLIPS = 2;

    /**
     * A dropped link is not a broken transfer. The receiver keeps committed offsets,
     * so reconnecting continues where it stopped; treating this as a hard failure was
     * what made a transfer die on phones whose Wi-Fi Direct group re-forms.
     */
    private boolean isResumableLinkError(Throwable error) {
        if (error == null) return false;
        if (error instanceof java.net.SocketException
                || error instanceof java.net.SocketTimeoutException
                || error instanceof java.net.NoRouteToHostException
                || error instanceof java.net.UnknownHostException) return true;
        String text = String.valueOf(error.getMessage()).toLowerCase(Locale.US);
        return text.contains("broken pipe") || text.contains("reset by peer")
                || text.contains("econnreset") || text.contains("etimedout")
                || text.contains("connection aborted") || text.contains("unreachable")
                || text.contains("enetdown") || text.contains("no route");
    }

    /** The stage name used in the log and in the retry wording. */
    private String errorStage(Throwable error) {
        if (error instanceof FatalTransferException) return "declined";
        if (error instanceof java.net.ConnectException) return "refused";
        if (error instanceof java.net.SocketTimeoutException) return "timeout";
        return isResumableLinkError(error) ? "link_lost" : "transfer";
    }

    private static final class FatalTransferException extends IOException {
        private static final long serialVersionUID = 1L;
        FatalTransferException(String message) { super(message); }
    }

    private static final class SpeedMeter {
        private long lastBytes = 0L;
        private long lastNanos = System.nanoTime();
        private double rate = 0d;

        String update(long bytes) {
            long now = System.nanoTime();
            long elapsed = now - lastNanos;
            if (elapsed < 250_000_000L) return label();
            double delta = Math.max(0d, (double) (bytes - lastBytes));
            double instant = delta * 1_000_000_000d / Math.max(1L, elapsed);
            rate = rate <= 0d ? instant : rate * 0.65d + instant * 0.35d;
            lastBytes = bytes;
            lastNanos = now;
            return label();
        }

        String label() {
            if (rate < 1024d * 512d) return String.format(Locale.US, "%.0f KB/s", rate / 1024d);
            if (rate < 1024d * 1024d * 1024d) return String.format(Locale.US, "%.1f MB/s", rate / (1024d * 1024d));
            return String.format(Locale.US, "%.2f GB/s", rate / (1024d * 1024d * 1024d));
        }
    }

    private static long elapsedMillisSince(long startedAt) {
        return Math.max(0L, SystemClock.elapsedRealtime() - startedAt);
    }

    private static void logTiming(String event, String fields) {
        android.util.Log.i(TIMING_TAG, "event=" + event + (fields == null || fields.isEmpty() ? "" : " " + fields));
    }

    // ------------------------------------------------------------------ lifecycle

    @Override public void onCreate(Bundle state) {
        final long startupAt = SystemClock.elapsedRealtime();
        super.onCreate(state);
        // Notification Cancel/Pause/Resume reach this screen through the shared
        // control channel, so they run exactly the code the on-screen button runs.
        AemTransferControl.register(OWNER_KEY, transferOwner);
        logTiming("activity_create", "sdk=" + Build.VERSION.SDK_INT);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        initTheme(getIntent());
        configureWindow();
        buildUi();
        logTiming("activity_stage", "stage=ui_built elapsed_ms=" + elapsedMillisSince(startupAt));
        initP2p();
        logTiming("activity_stage", "stage=p2p_initialized elapsed_ms=" + elapsedMillisSince(startupAt));
        registerInstallReceiver();
        pruneResumeFiles();
        AemNotificationController.ensureChannels(this);
        AemNotificationController.publishAll(this, activityStore());
        render();
        logTiming("activity_ready", "elapsed_ms=" + elapsedMillisSince(startupAt));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        // A notification tap says which screen it is about, so "Downloading"
        // never lands the user on the send tab.
        String requestedSection = intent.getStringExtra("section");
        if (requestedSection != null && (requestedSection.equals("Transfer") || requestedSection.equals("Downloads") || requestedSection.equals("History"))) {
            section = requestedSection;
            if ("Downloads".equals(section) || "History".equals(section)) { nearby = false; scanning = false; }
            render();
        }
        if (AemTransferControl.OP_CANCEL.equals(intent.getStringExtra("operation"))) {
            // Route to the same Runnable the on-screen Cancel uses, so there is one
            // cancel path rather than a second one that drifts.
            String cancelId = intent.getStringExtra(AemNotificationController.EXTRA_ID);
            if (AemTransferControl.OP_CANCEL.equals(AemTransferControl.takePending(cancelId))) {
                Runnable cancel = activeTransferCancel;
                if (cancel != null) cancel.run();
            }
        }
        String appearance = intent.getStringExtra("appearance");
        if (appearance == null) return;
        boolean nextLight = "light".equalsIgnoreCase(appearance);
        if (nextLight != lightTheme) {
            lightTheme = nextLight;
            buildUi();
            render();
        }
    }

    private void initTheme(Intent intent) {
        String appearance = intent == null ? null : intent.getStringExtra("appearance");
        if ("light".equalsIgnoreCase(appearance)) lightTheme = true;
        else if ("dark".equalsIgnoreCase(appearance)) lightTheme = false;
        else {
            int mode = getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            lightTheme = mode == android.content.res.Configuration.UI_MODE_NIGHT_NO;
        }
        if (prefs != null) prefs.edit().putBoolean("light", lightTheme).apply();
    }

    private void configureWindow() {
        getWindow().getDecorView().setBackgroundColor(pageColor());
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
            getWindow().setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightTheme ? mask : 0, mask);
            }
        } else {
            getWindow().setStatusBarColor(pageColor());
            getWindow().setNavigationBarColor(pageColor());
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
            if (lightTheme) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        if (pendingInstall != null && canInstallPackages()) {
            File file = pendingInstall;
            pendingInstall = null;
            installPackage(file);
        }
        if (waitingForWifi && wifiEnabled()) {
            waitingForWifi = false;
            if ("send".equals(pendingPermissionAction) || nearby) startSendFlow();
            else if (receiveMode) startReceivingFlow();
        } else if (waitingForLocation && locationEnabled()) {
            waitingForLocation = false;
            if (nearby) startSendFlow();
        }
        updateBottomBar();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            thumbnails.trimToSize(2 * 1024 * 1024);
            appIcons.trimToSize(8);
            logTiming("memory_trim", "level=" + level + " thumbnail_cache_bytes=" + thumbnails.size());
        }
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        thumbnails.evictAll();
        appIcons.evictAll();
        logTiming("low_memory", "thumbnail_and_icon_caches_cleared=true");
    }

    @Override protected void onDestroy() {
        logTiming("activity_destroy", "changing_configuration=" + isChangingConfigurations() + " finishing=" + isFinishing());
        ui.removeCallbacksAndMessages(null);
        try { if (p2pReceiver != null) unregisterReceiver(p2pReceiver); } catch (Exception ignored) { }
        try { if (installReceiver != null) unregisterReceiver(installReceiver); } catch (Exception ignored) { }
        // A real config change keeps the link alive (the manifest also pins configChanges);
        // any other destruction must release the group, the socket and the foreground service.
        if (!isChangingConfigurations()) {
            // The rows must say what really happened when the screen goes away:
            // an open row with nobody working on it is a lie the shade would keep
            // showing. Partial files stay on disk, so this is "interrupted", not
            // "cancelled".
            if (sendingNow.get() || !noInboundSender()) {
                if (transferActivityId != null && !activityEndedElsewhere(transferActivityId)) {
                    finishActivity(transferActivityId, AemActivityStore.EVENT_FAILED, "Interrupted · AEM Transfer was closed", "AEM Transfer was closed");
                }
                if (receiveActivityId != null && !activityEndedElsewhere(receiveActivityId)) {
                    finishActivity(receiveActivityId, AemActivityStore.EVENT_FAILED, "Interrupted · AEM Transfer was closed", "AEM Transfer was closed");
                }
            }
            AemTransferControl.unregister(OWNER_KEY, transferOwner);
            if (transferActivityId != null) AemTransferControl.unregister(transferActivityId, transferOwner);
            if (receiveActivityId != null) AemTransferControl.unregister(receiveActivityId, transferOwner);
            teardownLink();
            io.shutdownNow();
            thumbnailIo.shutdownNow();
            transferIo.shutdownNow();
            appExportIo.shutdownNow();
            appIconIo.shutdownNow();
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        super.onDestroy();
    }

    private void teardownLink() {
        sessionActive.set(false);
        sendingNow.set(false);
        connectPending = false;
        closeServer();
        closeLanServer();
        stopLanDiscovery();
        cancelDiscoveryLoop();
        localToken = null;
        remoteToken = null;
        acceptedTransferId = null;
        acceptedHost = null;
        connected = false;
        receiving = false;
        receivePreparing = false;
        try { if (p2p != null && p2pChannel != null) p2p.stopPeerDiscovery(p2pChannel, noop()); } catch (Exception ignored) { }
        try { if (p2p != null && p2pChannel != null && serviceRequest != null) p2p.removeServiceRequest(p2pChannel, serviceRequest, noop()); } catch (Exception ignored) { }
        try { if (p2p != null && p2pChannel != null) p2p.clearServiceRequests(p2pChannel, noop()); } catch (Exception ignored) { }
        try { if (p2p != null && p2pChannel != null && localService != null) p2p.removeLocalService(p2pChannel, localService, noop()); } catch (Exception ignored) { }
        try { if (p2p != null && p2pChannel != null) p2p.removeGroup(p2pChannel, noop()); } catch (Exception ignored) { }
        AemTransferService.stop(this);
    }

    private WifiP2pManager.ActionListener noop() {
        return new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { }
            @Override public void onFailure(int reason) { }
        };
    }

    // ------------------------------------------------------------------ activity store

    private AemActivityStore activityStore() {
        if (activityStore == null) activityStore = new AemActivityStore(this);
        return activityStore;
    }

    private void publishActivity() {
        try {
            AemNotificationController.publishAll(this, activityStore());
            AemTransferService.refresh(this);
        } catch (Exception ignored) { }
    }

    /**
     * Start a fresh attempt for one thing. Attempts are counted per key so a
     * second send of the same file never reuses the finished row (and never
     * rewrites its outcome).
     */
    private String beginActivity(String kind, String direction, String peer, String name, long size, String sha256) {
        String key = AemActivityStore.activityKey(kind, direction, peer, name);
        int attempt = activityStore().nextAttempt(key);
        AemActivityStore.Row row = new AemActivityStore.Row();
        row.key = key;
        row.attempt = attempt;
        row.id = AemActivityStore.activityId(key, attempt);
        row.kind = kind;
        row.direction = direction;
        row.peer = peer;
        row.name = name;
        row.size = Math.max(0L, size);
        row.sha256 = sha256 == null ? "" : sha256;
        row.stage = AemActivityStore.STAGE_QUEUED;
        row.state = AemActivityStore.STATE_ACTIVE;
        row.startedAt = System.currentTimeMillis();
        row.updatedAt = row.startedAt;
        row.origin = AemActivityStore.ORIGIN_APP;
        AemActivityStore.Row stored = activityStore().begin(row, AemActivityStore.ORIGIN_APP);
        publishActivity();
        return stored.id;
    }

    /**
     * Observe one row. The store decides whether the observation still applies:
     * progress after a cancel is dropped, progress after a newer retry is dropped,
     * and a terminal row is never reopened.
     */
    private void updateActivity(String id, String event, long offset, long size, String stage, String detail) {
        if (id == null) return;
        if (activityStore().isSuperseded(id)) return;
        AemActivityStore.Row row = activityStore().get(id);
        if (row == null) return;
        if (offset >= 0L) row.offset = offset;
        if (size > 0L) row.size = size;
        if (stage != null) row.stage = stage;
        if (detail != null) row.detail = detail;
        row.updatedAt = System.currentTimeMillis();
        AemActivityStore.Row stored = activityStore().record(event, row, AemActivityStore.ORIGIN_APP);
        if (stored == null) return;
        AemNotificationController.publish(this, activityStore(), stored.id);
        AemTransferService.refresh(this);
        if ("Downloads".equals(section)) scheduleRender();
    }

    private void scheduleRender() {
        ui.removeCallbacks(renderRunnable);
        ui.post(renderRunnable);
    }

    private final Runnable renderRunnable = new Runnable() {
        @Override public void run() {
            if (!isFinishing() && !isDestroyed()) render();
        }
    };

    private void finishActivity(String id, String event, String detail, String error) {
        if (id == null) return;
        AemActivityStore.Row row = activityStore().get(id);
        if (row == null) return;
        if (detail != null) row.detail = detail;
        if (error != null) row.error = error;
        activityStore().record(event, row, AemActivityStore.ORIGIN_APP);
        AemTransferControl.unregister(id, transferOwner);
        publishActivity();
    }

    /** True when the row was already ended elsewhere (a notification cancel, say). */
    private boolean activityEndedElsewhere(String id) {
        if (id == null) return false;
        AemActivityStore.Row row = activityStore().get(id);
        return row != null && row.isTerminal();
    }

    /**
     * Cancel one row from any surface. A Wi-Fi Direct session transfers the batch
     * over one socket, so cancelling the file that is on the wire ends the link
     * (the remaining files are reported as cancelled, never as failed). That is
     * the honest outcome, and it is the same one the in-app Cancel button gives.
     */
    private void cancelTransferRow(String id) {
        AemActivityStore.Row row = activityStore().get(id);
        if (row != null && !row.isTerminal()) activityStore().record(AemActivityStore.EVENT_CANCELLED, row, AemActivityStore.ORIGIN_NOTIFICATION);
        boolean active = sendingNow.get() || !noInboundSender();
        if (!active) {
            AemTransferControl.unregister(id, transferOwner);
            publishActivity();
            render();
            return;
        }
        if (!noInboundSender() && !sendingNow.get()) {
            // Stop accepting bytes for this session; the socket is closed by the
            // receive worker's own guard, which now sees a terminal row.
            receiveArmed = false;
            closeServer();
            runOnUiThread(new Runnable() { @Override public void run() {
                showBanner("Incoming transfer cancelled", "No further bytes are accepted. Partial data is kept for a resume.", TONE_ACCENT, 5000);
                render();
            } });
            publishActivity();
            return;
        }
        Runnable cancel = activeTransferCancel;
        if (cancel != null) cancel.run();
        else publishActivity();
    }

    // ------------------------------------------------------------------ palette

    private int pageColor() { return lightTheme ? Color.rgb(243, 243, 245) : Color.rgb(9, 9, 12); }
    private int accent() { return Color.rgb(240, 68, 68); }
    private int accentSoft() { return lightTheme ? Color.rgb(198, 42, 48) : Color.rgb(255, 138, 138); }
    private int ink() { return lightTheme ? Color.rgb(18, 18, 22) : Color.rgb(245, 245, 247); }
    private int secondary() { return lightTheme ? Color.rgb(92, 97, 108) : Color.rgb(170, 175, 185); }
    private int muted() { return lightTheme ? Color.rgb(112, 117, 128) : Color.rgb(132, 137, 148); }
    private int cardColor() { return lightTheme ? Color.WHITE : Color.argb(20, 255, 255, 255); }
    private int cardBorder() { return lightTheme ? Color.argb(26, 18, 18, 22) : Color.argb(32, 255, 255, 255); }
    private int sunken() { return lightTheme ? Color.argb(12, 18, 18, 22) : Color.argb(16, 255, 255, 255); }
    private int sunkenBorder() { return lightTheme ? Color.argb(18, 18, 18, 22) : Color.argb(22, 255, 255, 255); }
    private int success() { return lightTheme ? Color.rgb(20, 132, 84) : Color.rgb(76, 195, 138); }
    private int warning() { return lightTheme ? Color.rgb(166, 102, 8) : Color.rgb(245, 180, 80); }
    private int danger() { return lightTheme ? Color.rgb(198, 42, 48) : Color.rgb(255, 107, 107); }
    private int toneColor(int tone) {
        if (tone == TONE_SUCCESS) return success();
        if (tone == TONE_WARNING) return warning();
        if (tone == TONE_DANGER) return danger();
        return accentSoft();
    }

    private int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private int strokeWidth() {
        return Math.max(1, (int) (getResources().getDisplayMetrics().density + 0.5f));
    }

    private Drawable rounded(int color, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private Drawable rounded(int color, float radius, int borderColor) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        shape.setStroke(strokeWidth(), borderColor);
        return shape;
    }

    private Drawable cardBackground(float radius) {
        return rounded(cardColor(), radius, cardBorder());
    }

    private Drawable ripple(Drawable content, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, null);
    }

    private Typeface bold() { return Typeface.create(Typeface.DEFAULT, Typeface.BOLD); }

    private TextView text(String value, float sizeSp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        return view;
    }

    private TextView heading(String value, float sizeSp) {
        TextView view = text(value, sizeSp, ink());
        view.setTypeface(bold());
        view.setLetterSpacing(-0.02f);
        return view;
    }

    private TextView eyebrow(String value) {
        TextView view = text(value.toUpperCase(Locale.US), 10f, secondary());
        view.setTypeface(bold());
        view.setLetterSpacing(0.16f);
        return view;
    }

    private TextView body(String value) {
        TextView view = text(value, 13f, secondary());
        view.setLineSpacing(dp(3), 1f);
        return view;
    }

    private TextView pill(String label, boolean primary, int heightDp) {
        TextView view = text(label, 13f, primary ? Color.WHITE : ink());
        view.setTypeface(bold());
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(heightDp));
        view.setPadding(dp(16), dp(4), dp(14), dp(4));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(primary ? accent() : sunken());
        shape.setCornerRadius(dp(heightDp >= 44 ? 14 : 12));
        if (!primary) shape.setStroke(strokeWidth(), sunkenBorder());
        view.setBackground(ripple(shape, primary ? withAlpha(Color.WHITE, 60) : withAlpha(ink(), 28)));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    private TextView link(String label) {
        TextView view = text(label, 13f, accentSoft());
        view.setTypeface(bold());
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setPadding(dp(6), dp(8), dp(6), dp(8));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    private TextView tile(String label, int background, int foreground) {
        TextView view = text(label, 15f, foreground);
        view.setTypeface(bold());
        view.setGravity(Gravity.CENTER);
        view.setBackground(rounded(background, 16));
        return view;
    }

    private View spacer(int heightDp) {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(MATCH, dp(heightDp)));
        return view;
    }

    private View flexibleSpace() {
        View view = new View(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        return view;
    }

    private View divider() {
        View view = new View(this);
        view.setBackgroundColor(withAlpha(ink(), lightTheme ? 18 : 26));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, Math.max(1, strokeWidth()));
        params.setMargins(0, dp(8), 0, dp(8));
        view.setLayoutParams(params);
        return view;
    }

    // ------------------------------------------------------------------ shell UI

    private void buildUi() {
        configureWindow();
        page = new FrameLayout(this);
        page.addView(new Backdrop(this), new FrameLayout.LayoutParams(MATCH, MATCH));

        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        if (Build.VERSION.SDK_INT >= 30) {
            column.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    view.setPadding(dp(18), bars.top + dp(6), dp(18), bars.bottom + dp(10));
                    return insets;
                }
            });
        } else {
            column.setPadding(dp(18), dp(14), dp(18), dp(12));
        }

        column.addView(buildHeader());
        column.addView(buildBanner());
        column.addView(buildTabs());

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(12), 0, dp(20));
        contentScroll = new ScrollView(this);
        contentScroll.setFillViewport(true);
        contentScroll.setClipToPadding(false);
        contentScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        contentScroll.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        column.addView(contentScroll, new LinearLayout.LayoutParams(MATCH, 0, 1f));

        column.addView(buildBottomBar());

        page.addView(column, new FrameLayout.LayoutParams(MATCH, MATCH));
        setContentView(page);
        uiBuilt = true;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(0, dp(8), 0, dp(6));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView mark = text("A", 19f, Color.WHITE);
        mark.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(rounded(accent(), 11));
        LinearLayout.LayoutParams markParams = new LinearLayout.LayoutParams(dp(34), dp(34));
        markParams.setMargins(0, 0, dp(12), 0);
        row.addView(mark, markParams);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        headerTitle = heading("Transfer", 23f);
        headerSubtitle = text("Phone to phone · no cloud", 11f, secondary());
        headerSubtitle.setPadding(0, dp(2), 0, 0);
        titles.addView(headerTitle);
        titles.addView(headerSubtitle);
        row.addView(titles, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView close = text("×", 26f, ink());
        close.setGravity(Gravity.CENTER);
        close.setBackground(ripple(rounded(sunken(), 20, sunkenBorder()), withAlpha(ink(), 30)));
        close.setContentDescription("Close transfer");
        close.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { finishWithConfirmation(); }
        });
        row.addView(close, new LinearLayout.LayoutParams(dp(38), dp(38)));

        header.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        return header;
    }

    private View buildBanner() {
        banner = new LinearLayout(this);
        banner.setOrientation(LinearLayout.VERTICAL);
        banner.setPadding(dp(14), dp(11), dp(12), dp(11));
        banner.setVisibility(View.GONE);
        LinearLayout.LayoutParams bannerParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        bannerParams.setMargins(0, dp(6), 0, dp(2));
        banner.setLayoutParams(bannerParams);

        bannerRow = new LinearLayout(this);
        bannerRow.setGravity(Gravity.CENTER_VERTICAL);

        bannerDot = new View(this);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotParams.setMargins(0, 0, dp(10), 0);
        bannerRow.addView(bannerDot, dotParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        bannerTitle = text("", 13f, ink());
        bannerTitle.setTypeface(bold());
        bannerDetail = text("", 11.5f, secondary());
        bannerDetail.setPadding(0, dp(2), 0, 0);
        texts.addView(bannerTitle);
        texts.addView(bannerDetail);
        bannerRow.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        bannerAction = text("", 12f, accentSoft());
        bannerAction.setTypeface(bold());
        bannerAction.setPadding(dp(10), dp(6), dp(4), dp(6));
        bannerAction.setVisibility(View.GONE);
        bannerAction.setClickable(true);
        bannerRow.addView(bannerAction, new LinearLayout.LayoutParams(WRAP, WRAP));

        banner.addView(bannerRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        bannerProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bannerProgress.setMax(100);
        bannerProgress.setProgressTintList(ColorStateList.valueOf(accent()));
        bannerProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(MATCH, dp(4));
        progressParams.setMargins(0, dp(10), 0, dp(1));
        banner.addView(bannerProgress, progressParams);
        return banner;
    }

    private View buildTabs() {
        tabsBar = new LinearLayout(this);
        tabsBar.setOrientation(LinearLayout.HORIZONTAL);
        tabsBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabsBar.setBackground(rounded(lightTheme ? Color.argb(14, 18, 18, 22) : Color.argb(18, 255, 255, 255), 15, cardBorder()));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(44));
        params.setMargins(0, dp(8), 0, 0);
        tabsBar.setLayoutParams(params);
        return tabsBar;
    }

    private View buildBottomBar() {
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setPadding(dp(14), dp(11), dp(12), dp(11));
        bottomBar.setBackground(cardBackground(18));
        bottomBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams outer = new LinearLayout.LayoutParams(MATCH, WRAP);
        outer.setMargins(0, dp(6), 0, 0);
        bottomBar.setLayoutParams(outer);

        bottomSummary = text("", 12.5f, secondary());
        bottomSummary.setTypeface(bold());
        bottomSummary.setTextColor(ink());
        bottomBar.addView(bottomSummary, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, dp(8), 0, 0);

        bottomReview = pill("Review", false, 38);
        bottomReview.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { showSelectionDialog(); }
        });
        actions.addView(bottomReview, new LinearLayout.LayoutParams(WRAP, dp(38)));

        actions.addView(flexibleSpace(), new LinearLayout.LayoutParams(0, 1, 1f));

        bottomClear = link("Clear");
        bottomClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { clearSelection(); }
        });
        actions.addView(bottomClear, new LinearLayout.LayoutParams(WRAP, dp(38)));

        bottomSend = pill("Send", true, 40);
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(WRAP, dp(40));
        sendParams.setMargins(dp(6), 0, 0, 0);
        bottomSend.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { startSendFlow(); }
        });
        actions.addView(bottomSend, sendParams);

        bottomBar.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));
        return bottomBar;
    }

    // ------------------------------------------------------------------ render

    private void updateHeader() {
        if (headerTitle == null) return;
        if ("Downloads".equals(section)) {
            headerTitle.setText("Downloads");
            headerSubtitle.setText("Received files · open, install, share");
        } else if ("History".equals(section)) {
            headerTitle.setText("History");
            headerSubtitle.setText("What was sent and received");
        } else {
            headerTitle.setText("Transfer");
            headerSubtitle.setText("Phone to phone · no cloud");
        }
    }

    private void updateTabs() {
        if (tabsBar == null) return;
        tabsBar.removeAllViews();
        String[] names = {"Transfer", "Downloads", "History"};
        for (int index = 0; index < names.length; index++) {
            final String name = names[index];
            boolean active = name.equals(section);
            TextView cell = text(name, 12.5f, active ? Color.WHITE : secondary());
            cell.setTypeface(bold());
            cell.setGravity(Gravity.CENTER);
            if (active) cell.setBackground(rounded(accent(), 12));
            else cell.setBackground(ripple(rounded(Color.TRANSPARENT, 12), withAlpha(ink(), 20)));
            cell.setClickable(true);
            cell.setFocusable(true);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(36), 1f);
            params.setMargins(dp(1), 0, dp(1), 0);
            tabsBar.addView(cell, params);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { showSection(name); }
            });
        }
    }

    private void showSection(String name) {
        if (name.equals(section)) return;
        if (!"Transfer".equals(name) && (scanning || nearby)) {
            stopDiscovery();
            nearby = false;
            scanning = false;
        }
        section = name;
        render();
    }

    private void render() {
        if (!uiBuilt || content == null) return;
        updateHeader();
        updateTabs();
        appSearch = null;
        appCount = null;
        appRows = null;
        content.removeAllViews();
        if ("Downloads".equals(section)) {
            renderDownloads();
        } else if ("History".equals(section)) {
            renderHistory();
        } else if (nearby) {
            renderNearby();
        } else if (receiveMode) {
            renderReceive();
        } else {
            renderPicker();
        }
        updateBottomBar();
    }

    private void updateBottomBar() {
        if (bottomBar == null) return;
        boolean show = "Transfer".equals(section) && !receiveMode && !nearby && !selected.isEmpty();
        bottomBar.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        long total = 0L;
        for (Item item : selected) total += item.size;
        bottomSummary.setText(selected.size() + (selected.size() == 1 ? " item selected · " : " items selected · ") + format(total));
        bottomSend.setText(connected ? "Send now" : "Send");
    }

    private void clearSelection() {
        selected.clear();
        selectedKeys.clear();
        if ("Apps".equals(category) && appRows != null) renderAppRows();
        updateBottomBar();
        toast("Selection cleared");
    }

    private boolean isSelected(String key) {
        return selectedKeys.contains(key);
    }

    private void addItem(Item item) {
        if (item == null || selectedKeys.contains(item.key)) return;
        selectedKeys.add(item.key);
        selected.add(item);
    }

    private void removeItem(Item item) {
        selectedKeys.remove(item.key);
        selected.remove(item);
    }

    private void removeItemByKey(String key) {
        Iterator<Item> iterator = selected.iterator();
        while (iterator.hasNext()) {
            if (iterator.next().key.equals(key)) iterator.remove();
        }
        selectedKeys.remove(key);
    }

    // presentational helpers used by the section renderers -------------------

    private LinearLayout card() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setPadding(dp(16), dp(14), dp(16), dp(14));
        view.setBackground(cardBackground(20));
        return view;
    }

    private void addCard(View view) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.setMargins(0, 0, 0, dp(10));
        content.addView(view, params);
    }

    private void addSectionLabel(String label) {
        TextView view = eyebrow(label);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.setMargins(dp(2), dp(8), 0, dp(8));
        content.addView(view, params);
    }

    private void addEmptyState(String glyph, String title, String detail) {
        LinearLayout card = card();
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(26), dp(22), dp(24));
        TextView icon = tile(glyph, withAlpha(accentSoft(), lightTheme ? 22 : 30), accentSoft());
        card.addView(icon, new LinearLayout.LayoutParams(dp(46), dp(46)));
        TextView heading = heading(title, 16f);
        heading.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        headingParams.setMargins(0, dp(12), 0, dp(6));
        card.addView(heading, headingParams);
        TextView detailView = body(detail);
        detailView.setGravity(Gravity.CENTER);
        card.addView(detailView, new LinearLayout.LayoutParams(MATCH, WRAP));
        addCard(card);
    }

    private TextView chip(String label, boolean active) {
        TextView view = text(label, 12.5f, active ? Color.WHITE : ink());
        view.setTypeface(bold());
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        if (active) view.setBackground(rounded(accent(), 20));
        else view.setBackground(ripple(rounded(lightTheme ? Color.argb(12, 18, 18, 22) : Color.argb(16, 255, 255, 255), 20, cardBorder()), withAlpha(ink(), 20)));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    private void addDeviceRow(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(2), 0, dp(2));
        TextView dot = text("●", 10f, success());
        row.addView(dot);
        TextView name = text("This device · " + deviceName(), 11.5f, secondary());
        name.setPadding(dp(6), 0, 0, 0);
        row.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));
        TextView edit = link("Edit");
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        edit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { showRenameDialog(); }
        });
        row.addView(edit);
        parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    // ------------------------------------------------------------------ banner

    private int dialogSurface() {
        return lightTheme ? Color.WHITE : Color.rgb(24, 26, 32);
    }

    /**
     * Android's stock dialog theme follows the system, not the Store's appearance
     * toggle. Re-style the window and text so transfer dialogs never flash a
     * bright white panel over the dark AEM screen (or the reverse).
     */
    private void styleDialog(AlertDialog dialog) {
        if (dialog == null) return;
        try {
            android.view.Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(rounded(dialogSurface(), 20, cardBorder()));
                window.setDimAmount(0.5f);
            }
        } catch (Exception ignored) { }
        try {
            int titleId = getResources().getIdentifier("alertTitle", "id", "android");
            TextView title = titleId == 0 ? null : dialog.findViewById(titleId);
            if (title != null) title.setTextColor(ink());
            TextView message = dialog.findViewById(android.R.id.message);
            if (message != null) {
                message.setTextColor(secondary());
                message.setLineSpacing(dp(3), 1f);
            }
            TextView positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (positive != null) positive.setTextColor(accentSoft());
            TextView negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (negative != null) negative.setTextColor(muted());
            TextView neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            if (neutral != null) neutral.setTextColor(muted());
        } catch (Exception ignored) { }
    }

    private AlertDialog showDialog(AlertDialog dialog) {
        dialog.show();
        styleDialog(dialog);
        return dialog;
    }

    private void showBanner(String title, String detail, int tone, int autoHideMs) {
        showBanner(title, detail, tone, autoHideMs, null, null);
    }

    private void showBanner(String title, String detail, int tone, int autoHideMs, String actionLabel, final Runnable action) {
        if (banner == null) return;
        final int localToken = ++bannerToken;
        int color = toneColor(tone);
        banner.setVisibility(View.VISIBLE);
        banner.setBackground(rounded(withAlpha(color, lightTheme ? 20 : 26), 16, withAlpha(color, 90)));
        bannerDot.setBackground(rounded(color, 4));
        bannerTitle.setText(title);
        bannerDetail.setText(detail == null ? "" : detail);
        bannerDetail.setVisibility(detail == null || detail.isEmpty() ? View.GONE : View.VISIBLE);
        bannerProgress.setVisibility(View.GONE);
        if (actionLabel != null && action != null) {
            bannerAction.setVisibility(View.VISIBLE);
            bannerAction.setText(actionLabel);
            bannerAction.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { action.run(); }
            });
        } else {
            bannerAction.setVisibility(View.GONE);
            bannerAction.setOnClickListener(null);
        }
        if (autoHideMs > 0) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    if (bannerToken == localToken) hideBanner();
                }
            }, autoHideMs);
        }
    }

    private void postTransferStage(final String title, final String detail, final int percent, final boolean determinate) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (sendingNow.get() && !isFinishing() && !isDestroyed()) {
                    showTransferBanner(title, detail, percent, determinate);
                }
            }
        });
    }

    private void showTransferBanner(String title, String detail, int percent, boolean determinate) {
        if (banner == null) return;
        bannerToken++;
        banner.setVisibility(View.VISIBLE);
        banner.setBackground(rounded(withAlpha(accent(), lightTheme ? 20 : 24), 16, withAlpha(accent(), 90)));
        bannerDot.setBackground(rounded(accent(), 4));
        bannerTitle.setText(title);
        bannerDetail.setText(detail == null ? "" : detail);
        bannerDetail.setVisibility(View.VISIBLE);
        bannerProgress.setVisibility(View.VISIBLE);
        bannerProgress.setIndeterminate(!determinate);
        bannerProgress.setProgress(Math.max(0, Math.min(100, percent)));
        if (activeTransferCancel != null) {
            bannerAction.setVisibility(View.VISIBLE);
            bannerAction.setText("Cancel");
            bannerAction.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    Runnable cancel = activeTransferCancel;
                    if (cancel != null) cancel.run();
                }
            });
        } else {
            bannerAction.setVisibility(View.GONE);
            bannerAction.setOnClickListener(null);
        }
    }

    private void hideBanner() {
        if (banner == null) return;
        bannerToken++;
        banner.setVisibility(View.GONE);
        bannerProgress.setVisibility(View.GONE);
    }

    // ------------------------------------------------------------------ backdrop

    private final class Backdrop extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Backdrop(Context context) { super(context); }

        @Override protected void onDraw(Canvas canvas) {
            int width = getWidth();
            int height = getHeight();
            canvas.drawColor(pageColor());
            if (lightTheme || width <= 0 || height <= 0) return;
            RadialGradient glow = new RadialGradient(
                    width * 0.78f, 0f,
                    Math.max(width, height) * 0.44f,
                    new int[]{Color.rgb(41, 27, 36), Color.rgb(9, 9, 12)},
                    new float[]{0f, 1f},
                    Shader.TileMode.CLAMP);
            paint.setShader(glow);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRect(0, 0, width, height, paint);
        }
    }

    // ------------------------------------------------------------------ picker

    private void renderPicker() {
        if (connected) addConnectedCard();

        addModeCards();

        LinearLayout deviceCard = card();
        deviceCard.setPadding(dp(14), dp(8), dp(10), dp(8));
        addDeviceRow(deviceCard);
        addCard(deviceCard);

        addSectionLabel("What to send");
        addCategoryChips();

        if ("Apps".equals(category)) renderAppsSection();
        else if ("Files".equals(category)) renderFilesSection();
        else renderMediaSection();

        if (selected.isEmpty()) {
            LinearLayout hint = card();
            hint.setPadding(dp(14), dp(11), dp(14), dp(11));
            hint.setBackground(rounded(sunken(), 16, sunkenBorder()));
            TextView line = text("Pick files or apps above, then tap Send. Nothing leaves this phone unless you choose it.", 11.5f, secondary());
            line.setLineSpacing(dp(2), 1f);
            hint.addView(line);
            addCard(hint);
        }
    }

    private void addConnectedCard() {
        LinearLayout card = card();
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(this);
        dot.setBackground(rounded(success(), 4));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotParams.setMargins(0, 0, dp(9), 0);
        head.addView(dot, dotParams);
        TextView state = text("Connected", 11f, success());
        state.setTypeface(bold());
        state.setLetterSpacing(0.1f);
        head.addView(state);
        card.addView(head);

        TextView name = heading(remoteName == null ? "Nearby phone" : remoteName, 17f);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        nameParams.setMargins(0, dp(6), 0, dp(4));
        card.addView(name, nameParams);
        card.addView(body("The link stays open. Add more items and send again without reconnecting."));

        LinearLayout rowActions = new LinearLayout(this);
        rowActions.setOrientation(LinearLayout.HORIZONTAL);
        rowActions.setPadding(0, dp(10), 0, 0);
        TextView disconnect = pill("Disconnect", false, 38);
        disconnect.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { disconnectLink(); }
        });
        rowActions.addView(disconnect, new LinearLayout.LayoutParams(WRAP, dp(38)));
        TextView swap = pill("Swap & Receive", false, 38);
        swap.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { swapLinkDirection(); }
        });
        LinearLayout.LayoutParams swapParams = new LinearLayout.LayoutParams(WRAP, dp(38));
        swapParams.setMargins(dp(8), 0, 0, 0);
        rowActions.addView(swap, swapParams);
        card.addView(rowActions, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView hint = text("Stay connected to send more, or Swap so they can send to you without repairing.", 10.5f, muted());
        hint.setPadding(0, dp(6), 0, 0);
        card.addView(hint);
        addCard(card);
    }

    private void addModeCards() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout send = modeCard("↑", "Send", "Pick what to share", !receiveMode, new Runnable() {
            @Override public void run() {
                if (receiveMode && (receiving || receivePreparing)) stopReceivingFlow(false);
                receiveMode = false;
                render();
            }
        });
        LinearLayout receive = modeCard("↓", "Receive", "Be visible nearby", receiveMode, new Runnable() {
            @Override public void run() {
                if (!receiveMode) {
                    if (scanning || nearby) { stopDiscovery(); nearby = false; scanning = false; }
                    receiveMode = true;
                    render();
                }
            }
        });

        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, WRAP, 1f);
        left.setMargins(0, 0, dp(5), 0);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, WRAP, 1f);
        right.setMargins(dp(5), 0, 0, 0);
        row.addView(send, left);
        row.addView(receive, right);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.setMargins(0, 0, 0, dp(10));
        content.addView(row, params);
    }

    private LinearLayout modeCard(String glyph, String title, String detail, boolean active, final Runnable onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(13), dp(14), dp(13));
        card.setMinimumHeight(dp(108));
        if (active) card.setBackground(rounded(withAlpha(accent(), lightTheme ? 16 : 22), 20, withAlpha(accent(), 130)));
        else card.setBackground(cardBackground(20));
        card.setClickable(true);
        card.setFocusable(true);

        TextView icon = tile(glyph, active ? accent() : sunken(), active ? Color.WHITE : ink());
        card.addView(icon, new LinearLayout.LayoutParams(dp(34), dp(34)));

        TextView titleView = heading(title, 16f);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        titleParams.setMargins(0, dp(9), 0, dp(2));
        card.addView(titleView, titleParams);

        TextView detailView = text(detail, 11.5f, active ? ink() : secondary());
        card.addView(detailView, new LinearLayout.LayoutParams(WRAP, WRAP));

        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { onClick.run(); }
        });
        return card;
    }

    private void addCategoryChips() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(1), 0, dp(1), 0);
        String[] categories = {"Apps", "Photos", "Videos", "Music", "Files"};
        for (int index = 0; index < categories.length; index++) {
            final String value = categories[index];
            TextView view = chip(value, value.equals(category));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, WRAP);
            params.setMargins(0, 0, dp(7), 0);
            row.addView(view, params);
            view.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View target) {
                    if (value.equals(category)) return;
                    category = value;
                    appQuery = "";
                    render();
                }
            });
        }
        scroll.addView(row, new HorizontalScrollView.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, WRAP);
        params.setMargins(0, 0, 0, dp(10));
        content.addView(scroll, params);
    }

    // ---- installed apps ----------------------------------------------------

    private void renderAppsSection() {
        LinearLayout holder = card();
        holder.setPadding(dp(14), dp(13), dp(14), dp(10));

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(eyebrow("Installed apps"), new LinearLayout.LayoutParams(0, WRAP, 1f));
        appCount = text(installedAppsAt == 0L ? "Loading…" : installedApps.size() + " apps", 10.5f, muted());
        head.addView(appCount);
        holder.addView(head);

        appSearch = new EditText(this);
        appSearch.setSingleLine(true);
        appSearch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        appSearch.setTextColor(ink());
        appSearch.setHintTextColor(muted());
        appSearch.setHint("Search this phone");
        appSearch.setText(appQuery);
        if (appQuery.length() > 0) appSearch.setSelection(appQuery.length());
        appSearch.setPadding(dp(12), 0, dp(12), 0);
        appSearch.setBackground(rounded(sunken(), 12, sunkenBorder()));
        appSearch.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(MATCH, dp(42));
        searchParams.setMargins(0, dp(10), 0, dp(6));
        holder.addView(appSearch, searchParams);

        appRows = new LinearLayout(this);
        appRows.setOrientation(LinearLayout.VERTICAL);
        appRows.addView(body("Reading installed apps…"));
        holder.addView(appRows, new LinearLayout.LayoutParams(MATCH, WRAP));

        appSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                appQuery = text == null ? "" : text.toString();
                appDisplayLimit = INITIAL_APP_ROWS;
                if (appFilterRunnable != null) ui.removeCallbacks(appFilterRunnable);
                appFilterRunnable = new Runnable() {
                    @Override public void run() { renderAppRows(); }
                };
                ui.postDelayed(appFilterRunnable, 150L);
            }
            @Override public void afterTextChanged(Editable editable) { }
        });

        addCard(holder);

        boolean stale = System.currentTimeMillis() - installedAppsAt > 60_000L;
        if (stale) loadInstalledApps();
        else {
            appCount.setText(installedApps.size() + " apps");
            renderAppRows();
        }
    }

    private void loadInstalledApps() {
        if (installedAppsLoading) return;
        installedAppsLoading = true;
        final long loadingStartedAt = SystemClock.elapsedRealtime();
        io.execute(new Runnable() {
            @Override public void run() {
                final ArrayList<AppEntry> found = new ArrayList<>();
                try {
                    PackageManager pm = getPackageManager();
                    // Transfer only user-installed apps. Asking for metadata and decoding every
                    // system icon up front is needlessly expensive on low-memory Android phones.
                    List<ApplicationInfo> infos = pm.getInstalledApplications(0);
                    for (int index = 0; index < infos.size(); index++) {
                        ApplicationInfo info = infos.get(index);
                        if (info == null || info.packageName == null || getPackageName().equals(info.packageName)) continue;
                        boolean system = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                                && (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
                        if (system) continue;
                        String label;
                        try {
                            CharSequence appLabel = pm.getApplicationLabel(info);
                            label = appLabel == null ? info.packageName : appLabel.toString().trim();
                            if (label.isEmpty()) label = info.packageName;
                        } catch (Exception error) {
                            label = info.packageName;
                        }
                        // Icons are decoded one-at-a-time only for rows currently shown.
                        found.add(new AppEntry(info.packageName, label, false));
                    }
                    Collections.sort(found, new Comparator<AppEntry>() {
                        @Override public int compare(AppEntry left, AppEntry right) {
                            return left.label.compareToIgnoreCase(right.label);
                        }
                    });
                } catch (Exception error) {
                    android.util.Log.e("AEM_TRANSFER", "Unable to enumerate installed apps", error);
                }
                logTiming("installed_apps_ready", "shareable_app_count=" + found.size()
                        + " elapsed_ms=" + elapsedMillisSince(loadingStartedAt));
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        installedAppsLoading = false;
                        installedApps.clear();
                        installedApps.addAll(found);
                        installedAppsAt = System.currentTimeMillis();
                        if (appCount != null) appCount.setText(installedApps.size() + " apps");
                        if (appRows != null && "Apps".equals(category) && "Transfer".equals(section) && !nearby && !receiveMode) {
                            renderAppRows();
                        }
                    }
                });
            }
        });
    }

    private void renderAppRows() {
        if (appRows == null || !"Apps".equals(category) || !"Transfer".equals(section) || nearby || receiveMode) return;
        appRows.removeAllViews();
        if (installedAppsLoading && installedAppsAt == 0L) {
            appRows.addView(body("Reading installed apps…"));
            return;
        }

        String query = appQuery == null ? "" : appQuery.trim().toLowerCase(Locale.US);
        ArrayList<AppEntry> matches = new ArrayList<>();
        for (int index = 0; index < installedApps.size(); index++) {
            AppEntry entry = installedApps.get(index);
            if (query.isEmpty()
                    || entry.label.toLowerCase(Locale.US).contains(query)
                    || entry.packageName.toLowerCase(Locale.US).contains(query)) {
                matches.add(entry);
            }
        }
        if (appCount != null) {
            appCount.setText(query.isEmpty() ? installedApps.size() + " apps" : matches.size() + " matches");
        }

        int shown = Math.min(matches.size(), appDisplayLimit);
        for (int index = 0; index < shown; index++) {
            appRows.addView(appRow(matches.get(index)), new LinearLayout.LayoutParams(MATCH, WRAP));
        }
        if (shown == 0) {
            TextView empty = body(installedApps.isEmpty() ? "No shareable apps were found." : "No apps match “" + appQuery + "”.");
            empty.setPadding(dp(2), dp(12), 0, dp(12));
            appRows.addView(empty);
        } else if (shown < matches.size()) {
            final int remaining = matches.size() - shown;
            TextView more = pill("Show next " + Math.min(APP_ROW_PAGE_SIZE, remaining) + " · " + remaining + " remaining", false, 38);
            LinearLayout.LayoutParams moreParams = new LinearLayout.LayoutParams(MATCH, dp(38));
            moreParams.setMargins(0, dp(8), 0, dp(2));
            appRows.addView(more, moreParams);
            more.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    appDisplayLimit += APP_ROW_PAGE_SIZE;
                    renderAppRows();
                }
            });
        }
    }

    private View appRow(final AppEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        row.setBackground(ripple(rounded(sunken(), 14, sunkenBorder()), withAlpha(ink(), 18)));
        row.setClickable(true);
        row.setFocusable(true);

        FrameLayout iconBox = new FrameLayout(this);
        iconBox.setBackground(rounded(withAlpha(accentSoft(), lightTheme ? 18 : 26), 11));
        TextView initial = text(entry.label.isEmpty() ? "A" : entry.label.substring(0, 1).toUpperCase(Locale.US), 14f, accentSoft());
        initial.setTypeface(bold());
        initial.setGravity(Gravity.CENTER);
        iconBox.addView(initial, new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER));
        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setVisibility(View.GONE);
        iconBox.addView(icon, new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER));
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(38), dp(38));
        iconParams.setMargins(0, 0, dp(10), 0);
        row.addView(iconBox, iconParams);
        loadAppIcon(entry, icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView label = text(entry.label, 13.5f, ink());
        label.setTypeface(bold());
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        TextView meta = text(entry.packageName + (entry.system ? " · system" : ""), 10f, muted());
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(label);
        texts.addView(meta);
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        final TextView check = selectionIndicator("pkg:" + entry.packageName, exporting.contains(entry.packageName));
        row.addView(check, new LinearLayout.LayoutParams(dp(30), dp(30)));

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { toggleApp(entry, check); }
        });
        return row;
    }

    private void loadAppIcon(final AppEntry entry, final ImageView target) {
        target.setTag(entry.packageName);
        Drawable cached = appIcons.get(entry.packageName);
        if (cached != null) {
            target.setImageDrawable(cached);
            target.setVisibility(View.VISIBLE);
            return;
        }
        target.setImageDrawable(null);
        target.setVisibility(View.GONE);
        entry.iconTargets.add(target);
        if (entry.iconLoading) return;
        entry.iconLoading = true;
        appIconIo.execute(new Runnable() {
            @Override public void run() {
                Drawable loaded = null;
                try { loaded = getPackageManager().getApplicationIcon(entry.packageName); }
                catch (Exception ignored) { }
                final Drawable result = loaded;
                ui.post(new Runnable() {
                    @Override public void run() {
                        entry.iconLoading = false;
                        if (result != null) appIcons.put(entry.packageName, result);
                        for (ImageView iconTarget : entry.iconTargets) {
                            if (result != null && entry.packageName.equals(iconTarget.getTag())) {
                                iconTarget.setImageDrawable(result);
                                iconTarget.setVisibility(View.VISIBLE);
                            }
                        }
                        entry.iconTargets.clear();
                    }
                });
            }
        });
    }

    private TextView selectionIndicator(String key, boolean busy) {
        TextView view = text("", 13f, Color.WHITE);
        view.setTypeface(bold());
        view.setGravity(Gravity.CENTER);
        boolean checked = isSelected(key);
        if (checked) {
            view.setText("✓");
            view.setBackground(rounded(accent(), 15));
        } else {
            view.setText(busy ? "…" : "");
            view.setBackground(rounded(Color.TRANSPARENT, 15, busy ? withAlpha(accent(), 90) : cardBorder()));
        }
        return view;
    }

    private void toggleApp(final AppEntry entry, final TextView indicator) {
        String key = "pkg:" + entry.packageName;
        if (isSelected(key)) {
            removeItemByKey(key);
            indicator.setText("");
            indicator.setBackground(rounded(Color.TRANSPARENT, 15, cardBorder()));
            updateBottomBar();
            return;
        }
        if (exporting.contains(entry.packageName)) {
            toast("Still preparing " + entry.label);
            return;
        }
        exporting.add(entry.packageName);
        final long selectionStartedAt = SystemClock.elapsedRealtime();
        indicator.setText("…");
        showBanner("Preparing " + entry.label, "Checking the installed APKs", TONE_ACCENT, 0);
        // Keep only one package copy active. This avoids competing large reads/archive writes
        // when a user taps several apps on a low-memory phone.
        appExportIo.execute(new Runnable() {
            @Override public void run() {
                final long workerStartedAt = SystemClock.elapsedRealtime();
                logTiming("app_prepare_worker_start", "queue_wait_ms=" + (workerStartedAt - selectionStartedAt));
                final Item item = exportApp(entry);
                final long workerFinishedAt = SystemClock.elapsedRealtime();
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        logTiming("app_prepare_ready", "result=" + (item == null ? "failed" : "ready")
                                + " mode=" + (item == null ? "none" : item.extension())
                                + " bytes=" + (item == null ? 0L : item.size)
                                + " queue_wait_ms=" + (workerStartedAt - selectionStartedAt)
                                + " worker_ms=" + (workerFinishedAt - workerStartedAt)
                                + " selection_to_ready_ms=" + elapsedMillisSince(selectionStartedAt));
                        exporting.remove(entry.packageName);
                        if (item != null) {
                            addItem(item);
                            hideBanner();
                            toast(entry.label + " ready to send");
                        } else {
                            showBanner("Could not prepare " + entry.label,
                                    "This app may not allow its package to be read on this phone.",
                                    TONE_DANGER, 6000);
                        }
                        if (appRows != null) renderAppRows();
                        updateBottomBar();
                    }
                });
            }
        });
    }

    private Item exportApp(AppEntry entry) {
        File temp = null;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(entry.packageName, 0);
            ArrayList<String> paths = new ArrayList<>();
            if (info.sourceDir != null) paths.add(info.sourceDir);
            if (info.splitSourceDirs != null) Collections.addAll(paths, info.splitSourceDirs);
            if (paths.isEmpty()) throw new IOException("No APK files were found for this app");

            ArrayList<File> sources = new ArrayList<>();
            for (int index = 0; index < paths.size(); index++) {
                File source = new File(paths.get(index));
                if (!source.isFile() || !source.canRead() || source.length() <= 0L) {
                    throw new IOException("An installed APK component is missing or unreadable");
                }
                sources.add(source);
            }

            String safeLabel = entry.label.replace('/', '_').replace('\\', '_').trim();
            if (safeLabel.isEmpty()) safeLabel = entry.packageName;
            String wireName = safeLabel + (sources.size() == 1 ? ".apk" : ".apks");

            // Most apps on older phones are a single APK. Stream that installed file directly;
            // copying it into a temporary archive made the selection feel like a long load.
            if (sources.size() == 1) {
                Item item = Item.fromFile(sources.get(0), wireName);
                logTiming("app_prepare_source", "mode=single_apk components=1 source_bytes=" + item.size);
                return item;
            }

            long sourceBytes = 0L;
            for (int index = 0; index < sources.size(); index++) sourceBytes += sources.get(index).length();
            File dir = new File(getCacheDir(), "aem-apps");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create app export cache");
            File output = new File(dir, entry.packageName + ".apks");
            File meta = new File(dir, entry.packageName + ".meta");

            // Bump this marker when bundle encoding changes so old DEFLATE caches are rebuilt once.
            StringBuilder fingerprint = new StringBuilder("AEM_APKS_NO_COMPRESSION_V2\n");
            for (int index = 0; index < sources.size(); index++) {
                File source = sources.get(index);
                fingerprint.append(source.getAbsolutePath()).append('|')
                        .append(source.length()).append('|')
                        .append(source.lastModified()).append('\n');
            }
            String signature = fingerprint.toString();
            if (output.isFile() && output.length() > 0 && meta.isFile() && signature.equals(readText(meta))) {
                logTiming("app_prepare_source", "mode=split_bundle cache_hit=true components=" + sources.size()
                        + " source_bytes=" + sourceBytes + " bundle_bytes=" + output.length());
                return Item.fromFile(output, wireName);
            }

            temp = new File(dir, entry.packageName + ".apks.tmp");
            final long bundleStartedAt = SystemClock.elapsedRealtime();
            final long[] lastUiUpdate = {0L};
            AemPackageArchive.writeApkBundle(sources, temp, new AemPackageArchive.ProgressListener() {
                @Override public void onProgress(final long copied, final long total) {
                    long now = System.currentTimeMillis();
                    if (now - lastUiUpdate[0] < 300L && copied < total) return;
                    lastUiUpdate[0] = now;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (!isFinishing() && !isDestroyed()) {
                                showBanner("Preparing " + entry.label,
                                        "Packaging split APKs · " + percent(copied, total) + "% · "
                                                + format(copied) + " / " + format(total),
                                        TONE_ACCENT, 0);
                            }
                        }
                    });
                }
            });
            if (output.exists() && !output.delete()) throw new IOException("Could not replace cached package");
            if (!temp.renameTo(output)) throw new IOException("Could not finish the cached package");
            temp = null;
            writeText(meta, signature);
            logTiming("app_prepare_source", "mode=split_bundle cache_hit=false components=" + sources.size()
                    + " source_bytes=" + sourceBytes + " bundle_bytes=" + output.length()
                    + " bundle_ms=" + elapsedMillisSince(bundleStartedAt));
            return Item.fromFile(output, wireName);
        } catch (Exception error) {
            android.util.Log.w("AEM_TRANSFER", "Could not prepare installed app " + entry.packageName, error);
            return null;
        } finally {
            if (temp != null && temp.exists()) temp.delete();
        }
    }

    // ---- media -------------------------------------------------------------

    private void renderMediaSection() {
        final int generation = ++mediaGeneration;
        final String mediaCategory = category;

        LinearLayout holder = card();
        holder.setPadding(dp(14), dp(13), dp(14), dp(12));
        holder.addView(eyebrow("On this phone"));

        final LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        TextView loading = body("Reading " + mediaCategory.toLowerCase(Locale.US) + "…");
        loading.setPadding(0, dp(10), 0, dp(8));
        rows.addView(loading);
        holder.addView(rows, new LinearLayout.LayoutParams(MATCH, WRAP));
        addCard(holder);

        if (!hasMediaPermission(mediaCategory)) {
            rows.removeAllViews();
            TextView explain = body("AEM needs permission to list " + mediaCategory.toLowerCase(Locale.US)
                    + " here. You can still use Files to pick individual items.");
            explain.setPadding(0, dp(8), 0, dp(6));
            rows.addView(explain);
            TextView allow = pill("Allow access", true, 40);
            allow.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    pendingMediaCategory = mediaCategory;
                    requestPermissions(new String[]{permissionToRequest(mediaCategory)}, PERM_MEDIA);
                }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, dp(40));
            params.setMargins(0, dp(4), 0, 0);
            rows.addView(allow, params);
            return;
        }

        io.execute(new Runnable() {
            @Override public void run() {
                final ArrayList<Item> found = queryMedia(mediaCategory);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (generation != mediaGeneration || !"Transfer".equals(section) || !mediaCategory.equals(category)) return;
                        rows.removeAllViews();
                        if (found.isEmpty()) {
                            TextView empty = body("No " + mediaCategory.toLowerCase(Locale.US) + " found on this phone.");
                            empty.setPadding(0, dp(10), 0, dp(8));
                            rows.addView(empty);
                            return;
                        }
                        for (int index = 0; index < found.size(); index++) {
                            rows.addView(mediaRow(found.get(index), mediaCategory), new LinearLayout.LayoutParams(MATCH, WRAP));
                        }
                    }
                });
            }
        });
    }

    private View mediaRow(final Item item, final String mediaCategory) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(6), dp(8), dp(6));
        row.setBackground(ripple(rounded(sunken(), 14, sunkenBorder()), withAlpha(ink(), 18)));
        row.setClickable(true);
        row.setFocusable(true);

        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackground(rounded(withAlpha(accentSoft(), lightTheme ? 24 : 34), 11));
        LinearLayout.LayoutParams thumbParams = new LinearLayout.LayoutParams(dp(52), dp(52));
        thumbParams.setMargins(0, 0, dp(10), 0);
        row.addView(thumb, thumbParams);
        loadThumbnail(thumb, item);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(item.label(), 13.5f, ink());
        name.setTypeface(bold());
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        texts.addView(text(format(item.size) + " · " + mediaCategory, 10.5f, muted()));
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        final TextView check = selectionIndicator(item.key, false);
        row.addView(check, new LinearLayout.LayoutParams(dp(30), dp(30)));

        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (isSelected(item.key)) {
                    removeItem(item);
                    check.setText("");
                    check.setBackground(rounded(Color.TRANSPARENT, 15, cardBorder()));
                } else {
                    addItem(item);
                    check.setText("✓");
                    check.setBackground(rounded(accent(), 15));
                }
                updateBottomBar();
            }
        });
        return row;
    }

    private ArrayList<Item> queryMedia(String mediaCategory) {
        ArrayList<Item> items = new ArrayList<>();
        Uri base;
        if ("Photos".equals(mediaCategory)) base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        else if ("Videos".equals(mediaCategory)) base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        else base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;

        String[] projection = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE
        };
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(base, projection, null, null, MediaStore.MediaColumns.DATE_ADDED + " DESC");
            if (cursor == null) return items;
            int idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID);
            int nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME);
            int sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE);
            while (cursor.moveToNext() && items.size() < 200) {
                long id = cursor.getLong(idColumn);
                String name = cursor.getString(nameColumn);
                long size = cursor.isNull(sizeColumn) ? 0L : cursor.getLong(sizeColumn);
                if (name == null || name.trim().isEmpty()) name = mediaCategory + " " + (items.size() + 1);
                items.add(Item.fromUri(ContentUris.withAppendedId(base, id), name, size));
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return items;
    }

    private void loadThumbnail(final ImageView view, final Item item) {
        Bitmap cached = thumbnails.get(item.key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        if (Build.VERSION.SDK_INT < 29) return;
        thumbnailIo.execute(new Runnable() {
            @Override public void run() {
                try {
                    final Bitmap bitmap = getContentResolver().loadThumbnail(item.uri, new Size(160, 160), null);
                    if (bitmap == null) return;
                    thumbnails.put(item.key, bitmap);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (view.getParent() != null) view.setImageBitmap(bitmap);
                        }
                    });
                } catch (Exception ignored) { }
            }
        });
    }

    // ---- files -------------------------------------------------------------

    private void renderFilesSection() {
        LinearLayout holder = card();
        holder.addView(eyebrow("Files & folders"));
        TextView explain = body("Documents, photos, archives, APKs and whole folders. Folder structure is kept on the other phone.");
        explain.setPadding(0, dp(8), 0, dp(12));
        holder.addView(explain);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        TextView files = pill("Choose files", true, 42);
        files.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { pickFiles(); }
        });
        TextView folder = pill("Choose folder", false, 42);
        folder.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { pickFolder(); }
        });
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, dp(42), 1f);
        left.setMargins(0, 0, dp(5), 0);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, dp(42), 1f);
        right.setMargins(dp(5), 0, 0, 0);
        actions.addView(files, left);
        actions.addView(folder, right);
        holder.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));
        addCard(holder);

        if (selected.isEmpty()) {
            LinearLayout note = card();
            note.setBackground(rounded(sunken(), 16, sunkenBorder()));
            note.setPadding(dp(14), dp(11), dp(14), dp(11));
            note.addView(text("Selected files appear in Review at the bottom. Nothing is uploaded to a server.", 11.5f, secondary()));
            addCard(note);
        }
    }

    // ---- receive -----------------------------------------------------------

    private void renderReceive() {
        if (!wifiReady()) {
            addRequirementCard(false);
            addReceiveSteps();
            addModeSwitch("Switch to Send", new Runnable() {
                @Override public void run() {
                    receiveMode = false;
                    render();
                }
            });
            return;
        }

        // The simple path first: when both phones are on one Wi-Fi network there is no
        // group to form and no owner to negotiate, which is the whole reason the Wi-Fi
        // Direct path was unreliable.
        addLanCard(content);

        LinearLayout card = card();
        card.addView(eyebrow("Wi-Fi Direct (no network needed)"));
        TextView title = heading(receiving ? "Visible to nearby phones" : "Be ready to receive", 20f);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        titleParams.setMargins(0, dp(7), 0, dp(6));
        card.addView(title, titleParams);
        card.addView(body(receiving
                ? "Keep AEM open or leave it running in the background. A sender can now find this phone over Wi-Fi Direct."
                : "This phone becomes discoverable on Wi-Fi Direct, with no network needed. Files land in " + SAVED_WHERE + "."));

        TextView stateRow = text("", 12f, secondary());
        stateRow.setPadding(0, dp(12), 0, dp(4));
        if (receiving) {
            // "Listening" alone was a lie when the socket was bound but no network
            // existed between the phones: the other side could not reach this port.
            boolean inGroup = lastGroupInfo != null && lastGroupInfo.groupFormed;
            String reachableAt = handoffAddress();
            if (!inGroup) stateRow.setText("●  Waiting for the Wi-Fi Direct group" + bandSuffix());
            else if (reachableAt.isEmpty()) stateRow.setText("●  No address yet" + bandSuffix());
            else stateRow.setText("●  Reachable at " + reachableAt + bandSuffix());
            stateRow.setTextColor(success());
            card.addView(stateRow);
            if (connected) {
                TextView peer = text("Connected to " + (remoteName == null ? "a nearby phone" : remoteName), 12f, accentSoft());
                peer.setPadding(0, dp(4), 0, 0);
                card.addView(peer);
            }
        } else if (receivePreparing) {
            stateRow.setText("Preparing the local link…");
            card.addView(stateRow);
            ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setIndeterminate(true);
            progress.setProgressTintList(ColorStateList.valueOf(accent()));
            LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(MATCH, dp(4));
            progressParams.setMargins(0, dp(10), 0, 0);
            card.addView(progress, progressParams);
        } else {
            stateRow.setText("Not visible right now");
            card.addView(stateRow);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(12), 0, 0);

        TextView primary = pill(receiving || receivePreparing ? "Stop receiving" : "Start receiving",
                !(receiving || receivePreparing), 42);
        primary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (receiving || receivePreparing) stopReceivingFlow(true);
                else startReceivingFlow();
            }
        });
        actions.addView(primary, new LinearLayout.LayoutParams(0, dp(42), 1f));
        if (receiving && connected) {
            TextView swap = pill("Swap → Send", false, 42);
            swap.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { swapLinkDirection(); }
            });
            LinearLayout.LayoutParams swapParams = new LinearLayout.LayoutParams(WRAP, dp(42));
            swapParams.setMargins(dp(8), 0, 0, 0);
            actions.addView(swap, swapParams);
        }
        card.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));
        if (receiving) {
            TextView tip = text("Connected phone can now send to you. Use Swap so you can send back without repairing.", 10.5f, muted());
            tip.setPadding(0, dp(6), 0, 0);
            card.addView(tip);
            addConnectCode(card);
            addReceiverRecovery(card);
        }
        addCard(card);

        addDeviceCard();
        addReceiveSteps();
        addModeSwitch("Switch to Send", new Runnable() {
            @Override public void run() {
                if (receiving || receivePreparing) stopReceivingFlow(false);
                receiveMode = false;
                render();
            }
        });
    }

    /**
     * The code that closes the discovery gap. Shown only while listening, because it
     * carries the session token that Receive accepts; stopping receive invalidates it.
     */
    private void addConnectCode(LinearLayout parent) {
        final String code = receiverCode();
        if (code.isEmpty()) {
            TextView pending = text("Connect code appears once the local link has an address…", 10.5f, muted());
            pending.setPadding(0, dp(8), 0, 0);
            parent.addView(pending);
            return;
        }
        TextView label = text("CONNECT CODE", 9f, muted());
        label.setLetterSpacing(0.12f);
        label.setPadding(0, dp(14), 0, dp(4));
        parent.addView(label);
        TextView value = text(code, 11.5f, accentSoft());
        value.setTypeface(Typeface.MONOSPACE);
        value.setTextIsSelectable(true);
        value.setPadding(dp(10), dp(9), dp(10), dp(9));
        value.setBackground(rounded(withAlpha(accent(), 14), 12, withAlpha(accent(), 70)));
        parent.addView(value, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView hint = text("Five characters. On the other phone: pick this phone in the list, then type this code. It replaces a receiver record that never arrived.", 10.5f, muted());
        hint.setPadding(0, dp(6), 0, 0);
        parent.addView(hint);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(0, dp(8), 0, 0);
        TextView copy = pill("Copy code", false, 36);
        copy.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                try {
                    android.content.ClipboardManager clipboard =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AEM connect code", code));
                    toast("Connect code copied");
                } catch (Exception error) {
                    toast("Select the code and copy it manually");
                }
            }
        });
        actions.addView(copy, new LinearLayout.LayoutParams(WRAP, dp(36)));
        TextView share = pill("Share code", false, 36);
        share.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                try {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, code);
                    startActivity(Intent.createChooser(send, "Share AEM connect code"));
                } catch (Exception error) {
                    toast("No app to share with; copy the code instead");
                }
            }
        });
        LinearLayout.LayoutParams shareParams = new LinearLayout.LayoutParams(WRAP, dp(36));
        shareParams.setMargins(dp(8), 0, 0, 0);
        actions.addView(share, shareParams);
        parent.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    /** The sender's way in when discovery finds nothing, or found a phone it cannot read. */
    private void promptForCode() {
        promptForCode(null);
    }

    /**
     * @param peer the listed phone this code is for, or null when the person is typing
     *             a code before any phone has been found.
     */
    private void promptForCode(final Peer peer) {
        codePeer = peer;
        final EditText input = new EditText(this);
        input.setHint("K7 M2 Q");
        input.setSingleLine(true);
        input.setTextSize(20f);
        input.setGravity(Gravity.CENTER);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextColor(ink());
        input.setHintTextColor(muted());
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        try {
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null && clipboard.hasPrimaryClip() && clipboard.getPrimaryClip() != null
                    && clipboard.getPrimaryClip().getItemCount() > 0) {
                CharSequence pasted = clipboard.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (pasted != null && ShortCode.valid(pasted.toString())) input.setText(ShortCode.format(pasted.toString()));
            }
        } catch (Exception ignored) { }
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(dp(20), dp(6), dp(20), dp(2));
        shell.addView(input, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView note = text(peer == null
                ? "Tap the receiving phone in the list first. The code says which phone; the list says how to reach it."
                : "Type the five-character code shown on " + peer.name + ".", 10.5f, muted());
        note.setPadding(0, dp(8), 0, 0);
        shell.addView(note);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(peer == null ? "Connect with a code" : "Code for " + peer.name)
                .setView(shell)
                .setPositiveButton("Send", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface ignored, int which) {
                        connectWithCode(input.getText() == null ? "" : input.getText().toString());
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        dialog.show();
        styleDialog(dialog);
    }

    /**
     * The receiving side's own retry. A receive only exists while a sender is pushing
     * to it, so if the sender gave up the screen used to sit on "Listening" with no way
     * to help. These two actions re-offer this phone to the link without losing the
     * bytes already written: re-advertising refreshes the record a sender needs, and
     * re-binding recreates the server if the port was lost.
     */
    private void addReceiverRecovery(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(10), 0, 0);
        TextView refresh = pill("Re-offer to phones", false, 36);
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                // A fresh token invalidates the old code, so a phone that kept the old
                // one is told to read the new code instead of dialling a dead token.
                localToken = ShortCode.generate();
                acceptedTransferId = null;
                acceptedHost = null;
                try { if (p2p != null && p2pChannel != null && localService != null) p2p.removeLocalService(p2pChannel, localService, noop()); } catch (Exception ignored) { }
                localService = null;
                advertiseReceiver();
                showBanner("Offering this phone again", "A new code is shown. A sender that already connected should pick this phone again.", TONE_SUCCESS, 6000);
                logTiming("receiver_reoffered", "token_rotated=true");
                render();
            }
        });
        row.addView(refresh, new LinearLayout.LayoutParams(0, dp(36), 1f));
        TextView rebind = pill("Rebind receiver", false, 36);
        rebind.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                closeServer();
                ui.postDelayed(new Runnable() {
                    @Override public void run() {
                        startServer();
                        logTiming("receiver_rebound", "port=" + PORT);
                        showBanner("Receiver re-bound", "Waiting for the other phone. Already received files are kept and not sent again.", TONE_SUCCESS, 6000);
                        render();
                    }
                }, 250L);
            }
        });
        LinearLayout.LayoutParams rebindParams = new LinearLayout.LayoutParams(0, dp(36), 1f);
        rebindParams.setMargins(dp(8), 0, 0, 0);
        row.addView(rebind, rebindParams);
        parent.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView note = text("Use these if the sending phone says it cannot connect. Resuming continues from the bytes already received.", 10.5f, muted());
        note.setPadding(0, dp(6), 0, 0);
        parent.addView(note);
    }

    private void addReceiveSteps() {
        LinearLayout steps = card();
        steps.addView(eyebrow("How it works"));
        String[] lines = {
                "1. Start receiving on this phone.",
                "2. On the other phone, open Transfer → Send.",
                "3. Pick this device from the nearby list.",
                "4. Accept the transfer when AEM asks."
        };
        for (int index = 0; index < lines.length; index++) {
            TextView line = text(lines[index], 12.5f, secondary());
            line.setPadding(0, dp(index == 0 ? 9 : 5), 0, 0);
            steps.addView(line);
        }
        addCard(steps);
    }

    private void addModeSwitch(String label, final Runnable action) {
        TextView back = link(label);
        back.setGravity(Gravity.CENTER);
        back.setPadding(0, dp(12), 0, dp(4));
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { action.run(); }
        });
        content.addView(back, new LinearLayout.LayoutParams(MATCH, WRAP));
    }

    private void addDeviceCard() {
        LinearLayout card = card();
        card.setPadding(dp(14), dp(8), dp(10), dp(8));
        addDeviceRow(card);
        addCard(card);
    }

    private void showDiscoveryHelp() {
        String msg = "Discovery checklist (Tecno Spark 3 ↔ Infinix Smart 8):\n\n"
                + "• Both phones: Wi-Fi ON (no need to be on same Wi-Fi network).\n"
                + "• Infinix Smart 8 (Android 13): grant Nearby devices when asked.\n"
                + "• Tecno Spark 3 (Android 8–12): swipe down → Location ON + grant Location permission.\n"
                + "• One phone: Transfer → Receive → Start receiving (shows Listening).\n"
                + "• Other phone: Transfer → pick at least one file → Send → Nearby phones (wait 5–10s).\n"
                + "• Keep phones <1 m apart, screens ON, battery saver OFF.\n"
                + "• If still not found: turn Wi-Fi OFF→ON on both, retry. XOS/HiOS may delay 5–15s first time.\n"
                + "• A generic Wi-Fi Direct peer is not ready to send until its AEM receiver record appears; wait for AEM Transfer · ready.";
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Discovery help").setMessage(msg)
                .setPositiveButton("OK", null).create();
        showDialog(d);
    }

    private void addRequirementCard(boolean sender) {
        boolean wifi = wifiEnabled();
        boolean location = Build.VERSION.SDK_INT >= 33 || locationEnabled();
        LinearLayout card = card();
        card.addView(eyebrow("Before you continue"));
        TextView title = heading(!wifi ? "Wi-Fi is off" : "Location is off", 17f);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        titleParams.setMargins(0, dp(6), 0, dp(5));
        card.addView(title, titleParams);
        card.addView(body(!wifi
                ? "Wi-Fi Direct uses Wi-Fi to build the direct link. Turn Wi-Fi on, then try again."
                : "Android below 13 requires Location to be ON for Wi-Fi Direct discovery (Tecno/Infinix: swipe down → Location). Turn it on, then try again. On Infinix Smart 8 (Android 13) this is not needed — only Nearby permission."));

        TextView action = pill(!wifi ? "Open Wi-Fi settings" : "Open location settings", true, 42);
        action.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!wifi) {
                    waitingForWifi = true;
                    openWifiSettings();
                } else {
                    waitingForLocation = true;
                    openLocationSettings();
                }
            }
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(42));
        params.setMargins(0, dp(12), 0, 0);
        card.addView(action, params);

        TextView again = link("Check again");
        again.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (wifiReady()) {
                    if (sender) startSendFlow();
                    else startReceivingFlow();
                } else {
                    toast(!wifi ? "Wi-Fi is still off" : "Location is still off");
                    render();
                }
            }
        });
        card.addView(again, new LinearLayout.LayoutParams(WRAP, WRAP));
        addCard(card);
    }

    // ---- nearby ------------------------------------------------------------

    private void renderNearby() {
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = link("‹  Transfer");
        back.setPadding(dp(2), dp(6), dp(8), dp(6));
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                stopDiscovery();
                nearby = false;
                scanning = false;
                render();
            }
        });
        top.addView(back, new LinearLayout.LayoutParams(WRAP, WRAP));
        top.addView(flexibleSpace(), new LinearLayout.LayoutParams(0, 1, 1f));
        TextView byCode = link("Enter code");
        byCode.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { promptForCode(); }
        });
        LinearLayout.LayoutParams byCodeParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        byCodeParams.setMargins(0, 0, dp(12), 0);
        top.addView(byCode, byCodeParams);
        TextView again = link("Scan again");
        again.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { startSendFlow(); }
        });
        top.addView(again, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams topParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        topParams.setMargins(0, 0, 0, dp(4));
        content.addView(top, topParams);

        content.addView(heading("Send to a phone", 23f), new LinearLayout.LayoutParams(MATCH, WRAP));
        TextView sub = body("Simplest: both phones on the same Wi-Fi. Type the five characters the receiving phone shows. Wi-Fi Direct is the fallback and needs no network at all.");
        sub.setPadding(0, dp(5), 0, dp(12));
        content.addView(sub);

        // The simple path goes first, because it is the one that does not depend on
        // Android forming a private group between the two phones.
        addSendOnWifiCard();

        if (!wifiReady()) {
            addRequirementCard(true);
            return;
        }

        LinearLayout radarCard = card();
        radarCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        RadarView radar = new RadarView(this);
        radarCard.addView(radar, new LinearLayout.LayoutParams(MATCH, dp(168)));
        TextView status = text(scanning ? "Looking for nearby phones…" : "Scanning paused", 12f, scanning ? accentSoft() : secondary());
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(6), 0, 0);
        radarCard.addView(status, new LinearLayout.LayoutParams(MATCH, WRAP));
        addCard(radarCard);

        if (selected.isEmpty()) {
            LinearLayout hint = card();
            hint.setBackground(rounded(withAlpha(warning(), 16), 14, withAlpha(warning(), 80)));
            hint.setPadding(dp(14), dp(10), dp(14), dp(10));
            hint.addView(eyebrow("Pick files first"));
            hint.addView(body("You can scan now to test visibility, but pick apps/photos/files on Transfer before tapping Send on a phone."));
            hint.addView(spacer(4));
            TextView go = pill("Go to Transfer", false, 36);
            go.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { nearby = false; scanning = false; stopDiscovery(); render(); }
            });
            LinearLayout.LayoutParams goParams = new LinearLayout.LayoutParams(WRAP, dp(36));
            goParams.setMargins(0, dp(6), 0, 0);
            hint.addView(go, goParams);
            addCard(hint);
        }
        if (peers.isEmpty()) {
            LinearLayout waiting = card();
            waiting.addView(eyebrow("No phones yet"));
            TextView title = heading("Make the other phone visible", 16f);
            LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
            titleParams.setMargins(0, dp(6), 0, dp(6));
            waiting.addView(title, titleParams);
            waiting.addView(body("On the other phone, open AEM → Transfer → Receive → Start receiving. Keep both phones <1 meter apart, screens on, and Wi-Fi ON.\n\nStill nothing? On Tecno Spark 3 (Android 8–12) swipe down → Location ON is mandatory. On Infinix Smart 8 (Android 13) grant Nearby devices when asked. Then tap Scan again here."));
            TextView retry = pill("Scan again", true, 42);
            retry.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { startSendFlow(); }
            });
            LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(MATCH, dp(42));
            retryParams.setMargins(0, dp(12), 0, 0);
            waiting.addView(retry, retryParams);
            TextView useCode = pill("Connect with a code", false, 42);
            useCode.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { promptForCode(); }
            });
            LinearLayout.LayoutParams codeParams = new LinearLayout.LayoutParams(MATCH, dp(42));
            codeParams.setMargins(0, dp(10), 0, 0);
            waiting.addView(useCode, codeParams);
            waiting.addView(body("The receiving phone shows this code under Receive. Use it when scanning finds nothing."), new LinearLayout.LayoutParams(MATCH, WRAP));
            TextView diag = link("Troubleshoot discovery");
            diag.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { showDiscoveryHelp(); }
            });
            waiting.addView(diag, new LinearLayout.LayoutParams(WRAP, WRAP));
            addCard(waiting);
        } else {
            addSectionLabel(peers.size() == 1 ? "1 phone found" : peers.size() + " phones found");
            ArrayList<Peer> list = new ArrayList<>(peers.values());
            for (int index = 0; index < list.size(); index++) {
                final Peer peer = list.get(index);
                addCard(peerCard(peer));
            }
        }

        content.addView(spacer(2));
        TextView stop = pill(scanning ? "Stop scanning" : "Close nearby list", false, 42);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                stopDiscovery();
                nearby = false;
                scanning = false;
                render();
            }
        });
        content.addView(stop, new LinearLayout.LayoutParams(MATCH, dp(42)));
    }

    /**
     * One nearby phone.
     *
     * A phone in this list is never a dead end. Before this, a device whose DNS-SD TXT
     * record had not arrived was listed as "Waiting" with a disabled Send button and
     * nothing the person could do from that card — which is exactly the "I can see it
     * but cannot send" report. If the record is missing, the card offers the receiver's
     * five-character code instead, which is the one thing that turns a listed device
     * into a working send.
     */
    private View peerCard(final Peer peer) {
        LinearLayout card = card();
        card.setPadding(dp(14), dp(12), dp(12), dp(12));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = tile("↑", withAlpha(accent(), lightTheme ? 20 : 26), accentSoft());
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(38), dp(38));
        iconParams.setMargins(0, 0, dp(11), 0);
        row.addView(icon, iconParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(peer.name, 14.5f, ink());
        name.setTypeface(bold());
        texts.addView(name);
        boolean isFallback = peer.token == null || peer.token.trim().isEmpty();
        boolean canSend = peer.compatible && !isFallback;
        String metaText = isFallback
                ? "AEM could not read this phone's record"
                : (peer.compatible ? "AEM Transfer · ready" : "Needs a matching AEM version");
        TextView meta = text(metaText, 10.5f, isFallback ? warning() : (peer.compatible ? success() : warning()));
        texts.addView(meta);
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView send = pill(isFallback ? "Use code" : (peer.compatible ? "Send" : "Unavailable"), canSend || isFallback, 36);
        send.setEnabled(canSend || isFallback);
        if (!canSend) send.setAlpha(isFallback ? 1f : 0.6f);
        final Runnable action = new Runnable() {
            @Override public void run() {
                codePeer = peer;
                if (peer.token == null || peer.token.trim().isEmpty()) promptForCode(peer);
                else connectToPeer(peer);
            }
        };
        send.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { action.run(); }
        });
        row.addView(send, new LinearLayout.LayoutParams(WRAP, dp(36)));
        card.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        // Tapping anywhere on the card does what the button does, so the phone is not
        // unreachable just because the button was hard to hit.
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { action.run(); }
        });

        if (isFallback) {
            TextView hint = text("Android listed this phone but AEM never received its receiver record. On that phone, read the five-character code under Receive and enter it here — that is enough to send.", 10.5f, secondary());
            hint.setPadding(0, dp(8), 0, 0);
            card.addView(hint);
        } else if (!peer.compatible) {
            TextView hint = text("Both phones need the same transfer protocol. Update AEM on the other phone, then scan again.", 10.5f, secondary());
            hint.setPadding(0, dp(8), 0, 0);
            card.addView(hint);
        }
        return card;
    }

    private final class RadarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean attached = false;

        RadarView(Context context) { super(context); }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
        }

        @Override protected void onDetachedFromWindow() {
            attached = false;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float centerX = getWidth() / 2f;
            float centerY = getHeight() / 2f;
            float radius = Math.min(getWidth(), getHeight()) * 0.35f;

            int ringColor = lightTheme ? Color.argb(40, 18, 18, 22) : Color.argb(38, 255, 255, 255);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1));
            paint.setShader(null);
            paint.setColor(ringColor);
            for (int index = 1; index <= 3; index++) canvas.drawCircle(centerX, centerY, radius * index / 3f, paint);
            canvas.drawLine(centerX - radius, centerY, centerX + radius, centerY, paint);
            canvas.drawLine(centerX, centerY - radius, centerX, centerY + radius, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(accent());
            canvas.drawCircle(centerX, centerY, dp(4), paint);

            if (scanning) {
                double sweep = (System.currentTimeMillis() % 2400L) / 2400d * Math.PI * 2d;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(2));
                paint.setColor(withAlpha(accent(), 170));
                canvas.drawArc(centerX - radius, centerY - radius, centerX + radius, centerY + radius,
                        (float) Math.toDegrees(sweep), 52f, false, paint);
            }

            ArrayList<Peer> found = new ArrayList<>(peers.values());
            for (int index = 0; index < found.size(); index++) {
                float angle = (float) (index * Math.PI * 2d / Math.max(1, found.size()));
                float distance = radius * (0.42f + 0.16f * (index % 3));
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(found.get(index).compatible ? success() : warning());
                canvas.drawCircle(centerX + (float) Math.cos(angle) * distance,
                        centerY + (float) Math.sin(angle) * distance, dp(5), paint);
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(dp(11));
            paint.setColor(secondary());
            String label = found.isEmpty()
                    ? (scanning ? "Scanning…" : "Not scanning")
                    : found.size() + (found.size() == 1 ? " phone nearby" : " phones nearby");
            canvas.drawText(label, centerX, getHeight() - dp(6), paint);

            if (attached && scanning) postInvalidateDelayed(60L);
        }
    }

    // ---- downloads ---------------------------------------------------------

    private void renderDownloads() {
        ArrayList<File> files = new ArrayList<>();
        collectTransferFiles(transferDir(), files);
        Collections.sort(files, new Comparator<File>() {
            @Override public int compare(File left, File right) {
                return Long.compare(right.lastModified(), left.lastModified());
            }
        });

        // Every transfer the store knows about, with its real direction. This is
        // the same list the notification shade summarises, so a cancel in either
        // place shows up in both without a refresh dance.
        ArrayList<AemActivityStore.Row> openRows = new ArrayList<>();
        ArrayList<AemActivityStore.Row> finishedRows = new ArrayList<>();
        for (AemActivityStore.Row row : activityStore().list()) {
            if (!AemActivityStore.KIND_TRANSFER.equals(row.kind)) continue;
            if (row.isOpen()) openRows.add(row);
            else if (row.isTerminal()) finishedRows.add(row);
        }

        LinearLayout head = card();
        head.setPadding(dp(16), dp(13), dp(16), dp(13));
        head.addView(eyebrow("Saved on this phone"));
        TextView title = heading("Received files", 19f);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        titleParams.setMargins(0, dp(6), 0, dp(4));
        head.addView(title, titleParams);
        head.addView(body(SAVED_WHERE + " · no server copy exists."));
        TextView refresh = link("Refresh list");
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { render(); }
        });
        head.addView(refresh, new LinearLayout.LayoutParams(WRAP, WRAP));
        addCard(head);

        // Live rows from the store: cancel, pause and result are one model.
        if (!openRows.isEmpty()) {
            addSectionLabel(openRows.size() == 1 ? "1 active transfer" : openRows.size() + " active transfers");
            for (int index = 0; index < openRows.size(); index++) addCard(activityCard(openRows.get(index)));
        }

        // Active receives: show in-progress/resumable transfers with progress bar
        if (!activeReceives.isEmpty() || receiving) {
            for (int i = 0; i < activeReceives.size(); i++) {
                ActiveReceive a = activeReceives.get(i);
                addCard(activeReceiveCard(a));
            }
            if (activeReceives.isEmpty() && receiving && noInboundSender()) {
                // Show waiting state when in receive mode but no active transfer yet
                LinearLayout waiting = card();
                waiting.setBackground(rounded(withAlpha(success(), 12), 16, withAlpha(success(), 60)));
                waiting.addView(eyebrow("Receiving active"));
                waiting.addView(body("This phone is visible. Keep this screen open — incoming files will show progress here and in the banner."));
                TextView prog = new TextView(this);
                prog.setText("●  Listening as " + deviceName());
                prog.setTextColor(success());
                prog.setPadding(0, dp(6), 0, 0);
                waiting.addView(prog);
                addCard(waiting);
            }
            // Also show resume-partials that exist on disk even if no active socket
            ArrayList<File> resumeParts = new ArrayList<>();
            File resumeDirFile = resumeDir();
            if (resumeDirFile.isDirectory()) {
                File[] r = resumeDirFile.listFiles();
                if (r != null) {
                    for (File f : r) if (f.getName().endsWith(".part")) resumeParts.add(f);
                }
            }
            if (!resumeParts.isEmpty() && activeReceives.isEmpty()) {
                LinearLayout resumeCard = card();
                resumeCard.setBackground(rounded(withAlpha(warning(), 14), 16, withAlpha(warning(), 60)));
                resumeCard.addView(eyebrow("Resume available"));
                long totalResume = 0L;
                for (File f : resumeParts) totalResume += f.length();
                resumeCard.addView(body(resumeParts.size() + " partial file" + (resumeParts.size()==1?"":"s") + " · " + format(totalResume) + " kept for resume. The next transfer from the same phone will continue where it left off."));
                addCard(resumeCard);
            }
        }

        if (files.isEmpty()) {
            if (!activeReceives.isEmpty()) {
                // Don't show empty state when active receives exist
            } else {
                addEmptyState("↓", "Nothing received yet", "Files sent to this phone from AEM Transfer will appear here, ready to open, install or share.");
                return;
            }
        } else {
            addSectionLabel(files.size() == 1 ? "1 file" : files.size() + " files");
            int limit = Math.min(files.size(), 200);
            for (int index = 0; index < limit; index++) {
                addCard(downloadCard(files.get(index)));
            }
            if (files.size() > limit) content.addView(body("Showing the 200 most recent files."));
        }

        if (!finishedRows.isEmpty()) {
            addSectionLabel("Recent transfer results");
            int shown = Math.min(finishedRows.size(), 30);
            for (int index = 0; index < shown; index++) addCard(activityCard(finishedRows.get(index)));
            LinearLayout actions = card();
            actions.setPadding(dp(14), dp(10), dp(14), dp(10));
            TextView clear = link("Clear finished transfers");
            clear.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    for (AemActivityStore.Row row : activityStore().list()) {
                        if (AemActivityStore.KIND_TRANSFER.equals(row.kind) && row.isTerminal()) {
                            activityStore().remove(row.id);
                            AemNotificationController.cancelNotification(AemTransferActivity.this, row.id);
                        }
                    }
                    publishActivity();
                    render();
                }
            });
            actions.addView(clear, new LinearLayout.LayoutParams(WRAP, WRAP));
            addCard(actions);
        }
    }

    /** One row from the shared store, with the actions that actually apply to it. */
    private View activityCard(final AemActivityStore.Row row) {
        LinearLayout card = card();
        int tone = AemActivityStore.STATE_COMPLETED.equals(row.state) ? TONE_SUCCESS
                : AemActivityStore.STATE_FAILED.equals(row.state) || AemActivityStore.STATE_CANCELLED.equals(row.state) ? TONE_DANGER
                : AemActivityStore.STATE_DECLINED.equals(row.state) || AemActivityStore.STATE_PAUSED.equals(row.state) ? TONE_WARNING
                : TONE_ACCENT;
        card.setBackground(rounded(withAlpha(toneColor(tone), lightTheme ? 16 : 20), 16, withAlpha(toneColor(tone), 70)));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView directionBadge = text(row.isSending() ? "OUT" : "IN", 9.5f, toneColor(tone));
        directionBadge.setTypeface(bold());
        directionBadge.setLetterSpacing(0.1f);
        directionBadge.setPadding(dp(7), dp(4), dp(7), dp(4));
        directionBadge.setBackground(rounded(withAlpha(toneColor(tone), lightTheme ? 18 : 26), 8));
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        badgeParams.setMargins(0, 0, dp(9), 0);
        headerRow.addView(directionBadge, badgeParams);

        TextView name = text(row.name, 13f, ink());
        name.setTypeface(bold());
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        headerRow.addView(name, new LinearLayout.LayoutParams(0, WRAP, 1f));

        TextView state = text(row.title(), 10.5f, toneColor(tone));
        state.setTypeface(bold());
        headerRow.addView(state);
        card.addView(headerRow, new LinearLayout.LayoutParams(MATCH, WRAP));

        TextView meta = text((row.isSending() ? "To " : "From ") + row.peer + " · " + row.detailLine(), 11f, secondary());
        meta.setPadding(0, dp(5), 0, 0);
        meta.setMaxLines(3);
        card.addView(meta);

        if (row.isOpen() && row.size > 0L) {
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgress(row.percent());
            bar.setProgressTintList(ColorStateList.valueOf(toneColor(tone)));
            LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(MATCH, dp(6));
            barParams.setMargins(0, dp(9), 0, 0);
            card.addView(bar, barParams);
        }
        if (row.isOpen() && row.size <= 0L) {
            ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setIndeterminate(true);
            bar.setIndeterminateTintList(ColorStateList.valueOf(toneColor(tone)));
            LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(MATCH, dp(6));
            barParams.setMargins(0, dp(9), 0, 0);
            card.addView(bar, barParams);
        }

        if (row.isOpen()) {
            LinearLayout actions = new LinearLayout(this);
            actions.setPadding(0, dp(9), 0, 0);
            TextView cancel = pill("Cancel", false, 36);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    AemActivityStore.Row current = activityStore().get(row.id);
                    if (current == null || current.isTerminal()) { render(); return; }
                    // Same durable write as the notification action, then the owner
                    // is told to stop. One cancel path, two surfaces.
                    activityStore().record(AemActivityStore.EVENT_CANCELLED, current, AemActivityStore.ORIGIN_APP);
                    AemTransferControl.request(row.id, AemTransferControl.OP_CANCEL);
                    publishActivity();
                    render();
                }
            });
            actions.addView(cancel, new LinearLayout.LayoutParams(0, dp(36), 1f));
            TextView remove = pill("Remove from list", false, 36);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    toast("Cancel this transfer before removing it");
                }
            });
            LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(0, dp(36), 1f);
            removeParams.setMargins(dp(6), 0, 0, 0);
            actions.addView(remove, removeParams);
            card.addView(actions);
        } else if (AemActivityStore.STATE_FAILED.equals(row.state) && row.isSending()) {
            LinearLayout actions = new LinearLayout(this);
            actions.setPadding(0, dp(9), 0, 0);
            TextView remove = pill("Remove from list", false, 36);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    activityStore().remove(row.id);
                    AemNotificationController.cancelNotification(AemTransferActivity.this, row.id);
                    publishActivity();
                    render();
                }
            });
            actions.addView(remove, new LinearLayout.LayoutParams(0, dp(36), 1f));
            card.addView(actions);
        } else {
            LinearLayout actions = new LinearLayout(this);
            actions.setPadding(0, dp(9), 0, 0);
            TextView remove = pill("Remove from list", false, 36);
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    activityStore().remove(row.id);
                    AemNotificationController.cancelNotification(AemTransferActivity.this, row.id);
                    publishActivity();
                    render();
                }
            });
            actions.addView(remove, new LinearLayout.LayoutParams(0, dp(36), 1f));
            card.addView(actions);
        }
        return card;
    }

    private View downloadCard(final File file) {
        LinearLayout card = card();
        card.setPadding(dp(13), dp(12), dp(13), dp(12));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView badgeTile = tile(fileTile(file), withAlpha(accentSoft(), lightTheme ? 22 : 30), accentSoft());
        badgeTile.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        LinearLayout.LayoutParams tileParams = new LinearLayout.LayoutParams(dp(42), dp(42));
        tileParams.setMargins(0, 0, dp(11), 0);
        row.addView(badgeTile, tileParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(file.getName(), 13.5f, ink());
        name.setTypeface(bold());
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(name);
        // The list says received, because that is the only direction these files
        // arrived in; a pasted file from another app is labelled as such instead of
        // pretending it was transferred.
        String when = new SimpleDateFormat("d MMM · HH:mm", Locale.getDefault()).format(new Date(file.lastModified()));
        TextView meta = text("Incoming · " + format(file.length()) + " · " + when, 10.5f, muted());
        meta.setPadding(0, dp(2), 0, 0);
        texts.addView(meta);
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));
        card.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));

        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, dp(10), 0, 0);

        boolean packageFile = isPackageFile(file);
        String primaryLabel = packageFile
                ? (isPackageInstalled(file) ? "Open app" : "Install")
                : "Open";
        TextView primary = pill(primaryLabel, true, 38);
        primary.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (isPackageFile(file) && isPackageInstalled(file)) openInstalledPackage(file);
                else if (isPackageFile(file)) installPackage(file);
                else openTransferredFile(file);
            }
        });
        actions.addView(primary, new LinearLayout.LayoutParams(0, dp(38), 1f));

        TextView share = pill("Share", false, 38);
        share.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { shareTransferredFile(file); }
        });
        LinearLayout.LayoutParams shareParams = new LinearLayout.LayoutParams(0, dp(38), 1f);
        shareParams.setMargins(dp(6), 0, 0, 0);
        actions.addView(share, shareParams);

        TextView delete = pill("Delete", false, 38);
        delete.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { confirmDelete(file); }
        });
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(0, dp(38), 1f);
        deleteParams.setMargins(dp(6), 0, 0, 0);
        actions.addView(delete, deleteParams);

        card.addView(actions, new LinearLayout.LayoutParams(MATCH, WRAP));
        return card;
    }

    private View activeReceiveCard(final ActiveReceive a) {
        LinearLayout card = card();
        card.setBackground(rounded(withAlpha(accent(), 18), 16, withAlpha(accent(), 90)));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = text("●", 10f, accent());
        head.addView(dot);
        TextView st = text("Receiving from " + (a.sender == null ? "nearby phone" : a.sender), 12f, accentSoft());
        st.setTypeface(bold());
        st.setPadding(dp(6), 0, 0, 0);
        head.addView(st, new LinearLayout.LayoutParams(0, WRAP, 1f));
        TextView pct = text(a.total > 0 ? (a.done * 100 / a.total) + "%" : "…", 12f, ink());
        pct.setTypeface(bold());
        head.addView(pct);
        card.addView(head);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(a.total > 0 ? (int)(a.done * 100 / a.total) : 0);
        bar.setProgressTintList(ColorStateList.valueOf(accent()));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(MATCH, dp(6));
        barParams.setMargins(0, dp(10), 0, dp(4));
        card.addView(bar, barParams);
        TextView detail = text(a.count + (a.count==1?" file":" files") + " · " + format(a.done) + " / " + format(a.total), 11.5f, secondary());
        card.addView(detail);
        a.pctView = pct;
        a.progressBar = bar;
        a.detailView = detail;
        return card;
    }

    private String fileTile(File file) {
        String extension = extensionOf(file.getName());
        if (extension.isEmpty()) return "FILE";
        if (extension.length() > 4) extension = extension.substring(0, 4);
        return extension.toUpperCase(Locale.US);
    }

    // ---- history -----------------------------------------------------------

    private void renderHistory() {
        ArrayList<HistoryEntry> entries = readHistory();

        LinearLayout head = card();
        head.setPadding(dp(16), dp(13), dp(16), dp(13));
        head.addView(eyebrow("Recent activity"));
        TextView title = heading("Transfer history", 19f);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        titleParams.setMargins(0, dp(6), 0, dp(4));
        head.addView(title, titleParams);
        head.addView(body("Sent, received, installed and failed items are kept on this phone only."));
        if (!entries.isEmpty()) {
            TextView clear = link("Clear history");
            clear.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { confirmClearHistory(); }
            });
            head.addView(clear, new LinearLayout.LayoutParams(WRAP, WRAP));
        }
        addCard(head);

        if (entries.isEmpty()) {
            addEmptyState("↕", "No activity yet", "Send or receive something and the verified result will be listed here.");
            return;
        }

        for (int index = 0; index < entries.size(); index++) {
            addCard(historyCard(entries.get(index)));
        }
    }

    private View historyCard(HistoryEntry entry) {
        LinearLayout card = card();
        card.setPadding(dp(13), dp(11), dp(14), dp(11));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);

        int tone = actionTone(entry.action);
        TextView badge = text(entry.action, 9.5f, toneColor(tone));
        badge.setTypeface(bold());
        badge.setLetterSpacing(0.1f);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(8), dp(5), dp(8), dp(5));
        badge.setBackground(rounded(withAlpha(toneColor(tone), lightTheme ? 18 : 26), 8));
        LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        badgeParams.setMargins(0, 0, dp(11), 0);
        row.addView(badge, badgeParams);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(entry.name, 13f, ink());
        name.setTypeface(bold());
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(name);
        String when = entry.time > 0
                ? new SimpleDateFormat("d MMM · HH:mm", Locale.getDefault()).format(new Date(entry.time))
                : "Unknown time";
        String meta = when + (entry.size > 0 ? " · " + format(entry.size) : "")
                + (entry.detail == null || entry.detail.isEmpty() ? "" : " · " + entry.detail);
        TextView metaView = text(meta, 10.5f, muted());
        metaView.setPadding(0, dp(2), 0, 0);
        texts.addView(metaView);
        row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

        card.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
        return card;
    }

    private int actionTone(String action) {
        if ("FAILED".equals(action)) return TONE_DANGER;
        if ("RECEIVED".equals(action) || "INSTALLED".equals(action)) return TONE_SUCCESS;
        if ("SENT".equals(action)) return TONE_ACCENT;
        return TONE_WARNING;
    }

    // ------------------------------------------------------------------ Wi-Fi Direct

    private void initP2p() {
        p2p = (WifiP2pManager) getSystemService(WIFI_P2P_SERVICE);
        if (p2p == null) return;
        p2pChannel = p2p.initialize(this, getMainLooper(), null);
        peerListListener = new WifiP2pManager.PeerListListener() {
            @Override public void onPeersAvailable(android.net.wifi.p2p.WifiP2pDeviceList list) {
                if (list == null || nearby == false) return;
                if (!firstPeerTimingLogged && !list.getDeviceList().isEmpty() && discoveryStartedAt > 0L) {
                    firstPeerTimingLogged = true;
                    logTiming("sender_first_wifi_peer", "elapsed_ms=" + elapsedMillisSince(discoveryStartedAt)
                            + " peer_count=" + list.getDeviceList().size());
                }
                boolean added = false;
                for (WifiP2pDevice device : list.getDeviceList()) {
                    if (device == null || device.deviceAddress == null) continue;
                    if (peers.containsKey(device.deviceAddress)) continue;
                    String name = device.deviceName;
                    if (name == null || name.trim().isEmpty()) name = "Wi-Fi Direct device";
                    String fallbackToken = "";
                    peers.put(device.deviceAddress, new Peer(device.deviceAddress, name.trim(), fallbackToken, true));
                    added = true;
                }
                if (added) schedulePeerRender();
            }
        };
        p2pReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent == null ? null : intent.getAction();
                if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                    int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        boolean wasActive = receiving || receivePreparing || scanning;
                        receiving = false;
                        receivePreparing = false;
                        receiveArmed = false;
                        scanning = false;
                        connected = false;
                        connectPending = false;
                        sessionActive.set(false);
                        closeServer();
                        cancelDiscoveryLoop();
                        AemTransferService.stop(AemTransferActivity.this);
                        if (wasActive) {
                            showBanner("Wi-Fi Direct turned off", "Turn Wi-Fi back on, then start again.", TONE_WARNING, 0);
                            render();
                        }
                    }
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    requestConnectionInfo();
                } else if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
                    if (p2p != null && p2pChannel != null && hasNearbyPermission()) {
                        try { p2p.requestPeers(p2pChannel, peerListListener); } catch (Exception ignored) {}
                        // A receiver is only useful once it has a group, and several ROMs
                        // never deliver the connection-info callback after createGroup().
                        // Ask directly, and refresh the advertised address with it.
                        if (!senderRole && receiveArmed) requestReceiverGroupInfo();
                    }
                } else if (WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION.equals(action)) {
                    int discoveryState = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1);
                    if (discoveryState == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED && scanning && nearby) {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (scanning && nearby && hasNearbyPermission()) {
                                    discoverAemReceivers("broadcast_restart");
                                }
                            }
                        }, 600L);
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(p2pReceiver, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(p2pReceiver, filter);
    }

    private boolean wifiEnabled() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            return wifi != null && wifi.isWifiEnabled();
        } catch (Exception error) {
            return true;
        }
    }

    private boolean locationEnabled() {
        if (Build.VERSION.SDK_INT >= 33) return true;
        try {
            android.location.LocationManager manager =
                    (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
            if (manager != null) {
                try {
                    return manager.isLocationEnabled();
                } catch (Exception ignored) {
                    // Fallback for older APIs: check providers enabled
                    return manager.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER)
                            || manager.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER);
                }
            }
            return true;
        } catch (Exception error) {
            return true;
        }
    }

    private boolean wifiReady() {
        return wifiEnabled() && (Build.VERSION.SDK_INT >= 33 || locationEnabled());
    }

    private boolean hasNearbyPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNearbyPermission(String action) {
        pendingPermissionAction = action;
        ArrayList<String> permissions = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        } else {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        showBanner("Nearby permission needed", "AEM uses Wi-Fi Direct to find the other phone. No internet or location history is used.", TONE_WARNING, 0);
        requestPermissions(permissions.toArray(new String[0]), PERM_NEARBY);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == PERM_NEARBY) {
            if (hasNearbyPermission()) {
                String action = pendingPermissionAction;
                pendingPermissionAction = null;
                hideBanner();
                if ("receive".equals(action)) startReceivingFlow();
                else startSendFlow();
            } else {
                showBanner("Permission not granted", "Allow nearby devices to use AEM Transfer.", TONE_DANGER, 0,
                        "Settings", new Runnable() {
                            @Override public void run() { openAppSettings(); }
                        });
            }
        } else if (requestCode == PERM_MEDIA) {
            if (pendingMediaCategory != null && hasMediaPermission(pendingMediaCategory)) {
                pendingMediaCategory = null;
                render();
            } else if (pendingMediaCategory != null) {
                showBanner("Media access not granted", "You can still send items through Files.", TONE_WARNING, 6000);
            }
        }
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception error) {
            toast("Open Settings → Apps → AEM → Permissions");
        }
    }

    private void openWifiSettings() {
        try {
            Intent intent = Build.VERSION.SDK_INT >= 29
                    ? new Intent(Settings.Panel.ACTION_WIFI)
                    : new Intent(Settings.ACTION_WIFI_SETTINGS);
            startActivity(intent);
        } catch (Exception error) {
            try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); }
            catch (Exception ignored) { toast("Open Settings → Network & internet → Wi-Fi"); }
        }
    }

    private void openLocationSettings() {
        try { startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
        catch (Exception error) { toast("Open Settings → Location"); }
    }

    private boolean hasMediaPermission(String mediaCategory) {
        if (Build.VERSION.SDK_INT < 33) {
            return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(mediaPermission(mediaCategory)) == PackageManager.PERMISSION_GRANTED;
    }

    private String mediaPermission(String mediaCategory) {
        if ("Photos".equals(mediaCategory)) return Manifest.permission.READ_MEDIA_IMAGES;
        if ("Videos".equals(mediaCategory)) return Manifest.permission.READ_MEDIA_VIDEO;
        return Manifest.permission.READ_MEDIA_AUDIO;
    }

    private String permissionToRequest(String mediaCategory) {
        if (Build.VERSION.SDK_INT >= 33) return mediaPermission(mediaCategory);
        return Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private void requestConnectionInfo() {
        if (p2p == null || p2pChannel == null || !hasNearbyPermission()) return;
        try {
            p2p.requestConnectionInfo(p2pChannel, new WifiP2pManager.ConnectionInfoListener() {
                @Override public void onConnectionInfoAvailable(WifiP2pInfo info) {
                    if (info == null) return;
                    lastGroupInfo = info;
                    groupOwnerAddress = info.groupOwnerAddress == null ? null : info.groupOwnerAddress.getHostAddress();
                    logTiming("p2p_group_info", "formed=" + info.groupFormed
                            + " is_group_owner=" + info.isGroupOwner
                            + " has_address=" + (info.groupOwnerAddress != null)
                            + " sender=" + senderRole);
                    if (!info.groupFormed) {
                        if (senderRole && connectPending && sessionActive.get()) {
                            logTiming("sender_p2p_group_info", "group_formed=false");
                        }
                        if (connected) {
                            connected = false;
                            activeHost = null;
                            if (!receiving) sessionActive.set(false);
                            if ("Transfer".equals(section) && !nearby) updateBottomBar();
                        }
                        return;
                    }
                    if (!senderRole) {
                        if (!receiving && receiveArmed) {
                            receiving = true;
                            receivePreparing = false;
                            render();
                        }
                        // The group exists now, so the record can stick. This is the point
                        // where the other phone becomes able to see this one at all.
                        if (info.groupFormed && localService == null && receiveArmed) advertiseReceiver();
                        refreshReceiverGroupState();
                        return;
                    }
                    if (sendingNow.get() && connected) return;
                    if (!sessionActive.get() || !connectPending) return;
                    logTiming("sender_p2p_group_info", "group_formed=true is_group_owner=" + info.isGroupOwner
                            + " group_owner_address_available=" + (info.groupOwnerAddress != null));
                    if (!senderWantsGroupOwner && info.isGroupOwner) {
                        // Android does not promise the other phone wins `groupOwnerIntent`;
                        // several ROMs ignore it. Protocol 6 only ever sends over a
                        // connection the *sender* dials, so a sender that owns the group
                        // cannot push bytes. Instead of stopping (which made the pair
                        // device-selective), drop the group and negotiate once more with
                        // the strongest possible "be the client" intent; only a repeated
                        // refusal is a real failure.
                        if (++ownerReports <= MAX_GROUP_RENEGOTIATIONS) {
                            logTiming("sender_group_renegotiate", "reports=" + ownerReports
                                    + " android_ignored_client_intent=true");
                            renegotiateAsClient();
                            return;
                        }
                        logTiming("sender_p2p_both_owners", "reports=" + ownerReports);
                        // Android will not let this phone be the client. Do not dead-end:
                        // the receiver's code path does not depend on who owns the group
                        // once the two phones are on the same link, so offer it here.
                        failLink("Android gave this phone the Wi-Fi Direct host role twice, so it cannot dial the other phone.");
                        final Peer ownerPeer = connectPeer;
                        showBanner("Could not become the connecting phone",
                                "Android keeps making this phone the Wi-Fi Direct host. On the other phone keep Receive on, then enter its five-character code.",
                                TONE_WARNING, 0, "Enter code", new Runnable() {
                                    @Override public void run() { promptForCode(ownerPeer); }
                                });
                        return;
                    }
                    String host = info.groupOwnerAddress == null ? null : info.groupOwnerAddress.getHostAddress();
                    if (host == null || host.isEmpty()) {
                        // Formed but not published yet: re-ask rather than sitting forever.
                        ui.postDelayed(new Runnable() {
                            @Override public void run() { if (connectPending && sessionActive.get()) requestConnectionInfo(); }
                        }, 1200L);
                        return;
                    }
                    if (p2pConnectStartedAt > 0L) {
                        logTiming("sender_p2p_link_ready", "elapsed_ms=" + elapsedMillisSince(p2pConnectStartedAt));
                        p2pConnectStartedAt = 0L;
                    }
                    connectPending = false;
                    activeHost = host;
                    connected = true;
                    sessionActive.set(true);
                    nearby = false;
                    scanning = false;
                    stopDiscovery();
                    ui.removeCallbacks(connectWatchdog);
                    render();
                    startSendingSelection();
                }
            });
        } catch (Exception ignored) { }
    }

    private final Runnable connectWatchdog = new Runnable() {
        @Override public void run() {
            if (!sessionActive.get() || connected || sendingNow.get()) return;
            logTiming("sender_p2p_connect_timeout", "elapsed_ms=" + elapsedMillisSince(p2pConnectStartedAt)
                    + " owner_reports=" + ownerReports);
            failLink(linkFailureText("timeout"));
            final Peer timedOutPeer = connectPeer;
            showBanner("The link did not come up",
                    "Wi-Fi Direct did not finish joining these phones. Try again, or enter the five-character code from the receiving phone.",
                    TONE_WARNING, 0, "Enter code", new Runnable() {
                        @Override public void run() { promptForCode(timedOutPeer); }
                    });
        }
    };

    /**
     * The address a sender would have to dial to reach this phone, or "" when there is
     * none yet. A 169.254.x.x address is what Android assigns when DHCP never answered;
     * it is never reachable from the other phone, so it is reported as no address
     * rather than printed as if it worked.
     */
    private String handoffAddress() {
        String[] candidates = {groupOwnerAddress, localWifiAddress()};
        for (String candidate : candidates) {
            if (candidate == null) continue;
            String address = candidate.trim();
            if (address.isEmpty() || "0.0.0.0".equals(address) || "255.255.255.255".equals(address)) continue;
            if (address.startsWith("169.254.")) continue;
            if (address.indexOf('.') < 0) continue;
            return address;
        }
        return "";
    }

    /**
     * The only thing the screen may say about the band. A measured 5 GHz link is the
     * one case that gets to say "high speed"; an unreadable band says why instead of
     * implying either band.
     */
    private String bandSuffix() {
        if ("5ghz".equals(actualBand)) return " · 5 GHz";
        if ("2.4ghz".equals(actualBand)) return " · 2.4 GHz";
        if ("needs_android_10".equals(bandNote)) return " · band on Android 10+";
        return "";
    }

    private void readGroupBand(WifiP2pGroup group) {
        if (group == null) return;
        try {
            // getFrequency() is API 29+. Older phones cannot read the band at all, which
            // is a platform limit and not evidence that the link is slow.
            int frequency = Build.VERSION.SDK_INT >= 29 ? group.getFrequency() : 0;
            if (frequency >= 4900 && frequency <= 5925) {
                actualBand = "5ghz";
            } else if (frequency > 0) {
                actualBand = "2.4ghz";
            } else {
                actualBand = "";
                bandNote = Build.VERSION.SDK_INT >= 29 ? "unreadable" : "needs_android_10";
                logTiming("group_band", "frequency=0 band=unknown note=" + bandNote);
                return;
            }
            bandNote = "measured";
            logTiming("group_band", "frequency=" + frequency + " band=" + actualBand);
            // A sender that can see the group can also say whether it is on the fast band.
            if ("Transfer".equals(section)) render();
        } catch (Throwable ignored) { }
    }

    /**
     * Ask Android for the receiver's own group, and use the answer to advertise and to
     * publish the address. Several ROMs call `createGroup`'s listener but never deliver
     * a connection-info callback for the receiver, which left the record unadvertised and
     * the address unpublished — "the other phone cannot see mine".
     */
    private void requestReceiverGroupInfo() {
        if (p2p == null || p2pChannel == null || !hasNearbyPermission()) return;
        if (receiverGroupPolling) return;
        receiverGroupPolling = true;
        try {
            p2p.requestGroupInfo(p2pChannel, new WifiP2pManager.GroupInfoListener() {
                @Override public void onGroupInfoAvailable(WifiP2pGroup group) {
                    receiverGroupPolling = false;
                    if (group == null) {
                        logTiming("receiver_group_missing", "armed=" + receiveArmed);
                        return;
                    }
                    if (groupOwnerAddress == null && group.isGroupOwner()) {
                        String own = localWifiAddress();
                        if (own != null && !own.isEmpty()) groupOwnerAddress = own;
                    }
                    readGroupBand(group);
                    if (localService == null && receiveArmed) advertiseReceiver();
                    if ("Transfer".equals(section)) render();
                }
            });
        } catch (Exception error) {
            receiverGroupPolling = false;
        }
    }

    private void refreshReceiverGroupState() {
        if (p2p == null || p2pChannel == null || senderRole) return;
        try {
            p2p.requestGroupInfo(p2pChannel, new WifiP2pManager.GroupInfoListener() {
                @Override public void onGroupInfoAvailable(WifiP2pGroup group) {
                    if (group == null) return;
                    readGroupBand(group);
                    if (!group.isGroupOwner()) return;
                    boolean hasClients = group.getClientList() != null && !group.getClientList().isEmpty();
                    if (!hasClients && connected) {
                        connected = false;
                        remoteName = null;
                        remoteToken = null;
                        if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
                        if ("Transfer".equals(section)) render();
                    }
                }
            });
        } catch (Exception ignored) { }
    }

    private void failLink(String message) {
        ownerReports = 0;
        senderServesLink = false;
        connectPeer = null;
        if (busyConnectRetry != null) {
            ui.removeCallbacks(busyConnectRetry);
            busyConnectRetry = null;
        }
        if (p2pConnectStartedAt > 0L) {
            logTiming("sender_p2p_link_failed", "elapsed_ms=" + elapsedMillisSince(p2pConnectStartedAt));
            p2pConnectStartedAt = 0L;
        }
        sessionActive.set(false);
        sendingNow.set(false);
        connectPending = false;
        connected = false;
        activeHost = null;
        ui.removeCallbacks(connectWatchdog);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try { if (p2p != null && p2pChannel != null) p2p.removeGroup(p2pChannel, noop()); } catch (Exception ignored) { }
        if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
        else AemTransferService.stop(this);
        showBanner("Connection failed", message, TONE_DANGER, 0, "Scan again", new Runnable() {
            @Override public void run() { startSendFlow(); }
        });
        if (nearby) render();
        updateBottomBar();
    }

    // ---- discovery ---------------------------------------------------------

    private void startSendFlow() {
        if (!hasNearbyPermission()) {
            pendingPermissionAction = "send";
            requestNearbyPermission("send");
            return;
        }
        pendingPermissionAction = null;
        if (receiving || receivePreparing) stopReceivingFlow(false);
        if (connected && activeHost != null) {
            if (selected.isEmpty()) {
                toast("Pick something to send first, then Send again");
                nearby = true;
                scanning = false;
                render();
                showBanner("Pick files first", "Choose apps, photos or files on the Transfer tab, then return here to send.", TONE_WARNING, 0, "Go to Transfer", new Runnable() {
                    @Override public void run() { nearby = false; scanning = false; stopDiscovery(); render(); }
                });
                return;
            }
            startSendingSelection();
            return;
        }
        senderRole = true;
        receiveMode = false;
        if (senderToken == null) senderToken = randomToken();
        if (!wifiReady()) {
            nearby = true;
            scanning = false;
            render();
            return;
        }
        // Allow scanning even without selection so user can verify the other phone is visible.
        // The actual Send is still gated in connectToPeer/startSendingSelection.
        beginDiscovery();
        if (selected.isEmpty()) {
            showBanner("Pick files to send", "You can scan for phones now. Pick files on the Transfer tab before tapping Send on a device.", TONE_ACCENT, 6000);
        }
    }

    private void beginDiscovery() {
        if (p2p == null || p2pChannel == null) {
            showBanner("Wi-Fi Direct unavailable", "This phone does not expose Wi-Fi Direct to apps.", TONE_DANGER, 7000);
            return;
        }
        nearby = true;
        scanning = true;
        senderRole = true;
        discoveryStartedAt = SystemClock.elapsedRealtime();
        firstPeerTimingLogged = false;
        firstDnsServiceTimingLogged = false;
        firstReceiverRecordInvalidLogged = false;
        firstReceiverTimingLogged = false;
        logTiming("sender_discovery_start", "interval_ms=" + DISCOVERY_INTERVAL_MS);
        peers.clear();
        render();
        showTransferBanner("Finding a phone", "Keep the other phone on AEM → Receive", 0, false);
        try {
            p2p.stopPeerDiscovery(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { resetGroupThenDiscover(); }
                @Override public void onFailure(int reason) { resetGroupThenDiscover(); }
            });
        } catch (Exception error) {
            resetGroupThenDiscover();
        }
    }

    private void resetGroupThenDiscover() {
        try {
            p2p.removeGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { startServiceDiscovery(); }
                @Override public void onFailure(int reason) { startServiceDiscovery(); }
            });
        } catch (Exception error) {
            startServiceDiscovery();
        }
    }

    private void startServiceDiscovery() {
        if (p2p == null || p2pChannel == null) return;
        try {
            p2p.setDnsSdResponseListeners(p2pChannel, dnsServiceListener, dnsTxtListener);
            p2p.clearServiceRequests(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { addServiceRequest(); }
                @Override public void onFailure(int reason) {
                    logTiming("sender_service_request_clear_failed", "reason=" + reason);
                    addServiceRequest();
                }
            });
        } catch (Exception error) {
            logTiming("sender_service_discovery_setup_failed", "exception=" + error.getClass().getSimpleName());
            showBanner("Discovery failed", "Wi-Fi Direct is unavailable right now.", TONE_DANGER, 7000);
        }
    }

    private void addServiceRequest() {
        if (p2p == null || p2pChannel == null || !nearby || !scanning) return;
        try {
            serviceRequest = WifiP2pDnsSdServiceRequest.newInstance();
            p2p.addServiceRequest(p2pChannel, serviceRequest, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    logTiming("sender_service_request_added", "elapsed_ms=" + elapsedMillisSince(discoveryStartedAt));
                    showTransferBanner("Looking for nearby phones", "Keep the other phone on AEM → Receive", 0, false);
                    discoverAemReceivers("initial");
                    scheduleDiscoveryLoop();
                }
                @Override public void onFailure(int reason) {
                    logTiming("sender_service_request_failed", "reason=" + reason);
                    scanning = false;
                    showBanner("Service discovery failed", "Android could not listen for AEM receivers (" + reason + ").",
                            TONE_DANGER, 0, "Try again", new Runnable() {
                                @Override public void run() { beginDiscovery(); }
                            });
                    render();
                }
            });
        } catch (Exception error) {
            logTiming("sender_service_request_failed", "exception=" + error.getClass().getSimpleName());
            scanning = false;
            showBanner("Service discovery failed", "Android could not listen for AEM receivers.", TONE_DANGER, 7000);
            render();
        }
    }

    private void discoverAemReceivers(final String source) {
        if (p2p == null || p2pChannel == null || !nearby || !scanning || connectPending || serviceRequest == null) return;
        try {
            p2p.discoverServices(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    logTiming("sender_service_discovery_started", "source=" + source);
                }
                @Override public void onFailure(int reason) {
                    logTiming("sender_service_discovery_failed", "source=" + source + " reason=" + reason);
                }
            });
        } catch (Exception error) {
            logTiming("sender_service_discovery_failed", "source=" + source
                    + " exception=" + error.getClass().getSimpleName());
        }
    }

    private final WifiP2pManager.DnsSdServiceResponseListener dnsServiceListener =
            new WifiP2pManager.DnsSdServiceResponseListener() {
                @Override public void onDnsSdServiceAvailable(String instanceName, String registrationType, WifiP2pDevice device) {
                    boolean isAemService = registrationType != null
                            && registrationType.toLowerCase(Locale.US).contains("_aemtransfer._tcp");
                    if (isAemService && !firstDnsServiceTimingLogged && discoveryStartedAt > 0L) {
                        firstDnsServiceTimingLogged = true;
                        logTiming("sender_dns_service_seen", "elapsed_ms=" + elapsedMillisSince(discoveryStartedAt)
                                + " has_device=" + (device != null));
                    }
                    // The TXT record carries the identity; no peer metadata is logged here.
                }
            };

    private final WifiP2pManager.DnsSdTxtRecordListener dnsTxtListener =
            new WifiP2pManager.DnsSdTxtRecordListener() {
                @Override public void onDnsSdTxtRecordAvailable(String fullDomainName, Map<String, String> record, WifiP2pDevice device) {
                    if (device == null || device.deviceAddress == null || record == null) return;
                    if (!"receiver".equals(record.get("role"))) return;
                    String token = record.get("token");
                    if (token == null || token.trim().isEmpty()) {
                        if (!firstReceiverRecordInvalidLogged && discoveryStartedAt > 0L) {
                            firstReceiverRecordInvalidLogged = true;
                            logTiming("sender_receiver_record_invalid", "reason=missing_token"
                                    + " elapsed_ms=" + elapsedMillisSince(discoveryStartedAt));
                        }
                        return;
                    }
                    String name = record.get("name");
                    if (name == null || name.trim().isEmpty()) name = device.deviceName;
                    if (name == null || name.trim().isEmpty()) name = "Nearby phone";
                    String protocol = record.get("protocol");
                    boolean compatible = protocol == null || String.valueOf(PROTOCOL).equals(protocol);
                    if (!firstReceiverTimingLogged && discoveryStartedAt > 0L) {
                        firstReceiverTimingLogged = true;
                        logTiming("sender_receiver_record", "elapsed_ms=" + elapsedMillisSince(discoveryStartedAt)
                                + " compatible=" + compatible);
                    }
                    peers.put(device.deviceAddress, new Peer(device.deviceAddress, name.trim(), token, compatible));
                    schedulePeerRender();
                }
            };

    private void schedulePeerRender() {
        if (!nearby) return;
        if (peerRefreshRunnable != null) ui.removeCallbacks(peerRefreshRunnable);
        peerRefreshRunnable = new Runnable() {
            @Override public void run() {
                peerRefreshRunnable = null;
                if (nearby && "Transfer".equals(section)) render();
            }
        };
        ui.postDelayed(peerRefreshRunnable, 220L);
    }

    private void scheduleDiscoveryLoop() {
        cancelDiscoveryLoop();
        discoveryLoop = new Runnable() {
            @Override public void run() {
                if (!nearby || !scanning || connectPending) return;
                if (p2p != null && p2pChannel != null && hasNearbyPermission()) {
                    discoverAemReceivers("periodic");
                }
                ui.postDelayed(this, DISCOVERY_INTERVAL_MS);
            }
        };
        ui.postDelayed(discoveryLoop, DISCOVERY_INTERVAL_MS);
    }

    private void pauseDiscoveryForConnection(final Runnable onReady) {
        scanning = false;
        cancelDiscoveryLoop();
        if (p2p == null || p2pChannel == null) {
            if (onReady != null) onReady.run();
            return;
        }
        final Runnable clearRequests = new Runnable() {
            @Override public void run() {
                final WifiP2pDnsSdServiceRequest request = serviceRequest;
                serviceRequest = null;
                if (request == null) {
                    if (onReady != null) onReady.run();
                    return;
                }
                try {
                    p2p.removeServiceRequest(p2pChannel, request, new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() { if (onReady != null) onReady.run(); }
                        @Override public void onFailure(int reason) {
                            logTiming("sender_service_request_remove_failed", "reason=" + reason);
                            try {
                                p2p.clearServiceRequests(p2pChannel, new WifiP2pManager.ActionListener() {
                                    @Override public void onSuccess() { if (onReady != null) onReady.run(); }
                                    @Override public void onFailure(int clearReason) {
                                        logTiming("sender_service_requests_clear_failed", "reason=" + clearReason);
                                        if (onReady != null) onReady.run();
                                    }
                                });
                            } catch (Exception ignored) { if (onReady != null) onReady.run(); }
                        }
                    });
                } catch (Exception ignored) { if (onReady != null) onReady.run(); }
            }
        };
        try {
            p2p.stopPeerDiscovery(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { clearRequests.run(); }
                @Override public void onFailure(int reason) {
                    logTiming("sender_discovery_stop_for_connect_failed", "reason=" + reason);
                    clearRequests.run();
                }
            });
        } catch (Exception ignored) { clearRequests.run(); }
        logTiming("sender_discovery_paused_for_connect", "elapsed_ms=" + elapsedMillisSince(discoveryStartedAt));
    }

    private void cancelDiscoveryLoop() {
        if (discoveryLoop != null) {
            ui.removeCallbacks(discoveryLoop);
            discoveryLoop = null;
        }
    }

    private void connectToPeer(final Peer peer) {
        if (peer == null) return;
        if (!peer.compatible) {
            showBanner("Update AEM on the other phone", "Both phones need the same transfer protocol. Update the app, then scan again.", TONE_WARNING, 8000);
            return;
        }
        if (peer.token == null || peer.token.trim().isEmpty()) {
            showBanner("Receiver record not ready", "AEM found a Wi-Fi Direct peer, but has not received its authenticated receiver record yet. Keep the other phone on Receive → Listening and scan again when it appears as AEM Transfer · ready.", TONE_WARNING, 8000);
            return;
        }
        if (selected.isEmpty()) {
            showBanner("Pick files first", "Choose at least one app, photo or file on the Transfer tab, then tap Send on " + peer.name + ".", TONE_WARNING, 6000, "Go to Transfer", new Runnable() {
                @Override public void run() {
                    nearby = false;
                    scanning = false;
                    stopDiscovery();
                    render();
                }
            });
            toast("Pick something to send first");
            return;
        }
        if (p2p == null || p2pChannel == null) {
            toast("Wi-Fi Direct is unavailable");
            return;
        }
        if (sendingNow.get() || (sessionActive.get() && connected)) {
            toast("A transfer is already running");
            return;
        }
        remoteToken = peer.token;
        remoteName = peer.name;
        senderRole = true;
        connectPending = true;
        sessionActive.set(true);
        showTransferBanner("Connecting to " + peer.name, "Preparing Wi-Fi Direct. Keep the other phone on Receive.", 0, false);
        p2pConnectStartedAt = SystemClock.elapsedRealtime();
        pauseDiscoveryForConnection(new Runnable() {
            @Override public void run() {
                ui.postDelayed(new Runnable() {
                    @Override public void run() { requestP2pConnection(peer, 0); }
                }, 350L);
            }
        });
    }

    /**
     * Connect with a code instead of discovery.
     *
     * Discovery is the single most common failure ("the other phone never appears"),
     * and it depends on ROM behaviour that AEM cannot control. The receiver shows a
     * code carrying its group address, port and session token; the sender can type or
     * paste it and dial directly. The token is the same one Receive accepts, so this
     * grants nothing new: it is only honoured while that phone is receiving.
     */
    private void connectWithCode(String raw) {
        if (!ShortCode.valid(raw)) {
            showBanner("That code is not valid", "A connect code is five characters, like K7 M2 Q, and is shown on the receiving phone while Receive is on.", TONE_DANGER, 7000);
            logTiming("sender_manual_code_invalid", "length=" + (raw == null ? 0 : raw.length()));
            return;
        }
        String code = ShortCode.normalise(raw);
        // The code says *which* phone, never *how to reach* it: a phone that has not
        // joined the receiver's Wi-Fi Direct group cannot dial its address at all.
        Peer target = codePeer;
        if (target == null && peers.size() == 1) target = peers.values().iterator().next();
        if (target == null) {
            showBanner("Pick the receiving phone first", peers.isEmpty()
                    ? "No nearby phone is listed yet. On the receiving phone keep Receive on, then scan again here."
                    : "Tap the receiving phone in the list, then enter its code. The code says which phone; the list says how to reach it.",
                    TONE_WARNING, 9000);
            logTiming("sender_manual_code_no_peer", "peers=" + peers.size());
            return;
        }
        if (selected.isEmpty()) {
            showBanner("Pick files first", "Choose at least one app, photo or file, then enter the code again.", TONE_WARNING, 6000, "Go to Transfer", new Runnable() {
                @Override public void run() { nearby = false; scanning = false; stopDiscovery(); render(); }
            });
            return;
        }
        if (sendingNow.get() || (sessionActive.get() && connected)) {
            toast("A transfer is already running");
            return;
        }
        logTiming("sender_manual_code", "code_length=5 peer_listed=true");
        // The typed code replaces whatever the TXT record carried. This is the case the
        // code exists for: the device is listed but its token never arrived.
        Peer typed = new Peer(target.address, target.name, code, true);
        connectPeer = typed;
        remoteToken = code;
        remoteName = target.name;
        peers.put(target.address, typed);
        connectToPeer(typed);
    }

    /** The handoff a receiver shows: group address, port and the live session token. */
    /**
     * The five-character code, spaced for reading aloud ("K7 M2 Q").
     *
     * It deliberately no longer contains an address or a port: a phone that has not
     * joined this Wi-Fi Direct group cannot reach this address at all, so printing one
     * only produced dials that could never work — and it made the code far too long to
     * type. The sender picks this phone from its list and types this code to prove it
     * chose the right phone when the receiver's TXT record never arrived.
     */
    private String receiverCode() {
        if (localToken == null || localToken.isEmpty()) return "";
        return ShortCode.format(localToken);
    }

    /**
     * Replace an expired or spent code. Mirrors `refreshCode` in `src/domain/transferLink.ts`:
     * a code shown for too long, or guessed too often, stops being a key, and a new one is
     * issued in its place without touching the listener.
     */
    private void refreshLanCode() {
        if (!lanReceiving) return;
        localToken = ShortCode.generate();
        localCodeIssuedAt = System.currentTimeMillis();
        lanCodeFailures = 0;
        // Re-advertise: the service name carries the code, and a stale name would send the
        // other phone straight back into the expiry check.
        registerLanService();
        render();
    }

    /** This phone's own address on the Wi-Fi Direct interface, when Android has one. */
    private String localWifiAddress() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> interfaces = java.net.NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            while (interfaces != null && interfaces.hasMoreElements()) {
                java.net.NetworkInterface iface = interfaces.nextElement();
                if (iface == null || !iface.isUp()) continue;
                String name = iface.getName() == null ? "" : iface.getName();
                java.util.Enumeration<java.net.InetAddress> addresses = iface.getInetAddresses();
                while (addresses != null && addresses.hasMoreElements()) {
                    java.net.InetAddress candidate = addresses.nextElement();
                    if (candidate == null || candidate.isLoopbackAddress()) continue;
                    String host = candidate.getHostAddress();
                    if (host == null || host.indexOf('.') < 0) continue;
                    if (name.startsWith("p2p")) return host;
                    if (fallback == null) fallback = host;
                }
            }
            return fallback;
        } catch (Exception error) {
            logTiming("receiver_address_lookup_failed", "exception=" + error.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Why the band could not be read, for the log and the screen's note.
     *
     * There is deliberately no band *request* here. Android's public Wi-Fi Direct API
     * cannot ask for a band: `WifiP2pConfig.groupOwnerBand` is a hidden field with no
     * public setter and `groupOperatingFrequency` is not a field at all (a previous
     * attempt to set it did not compile). Other apps' "high speed mode" relies on
     * framework behaviour an ordinary app cannot drive, so AEM measures the band the
     * group actually negotiated and says nothing it cannot observe.
     */
    private String bandNote = "unreadable";

    private void requestP2pConnection(final Peer peer, final int busyRetries) {
        if (peer == null || !connectPending || !sessionActive.get()) return;
        connectPeer = peer;
        try {
            WifiP2pConfig config = new WifiP2pConfig();
            config.deviceAddress = peer.address;
            config.wps.setup = WpsInfo.PBC;
            // Intent 0 asks for the client role but several ROMs ignore it, so this is
            // a preference, not a guarantee: the connection callback handles either
            // outcome instead of failing when this phone ends up as the owner.
            config.groupOwnerIntent = 0;
            senderWantsGroupOwner = false;
            logTiming("sender_p2p_connect_requested", "peer_compatible=" + peer.compatible
                    + " busy_retry=" + busyRetries + " band=" + bandNote);
            p2p.connect(p2pChannel, config, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    logTiming("sender_p2p_connect_action_success", "elapsed_ms=" + elapsedMillisSince(p2pConnectStartedAt));
                    ui.removeCallbacks(connectWatchdog);
                    ui.postDelayed(connectWatchdog, 30_000L);
                }
                @Override public void onFailure(int reason) {
                    logTiming("sender_p2p_connect_action_failed", "reason=" + reason
                            + " busy_retry=" + busyRetries
                            + " elapsed_ms=" + elapsedMillisSince(p2pConnectStartedAt));
                    if (reason == WifiP2pManager.BUSY && busyRetries < MAX_P2P_BUSY_RETRIES) {
                        retryBusyP2pConnection(peer, busyRetries + 1);
                        return;
                    }
                    failLink(p2pFailureMessage(reason));
                }
            });
        } catch (Exception error) {
            failLink("Could not start the Wi-Fi Direct connection. Check that Wi-Fi is on, then scan again.");
        }
    }

    /**
     * Drop the group and connect again, this time with the weakest possible claim on
     * the owner role. `groupOwnerIntent` is a hint, so this is the only lever protocol
     * 6 gives a sender whose phone insists on hosting the link.
     */
    private void renegotiateAsClient() {
        final Peer peer = connectPeer;
        if (peer == null || !sessionActive.get()) return;
        connectPending = true;
        if (p2pConnectStartedAt <= 0L) p2pConnectStartedAt = SystemClock.elapsedRealtime();
        showTransferBanner("Reconnecting", "Android gave this phone the host role. Asking again with the other phone as host…", 0, false);
        try {
            p2p.removeGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { requestP2pConnection(peer, 0); }
                @Override public void onFailure(int reason) {
                    logTiming("sender_group_renegotiate_remove_failed", "reason=" + reason);
                    requestP2pConnection(peer, 0);
                }
            });
        } catch (Exception error) {
            logTiming("sender_group_renegotiate_failed", "exception=" + error.getClass().getSimpleName());
            requestP2pConnection(peer, 0);
        }
    }

    private void retryBusyP2pConnection(final Peer peer, final int nextRetry) {
        showTransferBanner("Wi-Fi Direct is busy", "Clearing the previous scan and retrying the connection…", 0, false);
        pauseDiscoveryForConnection(new Runnable() {
            @Override public void run() {
                final Runnable retry = new Runnable() {
                    @Override public void run() {
                        busyConnectRetry = null;
                        requestP2pConnection(peer, nextRetry);
                    }
                };
                try {
                    p2p.removeGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                        @Override public void onSuccess() { busyConnectRetry = retry; ui.postDelayed(retry, 900L); }
                        @Override public void onFailure(int reason) {
                            logTiming("sender_stale_group_remove_failed", "reason=" + reason);
                            busyConnectRetry = retry;
                            ui.postDelayed(retry, 900L);
                        }
                    });
                } catch (Exception ignored) {
                    busyConnectRetry = retry;
                    ui.postDelayed(retry, 900L);
                }
            }
        });
    }

    private String p2pFailureMessage(int reason) {
        if (reason == WifiP2pManager.BUSY) {
            return "Android Wi-Fi Direct is still busy after retries. Close any other Wi-Fi Direct session on this phone, then tap Scan again.";
        }
        if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
            return "This phone or its current Wi-Fi configuration does not support Wi-Fi Direct. Check Wi-Fi settings or use another transfer method.";
        }
        if (reason == WifiP2pManager.ERROR) {
            return "Android could not start Wi-Fi Direct. Check that Wi-Fi is enabled on both phones, then scan again.";
        }
        return "Android rejected the Wi-Fi Direct connection (error " + reason + "). Check Wi-Fi Direct is available on both phones, then scan again.";
    }

    private void disconnectLink() {
        ownerReports = 0;
        senderServesLink = false;
        connectPeer = null;
        if (busyConnectRetry != null) {
            ui.removeCallbacks(busyConnectRetry);
            busyConnectRetry = null;
        }
        if (sendingNow.get()) {
            sendAborted = true;
        }
        closeQuietly(activeSendSocket);
        activeSendSocket = null;
        sessionActive.set(false);
        sendingNow.set(false);
        activeTransferCancel = null;
        connectPending = false;
        connected = false;
        activeHost = null;
        remoteToken = null;
        senderToken = null;
        remoteName = null;
        ui.removeCallbacks(connectWatchdog);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try { if (p2p != null && p2pChannel != null) p2p.removeGroup(p2pChannel, noop()); } catch (Exception ignored) { }
        if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
        else AemTransferService.stop(this);
        showBanner("Disconnected", "The local link is closed. Nothing is left running.", TONE_ACCENT, 4000);
        render();
    }

    private void swapLinkDirection() {
        // Let user reverse sender/receiver without manual disconnect + mode switch.
        if (sendingNow.get()) {
            toast("Wait for the current transfer to finish");
            return;
        }
        if (senderRole && connected) {
            // Was sender, become receiver
            sessionActive.set(false);
            sendingNow.set(false);
            connected = false;
            activeHost = null;
            remoteName = null;
            remoteToken = null;
            ui.removeCallbacks(connectWatchdog);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            try { if (p2p != null && p2pChannel != null) p2p.removeGroup(p2pChannel, noop()); } catch (Exception ignored) { }
            AemTransferService.stop(this);
            receiveMode = true;
            senderRole = false;
            showBanner("Switched to Receive", "Now the other phone can send to you. Tap Start receiving.", TONE_ACCENT, 5000);
            render();
            // Auto-start receiving for convenience
            startReceivingFlow();
        } else if (receiving || receiveArmed) {
            // Was receiver, become sender
            stopReceivingFlow(false);
            receiveMode = false;
            senderRole = true;
            if (senderToken == null) senderToken = randomToken();
            showBanner("Switched to Send", "Pick files, then scan for the other phone.", TONE_ACCENT, 5000);
            render();
            if (!selected.isEmpty()) beginDiscovery();
        } else {
            toast("Start Send or Receive first");
        }
    }

    private void stopDiscovery() {
        scanning = false;
        cancelDiscoveryLoop();
        if (peerRefreshRunnable != null) {
            ui.removeCallbacks(peerRefreshRunnable);
            peerRefreshRunnable = null;
        }
        peers.clear();
        try { if (p2p != null && p2pChannel != null) p2p.stopPeerDiscovery(p2pChannel, noop()); } catch (Exception ignored) { }
        try { if (p2p != null && p2pChannel != null) p2p.clearServiceRequests(p2pChannel, noop()); } catch (Exception ignored) { }
        serviceRequest = null;
    }

    // ---- the simple path: same Wi-Fi, plain socket -------------------------

    /**
     * Whether the simple path can be used right now, and why not when it cannot.
     *
     * This is the answer to "why is my store using Wi-Fi Direct": it does not have to.
     * When both phones are on the same Wi-Fi network there is no group to form and no
     * owner to negotiate — one phone opens a socket to the other. Wi-Fi Direct stays as
     * the fallback for when there is no shared network at all.
     */
    private String lanReadinessNote() {
        String address = lanAddress == null ? "" : lanAddress;
        if (!LanTransfer.onWifi(this)) return "Wi-Fi is off. Join a Wi-Fi network to use it, or switch to Wi-Fi Direct.";
        String problem = LanTransfer.addressProblem(address);
        if (!problem.isEmpty()) return problem;
        return "";
    }

    private boolean lanReady() {
        return lanReadinessNote().isEmpty();
    }

    private void refreshLanAddress() {
        lanAddress = LanTransfer.wifiAddress(this);
    }

    /** Start the LAN receiver: a socket, a five-character code, and a consent prompt. */
    private void startLanReceive() {
        refreshLanAddress();
        String problem = LanTransfer.addressProblem(lanAddress);
        if (!problem.isEmpty()) {
            showBanner("Local Wi-Fi transfer needs an address", problem, TONE_WARNING, 8000);
            logTiming("lan_receive_no_address", "reason=" + (lanAddress.isEmpty() ? "empty" : "unusable"));
            return;
        }
        // A fresh code every time the receiver arms. The doc on ShortCode.generate says exactly
        // this: reusing the token across a stop/start would hand back a code from a previous
        // session, and its age would either be meaningless or already past the lifetime.
        localToken = ShortCode.generate();
        localCodeIssuedAt = System.currentTimeMillis();
        lanCodeFailures = 0;
        closeLanServer();
        try {
            lanServer = new LanTransfer.Server();
        } catch (Exception error) {
            logTiming("lan_server_bind_failed", "port=" + LanTransfer.PORT
                    + " exception=" + error.getClass().getSimpleName());
            showBanner("Local Wi-Fi receiver could not open", linkFailureText("port_busy"), TONE_DANGER, 9000);
            return;
        }
        lanReceiving = true;
        receiveArmed = true;
        senderRole = false;
        AemTransferService.start(this, "Ready to receive", "On this Wi-Fi as " + lanAddress);
        registerLanService();
        logTiming("lan_server_listening", "port=" + LanTransfer.PORT + " address_present=true");
        showBanner("Ready on this Wi-Fi", "The other phone opens AEM → Send → On this Wi-Fi and picks " + deviceName() + ".", TONE_SUCCESS, 7000);
        transferIo.execute(new Runnable() {
            @Override public void run() {
                while (lanServer != null && !lanServer.stopped()) {
                    try {
                        final LanTransfer.Incoming incoming = lanServer.accept();
                        synchronized (lanSockets) { lanSockets.add(incoming.socket); }
                        transferIo.execute(new Runnable() {
                            @Override public void run() {
                                try { handleLanIncoming(incoming); }
                                finally {
                                    synchronized (lanSockets) { lanSockets.remove(incoming.socket); }
                                    closeQuietly(incoming.socket);
                                }
                            }
                        });
                    } catch (Exception error) {
                        break;
                    }
                }
            }
        });
        render();
    }

    // ------------------------------------------------------------------ LAN discovery

    /**
     * Advertise this receiver as `_aemlan._tcp` so the other phone can list it instead of
     * asking someone to read an IP address off a screen. Discovery is best-effort: some
     * networks are client-isolated and block multicast, and the manual card stays exactly
     * as it was for those.
     */
    private void registerLanService() {
        unregisterLanService();
        String token = localToken;
        // Advertising without a code would publish "AEM <name> null" and `setAttribute`
        // rejects a null value outright. A receiver with no code is not discoverable; that
        // is the honest state, and the manual card covers it.
        if (token == null || token.isEmpty()) return;
        try {
            if (nsdManager == null) nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            // The service name embeds the five-character code so the sender's list can show
            // "Pixel - code K7 M2 Q" without a second round trip. It is not a secret: the
            // handshake still has to carry the code, and it only proves intent. DNS-SD caps
            // a service name at 63 bytes, so the device name is trimmed rather than trusted.
            String label = deviceName() == null ? "AEM" : deviceName().trim();
            if (label.length() > 40) label = label.substring(0, 40);
            info.setServiceName("AEM " + label + " " + token);
            info.setServiceType(LanTransfer.SERVICE_TYPE);
            info.setPort(LanTransfer.PORT);
            info.setAttribute("code", token);
            info.setAttribute("name", label);
            lanRegistration = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo registered) {
                    logTiming("lan_service_registered", "port=" + LanTransfer.PORT);
                }
                @Override public void onRegistrationFailed(NsdServiceInfo failed, int errorCode) {
                    // Not fatal: the address + code card is the fallback.
                    logTiming("lan_service_register_failed", "error=" + errorCode);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo unregistered) { }
                @Override public void onUnregistrationFailed(NsdServiceInfo failed, int errorCode) { }
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, lanRegistration);
        } catch (Exception error) {
            logTiming("lan_service_register_failed", "exception=" + error.getClass().getSimpleName());
        }
    }

    private void unregisterLanService() {
        NsdManager.RegistrationListener current = lanRegistration;
        lanRegistration = null;
        if (current == null || nsdManager == null) return;
        try { nsdManager.unregisterService(current); } catch (Exception ignored) { }
    }

    /** Look for receivers on this Wi-Fi. Results land in `lanPeers` and re-render the card. */
    private void startLanDiscovery() {
        if (lanDiscovering) return;
        try {
            if (nsdManager == null) nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) {
                showBanner("Cannot look for phones", "This phone has no service-discovery support, so type the address instead.", TONE_WARNING, 7000);
                return;
            }
            synchronized (lanPeers) { lanPeers.clear(); }
            synchronized (lanResolveQueue) { lanResolveQueue.clear(); }
            // Some ROMs never deliver an earlier resolve callback, which would leave the
            // in-flight flag set and make a new scan look busy forever.
            lanResolving = false;
            lanDiscovering = true;
            lanDiscovery = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String serviceType) {
                    logTiming("lan_discovery_started", "type=" + serviceType);
                }
                @Override public void onServiceFound(NsdServiceInfo found) { queueLanResolve(found); }
                @Override public void onServiceLost(NsdServiceInfo lost) {
                    if (lost == null || lost.getServiceName() == null) return;
                    boolean changed;
                    synchronized (lanPeers) { changed = lanPeers.remove(lost.getServiceName()) != null; }
                    if (changed) refreshLanDiscoveryUi();
                }
                @Override public void onDiscoveryStopped(String serviceType) { lanDiscovering = false; }
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    lanDiscovering = false;
                    logTiming("lan_discovery_failed", "stage=start;error=" + errorCode);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            showBanner("Cannot look for phones", "This network blocks phone-to-phone discovery. Type the receiving phone's address instead.", TONE_WARNING, 8000);
                        }
                    });
                }
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    lanDiscovering = false;
                }
            };
            nsdManager.discoverServices(LanTransfer.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, lanDiscovery);
        } catch (Exception error) {
            lanDiscovering = false;
            logTiming("lan_discovery_failed", "stage=start;exception=" + error.getClass().getSimpleName());
        }
    }

    /** Queue a find and resolve the next one; `NsdManager` rejects concurrent resolves. */
    private void queueLanResolve(NsdServiceInfo found) {
        if (found == null || !lanDiscovering) return;
        synchronized (lanResolveQueue) { lanResolveQueue.add(found); }
        resolveNextLanService();
    }

    private void resolveNextLanService() {
        NsdServiceInfo next;
        synchronized (lanResolveQueue) {
            if (lanResolving) return;
            next = lanResolveQueue.poll();
            if (next == null) return;
            lanResolving = true;
        }
        resolveLanService(next);
    }

    /** A resolved service carries the address; the name alone is not dialable. */
    private void resolveLanService(final NsdServiceInfo found) {
        if (found == null || nsdManager == null) { lanResolving = false; return; }
        try {
            nsdManager.resolveService(found, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo failed, int errorCode) {
                    // Common on isolated networks; the manual card still works.
                    logTiming("lan_resolve_failed", "error=" + errorCode);
                    lanResolving = false;
                    resolveNextLanService();
                }
                @Override public void onServiceResolved(NsdServiceInfo resolved) {
                    if (resolved == null) {
                        // Release the in-flight flag: otherwise one empty callback wedges
                        // discovery for the life of the screen.
                        lanResolving = false;
                        resolveNextLanService();
                        return;
                    }
                    java.net.InetAddress address = resolved.getHost();
                    String host = address == null ? "" : address.getHostAddress();
                    // The LAN path only ever dials private addresses (LanTransfer.addressProblem),
                    // and a resolved address must pass the same rule before it is shown.
                    if (LanTransfer.addressProblem(host).length() > 0) {
                        logTiming("lan_resolve_rejected", "reason=not_private");
                        lanResolving = false;
                        resolveNextLanService();
                        return;
                    }
                    synchronized (lanPeers) { lanPeers.put(resolved.getServiceName(), host); }
                    lanResolving = false;
                    refreshLanDiscoveryUi();
                    resolveNextLanService();
                }
            });
        } catch (Exception error) {
            lanResolving = false;
            logTiming("lan_resolve_failed", "exception=" + error.getClass().getSimpleName());
        }
    }

    private void stopLanDiscovery() {
        NsdManager.DiscoveryListener current = lanDiscovery;
        lanDiscovery = null;
        lanDiscovering = false;
        synchronized (lanResolveQueue) { lanResolveQueue.clear(); }
        lanResolving = false;
        if (current == null || nsdManager == null) return;
        try { nsdManager.stopServiceDiscovery(current); } catch (Exception ignored) { }
    }

    private void refreshLanDiscoveryUi() {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (!isFinishing()) render();
            }
        });
    }

    /** The code shown inside a discovered service name, so a tap can prefill it. */
    private static String codeInServiceName(String serviceName) {
        if (serviceName == null) return "";
        String[] words = serviceName.trim().split("\\s+");
        for (int index = words.length - 1; index >= 0; index--) {
            if (ShortCode.valid(words[index])) return ShortCode.normalise(words[index]);
        }
        return "";
    }

    private void closeLanServer() {
        LanTransfer.Server current = lanServer;
        lanServer = null;
        lanReceiving = false;
        localCodeIssuedAt = 0L;
        lanCodeFailures = 0;
        unregisterLanService();
        if (current != null) current.close();
        ArrayList<Socket> sockets;
        synchronized (lanSockets) { sockets = new ArrayList<>(lanSockets); }
        for (int index = 0; index < sockets.size(); index++) closeQuietly(sockets.get(index));
        synchronized (lanSockets) { lanSockets.clear(); }
    }

    /**
     * One LAN sender, handled with the same safety rules as the Wi-Fi Direct path: the
     * code must match, the person must accept, every file is hashed, and a partial file
     * is kept so a dropped link resumes instead of restarting.
     */
    private void handleLanIncoming(final LanTransfer.Incoming incoming) {
        String stage = "handshake";
        boolean locked = false;
        try {
            // The LAN receiver used to accept an unlimited number of senders while the
            // Wi-Fi Direct receiver capped them at MAX_INBOUND_SENDERS. Both serve the same
            // person, so both share the same count now; a socket that cannot get a slot is
            // refused instead of silently starving the worker pool the sender also needs.
            if (!acquireInboundSlot()) {
                throw new IOException("Too many phones are already sending (" + MAX_INBOUND_SENDERS + "). Wait for one to finish.");
            }
            locked = true;
            DataInputStream in = new DataInputStream(new BufferedInputStream(incoming.socket.getInputStream(), 256 * 1024));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(incoming.socket.getOutputStream(), 128 * 1024));
            int protocol = in.readInt();
            if (protocol != LanTransfer.PROTOCOL) {
                logTiming("lan_protocol_mismatch", "received=" + protocol);
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Different AEM version", "Both phones need the same LAN protocol. Update AEM on the other phone.", TONE_WARNING, 8000);
                    }
                });
                return;
            }
            String transferId = in.readUTF();
            String senderName = in.readUTF();
            String offeredCode = in.readUTF();
            String peerToken = in.readUTF();
            if (!receiveArmed || !lanReceiving || localToken == null) throw new IOException("This phone is not receiving.");
            if (!LanTransfer.codeMatches(localToken, offeredCode)) {
                // A wrong code is not free: count it, and after enough of them the code on
                // screen is spent even though five characters on their own are cheap to guess.
                lanCodeFailures = LanTransfer.noteCodeFailure(lanCodeFailures);
                final boolean spent = lanCodeFailures >= LAN_CODE_ATTEMPTS;
                logTiming("lan_code_mismatch", "stage=handshake;failures=" + lanCodeFailures);
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (spent) {
                            refreshLanCode();
                            showBanner("Wrong code", "Too many wrong codes, so this phone is showing a new one. Read it out again.", TONE_WARNING, 8000);
                        } else {
                            showBanner("Wrong code", "The code sent by the other phone does not match the one shown here. Copy a fresh five-character code.", TONE_WARNING, 8000);
                        }
                    }
                });
                return;
            }
            lanCodeFailures = 0;
            stage = "manifest";
            long[] total = new long[1];
            List<LanTransfer.Entry> entries = LanTransfer.readManifest(in, total);
            final String label = senderName == null || senderName.trim().isEmpty() ? "a nearby phone" : senderName.trim();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (receiving || lanReceiving) render();
                }
            });
            stage = "consent";
            // A LAN receive is the same risk to the process as a Wi-Fi Direct one, so it
            // gets the same protection: the screen stays awake and the session runs in the
            // data-sync foreground service while bytes are moving.
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    AemTransferService.start(AemTransferActivity.this, "Receiving files",
                            "On this Wi-Fi from " + label);
                }
            });
            // Refuse a transfer that cannot fit before anybody confirms it. Failing here is
            // a sentence; failing at 97% is a wasted wait.
            final String space = LanTransfer.spaceProblem(transferDir(), total[0]);
            if (!space.isEmpty()) {
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                logTiming("lan_transfer_no_space", "needed=" + total[0]);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Not enough space", space, TONE_DANGER, 9000);
                    }
                });
                return;
            }
            boolean accepted = confirmIncoming(label, entries.size(), total[0], incoming.host, transferId);
            if (!accepted) {
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                logTiming("lan_transfer_declined", "items=" + entries.size());
                return;
            }
            out.writeInt(1);
            // Answer with the offsets already on disk, so a resent file resumes.
            File directory = transferDir();
            File resume = new File(directory, ".resume");
            if (!resume.exists() && !resume.mkdirs()) throw new IOException("Could not prepare the resume folder.");
            for (int index = 0; index < entries.size(); index++) {
                LanTransfer.Entry entry = entries.get(index);
                // The resume file is keyed on the whole relative path (LanTransfer.partialName),
                // not just the file name: two folders in one selection can both hold `photo.jpg`.
                File partial = new File(resume, LanTransfer.partialName(entry));
                // A file finished in an earlier attempt leaves a `.done` marker holding its
                // length, and that marker — not "offset equals size" — is what says there is
                // nothing left to send. The offset comparison also matched zero-byte files,
                // which were then announced, counted in the success banner, and never written.
                File done = new File(resume, partial.getName() + ".done");
                long marked = readDoneSize(done);
                if (marked == entry.size) {
                    // "Already delivered": size + 1 is a sentinel the sender skips. It has to be
                    // a sentinel rather than `size`, because a zero-byte file is also size 0 and
                    // the sender could not otherwise tell "you have it" from "send me this".
                    entry.offset = entry.size + 1L;
                } else if (marked < 0L) {
                    // No marker at all: an interrupted transfer, which is exactly what resume is
                    // for. Keep the partial and report what it holds.
                    entry.offset = partial.exists() ? Math.min(partial.length(), entry.size) : 0L;
                } else {
                    // A marker that names a different length belongs to different content that
                    // merely shared this path. The `.part` beside it is that old content, and
                    // resuming the new file from it would fail its checksum forever.
                    done.delete();
                    partial.delete();
                    entry.offset = 0L;
                }
                out.writeLong(entry.offset);
            }
            out.flush();
            stage = "payload";
            long done = 0L;
            for (int index = 0; index < entries.size(); index++) {
                LanTransfer.Entry entry = entries.get(index);
                if (entry.offset > entry.size) continue; // already delivered
                final int itemIndex = index;
                File saved = LanTransfer.receiveFile(in, directory, resume, entry, null);
                done += entry.size;
                final String savedName = saved.getName();
                final long percent = total[0] <= 0 ? 100L : Math.min(100L, done * 100L / total[0]);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showTransferBanner("Receiving from " + label, savedName + " · " + percent + "%", (int) percent, percent < 100L);
                    }
                });
                final String published = publishToDownloads(saved);
                recordHistory("RECEIVED", saved.getName(), saved.length(),
                        published == null ? "Saved inside AEM only (" + SAVED_WHERE + " was unavailable)"
                                : "Saved to " + SAVED_WHERE);
                logTiming("lan_item_saved", "index=" + itemIndex + " bytes=" + saved.length()
                        + " published=" + (published != null));
            }
            // Tell the sender the whole batch verified and was renamed. Without this the
            // sender reported success as soon as it had written its last byte, before the
            // receiver had checked or saved anything.
            out.writeInt(1);
            out.flush();
            logTiming("lan_transfer_complete", "items=" + entries.size() + " total_bytes=" + total[0]);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    showBanner("Received on this Wi-Fi", entries.size() + (entries.size() == 1 ? " item saved" : " items saved") + " to " + SAVED_WHERE + ".", TONE_SUCCESS, 7000);
                    render();
                }
            });
        } catch (Exception error) {
            logTiming("lan_receive_failed", "stage=" + stage + " exception=" + error.getClass().getSimpleName());
            final String message = stage.equals("handshake")
                    ? "The other phone could not start the transfer over Wi-Fi."
                    : "The transfer stopped while " + stage + ". The bytes already received are kept.";
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    showBanner("Local Wi-Fi transfer interrupted", message, TONE_DANGER, 9000);
                    if (lanReceiving) AemTransferService.update("Ready to receive", "On this Wi-Fi as " + lanAddress);
                    render();
                }
            });
        } finally {
            if (locked) releaseInboundSlot();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!sendingNow.get()) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (!lanReceiving) AemTransferService.stop(AemTransferActivity.this);
                }
            });
        }
    }

    /**
     * Send over the local network. This is the "simple process": find the phone on the
     * same Wi-Fi, type the five characters it shows, send. No group, no owner, no join.
     */
    private void sendOverLan(final String address, final String code) {
        final ArrayList<Item> items = new ArrayList<>(selected);
        if (items.isEmpty()) { toast("Pick something to send first"); return; }
        if (!sendingNow.compareAndSet(false, true)) return;
        final String problem = LanTransfer.addressProblem(address);
        if (!problem.isEmpty()) {
            sendingNow.set(false);
            showBanner("Not a local address", problem, TONE_WARNING, 8000);
            return;
        }
        if (!ShortCode.valid(code)) {
            sendingNow.set(false);
            showBanner("Check the code", "A connect code is five characters, like K7 M2 Q.", TONE_WARNING, 7000);
            return;
        }
        senderRole = true;
        sendAborted = false;
        if (transferId == null) transferId = UUID.randomUUID().toString();
        if (senderToken == null) senderToken = randomToken();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showTransferBanner("Connecting on this Wi-Fi", "Opening " + address + "…", 0, false);
        AemTransferService.start(this, "Sending files", "Connecting on this Wi-Fi");
        logTiming("lan_send_start", "items=" + items.size() + " address_present=true");
        transferIo.execute(new Runnable() {
            @Override public void run() {
                String error = null;
                long sent = 0L;
                long total = 0L;
                for (int index = 0; index < items.size(); index++) total += items.get(index).size;
                Socket socket = null;
                try {
                    socket = LanTransfer.connect(address, 8000);
                    DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 256 * 1024));
                    DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 128 * 1024));
                    LanTransfer.writeHandshake(out, transferId, deviceName(), ShortCode.normalise(code), senderToken);
                    out.writeInt(items.size());
                    out.writeLong(total);
                    for (int index = 0; index < items.size(); index++) {
                        Item item = items.get(index);
                        // The relative path (not the flattened label): a folder send keeps
                        // its structure. A single file arrives as just its name.
                        out.writeUTF(item.path);
                        out.writeLong(item.size);
                    }
                    out.flush();
                    int accepted = in.readInt();
                    if (accepted != 1) throw new IOException("The other phone declined this transfer.");
                    long[] offsets = new long[items.size()];
                    for (int index = 0; index < items.size(); index++) {
                        offsets[index] = in.readLong();
                        // `size + 1` is the receiver's "already delivered, skip it" sentinel.
                        if (offsets[index] < 0 || offsets[index] > items.get(index).size + 1L) {
                            throw new IOException("Invalid resume point.");
                        }
                        sent += offsets[index];
                    }
                    byte[] buffer = LanTransfer.buffer();
                    for (int index = 0; index < items.size(); index++) {
                        if (sendAborted) throw new IOException("The transfer was cancelled.");
                        Item item = items.get(index);
                        if (offsets[index] > item.size) continue; // already delivered
                        InputStream source = openItem(item);
                        if (source == null) throw new IOException("Cannot read " + item.label() + ".");
                        try {
                            long left = item.size - offsets[index];
                            MessageDigest digest = MessageDigest.getInstance("SHA-256");
                            // Hash the bytes the receiver already holds, so the digest
                            // describes the whole file. Skipping them and hashing only the
                            // tail (the old behaviour) meant the checksum described
                            // bytes[offset:], not the file: a corrupt or truncated prefix on
                            // the receiver still "verified", and the two sides could never
                            // prove they agreed about the file they were rebuilding.
                            long remainingPrefix = offsets[index];
                            while (remainingPrefix > 0L) {
                                int read = source.read(buffer, 0, (int) Math.min(buffer.length, remainingPrefix));
                                if (read < 0) throw new IOException("The source file changed while sending.");
                                digest.update(buffer, 0, read);
                                remainingPrefix -= read;
                            }
                            int read;
                            while (left > 0L && (read = source.read(buffer, 0, (int) Math.min(buffer.length, left))) > 0) {
                                digest.update(buffer, 0, read);
                                out.write(buffer, 0, read);
                                left -= read;
                                sent += read;
                                final int percent = total <= 0 ? 100 : (int) Math.min(100L, sent * 100L / total);
                                final String label = item.label();
                                if (percent % 5 == 0) {
                                    runOnUiThread(new Runnable() {
                                        @Override public void run() {
                                            showTransferBanner("Sending on this Wi-Fi", percent + "% · " + label, percent, percent < 100);
                                        }
                                    });
                                }
                            }
                            out.write(digest.digest());
                            out.flush();
                        } finally {
                            try { source.close(); } catch (Exception ignored) { }
                        }
                    }
                    // The receiver answers only after every file verified and was
                    // renamed, so "sent" now means "verified on the other phone".
                    int result = in.readInt();
                    if (result != 1) throw new IOException("The other phone could not verify the files.");
                } catch (Exception failure) {
                    error = describe(failure);
                    logTiming("lan_send_failed", "exception=" + failure.getClass().getSimpleName());
                } finally {
                    closeQuietly(socket);
                }
                final String result = error;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        sendingNow.set(false);
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        if (result == null) {
                            for (Item item : items) { selected.remove(item); selectedKeys.remove(item.key); }
                            transferId = null;
                            activeSignature = null;
                            recordHistory("SENT", items.get(0).path, totalBytes(items), "Verified over local Wi-Fi");
                            showBanner("Sent over this Wi-Fi", items.size() + (items.size() == 1 ? " item sent and verified." : " items sent and verified."), TONE_SUCCESS, 7000);
                            AemTransferService.stop(AemTransferActivity.this);
                        } else if (sendAborted) {
                            showBanner("Transfer cancelled", "Nothing else was sent.", TONE_ACCENT, 5000);
                        } else {
                            showBanner("Local Wi-Fi transfer failed", result + " " + lanFailureHint(result), TONE_DANGER, 0,
                                    "Use Wi-Fi Direct", new Runnable() {
                                        @Override public void run() { transferRoute = "direct"; nearby = false; startSendFlow(); }
                                    });
                        }
                        sendAborted = false;
                        updateBottomBar();
                        render();
                    }
                });
            }
        });
    }

    private long totalBytes(ArrayList<Item> items) {
        long total = 0L;
        for (int index = 0; index < items.size(); index++) total += items.get(index).size;
        return total;
    }

    /**
     * The next thing to check, chosen from what actually failed. The old version appended "both
     * phones must be on the same Wi-Fi" to every failure, so a checksum mismatch and a declined
     * transfer both read as network problems and sent the person to the wrong screen.
     */
    private String lanFailureHint(String failure) {
        String text = failure == null ? "" : failure.toLowerCase(java.util.Locale.US);
        if (text.contains("checksum") || text.contains("did not match")) {
            return "The bytes that arrived did not match what was sent, so nothing was saved as verified. Try again; if it keeps happening, the file may be changing on the sending phone.";
        }
        if (text.contains("declined") || text.contains("not accepting") || text.contains("not receiving")) {
            return "The other phone did not accept this transfer. Ask whoever is holding it to keep Receive on and accept the prompt.";
        }
        if (text.contains("space")) {
            return "There is not enough room on the receiving phone. Free some space there and send again.";
        }
        if (text.contains("code")) {
            return "The five-character code changed or did not match. Read the code on the receiving phone again.";
        }
        return "Check that the receiving phone still has Receive on, that both phones are on the same Wi-Fi network, and that its five-character code has not changed.";
    }

    /** The sender's simple path: address + five characters, no Wi-Fi Direct involved. */
    private void addSendOnWifiCard() {
        refreshLanAddress();
        LinearLayout card = card();
        card.addView(eyebrow("On this Wi-Fi"));
        String problem = LanTransfer.addressProblem(lanAddress);
        if (!problem.isEmpty()) {
            card.addView(body("This phone is not on a private Wi-Fi network, so the simple path is unavailable. " + problem));
            card.addView(text("Wi-Fi Direct below works without any network.", 10.5f, muted()));
            addCard(card);
            return;
        }
        card.addView(body("Both phones on the same Wi-Fi. Find the other phone below, or type its address and five-character code. Nothing else to set up."));

        // What DNS-SD found. The receiver advertises `_aemlan._tcp` with its code in the
        // service name, so a tap fills in both fields and nothing has to be read aloud.
        final ArrayList<String> foundNames = new ArrayList<>();
        final ArrayList<String> foundHosts = new ArrayList<>();
        synchronized (lanPeers) {
            for (java.util.Map.Entry<String, String> peer : lanPeers.entrySet()) {
                foundNames.add(peer.getKey());
                foundHosts.add(peer.getValue());
            }
        }
        final EditText addressInput = new EditText(this);
        final EditText codeInput;

        addressInput.setHint("192.168.1.20");
        addressInput.setSingleLine(true);
        addressInput.setTextSize(14f);
        addressInput.setTypeface(Typeface.MONOSPACE);
        addressInput.setTextColor(ink());
        addressInput.setHintTextColor(muted());
        addressInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        addressInput.setBackground(rounded(sunken(), 12, sunkenBorder()));
        LinearLayout.LayoutParams addressParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        addressParams.setMargins(0, dp(10), 0, 0);
        card.addView(addressInput, addressParams);

        codeInput = new EditText(this);
        codeInput.setHint("K7 M2 Q");
        codeInput.setSingleLine(true);
        codeInput.setTextSize(20f);
        codeInput.setGravity(Gravity.CENTER);
        codeInput.setTypeface(Typeface.MONOSPACE);
        codeInput.setTextColor(ink());
        codeInput.setHintTextColor(muted());
        codeInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        codeInput.setBackground(rounded(sunken(), 12, sunkenBorder()));
        LinearLayout.LayoutParams codeParams = new LinearLayout.LayoutParams(MATCH, WRAP);
        codeParams.setMargins(0, dp(8), 0, 0);
        card.addView(codeInput, codeParams);

        if (!foundNames.isEmpty()) {
            card.addView(text("Found on this Wi-Fi", 10.5f, muted()));
            for (int index = 0; index < foundNames.size(); index++) {
                final String name = foundNames.get(index);
                final String host = foundHosts.get(index);
                // A discovered name is a label the other phone chose, so show it as one; the
                // code inside it is only a convenience and an unreadable one must leave the
                // field empty rather than half-filled with something that will be refused.
                final String foundCode = codeInServiceName(name);
                final String shownCode = ShortCode.valid(foundCode) ? ShortCode.format(foundCode) : "";
                TextView peer = pill(name, false, 42);
                peer.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        addressInput.setText(host);
                        codeInput.setText(shownCode);
                    }
                });
                LinearLayout.LayoutParams peerParams = new LinearLayout.LayoutParams(MATCH, dp(42));
                peerParams.setMargins(0, dp(6), 0, 0);
                card.addView(peer, peerParams);
            }
        }
        TextView look = pill(lanDiscovering ? "Looking for phones…" : "Look for phones on this Wi-Fi", false, 40);
        look.setEnabled(!lanDiscovering);
        look.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { startLanDiscovery(); }
        });
        LinearLayout.LayoutParams lookParams = new LinearLayout.LayoutParams(MATCH, dp(40));
        lookParams.setMargins(0, dp(8), 0, 0);
        card.addView(look, lookParams);

        TextView send = pill("Send on this Wi-Fi", true, 42);
        send.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                String address = addressInput.getText() == null ? "" : addressInput.getText().toString().trim();
                String code = codeInput.getText() == null ? "" : codeInput.getText().toString();
                sendOverLan(address, code);
            }
        });
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(MATCH, dp(42));
        sendParams.setMargins(0, dp(10), 0, 0);
        card.addView(send, sendParams);
        addCard(card);
    }

    /** The simple-path card: this phone's address, the code, and no Wi-Fi Direct at all. */
    private void addLanCard(LinearLayout parent) {
        refreshLanAddress();
        LinearLayout card = card();
        card.addView(eyebrow("On this Wi-Fi"));
        String problem = LanTransfer.addressProblem(lanAddress);
        if (!problem.isEmpty()) {
            card.addView(body("This phone is not on a private Wi-Fi network right now, so the simple path is unavailable. " + problem));
            TextView direct = pill("Use Wi-Fi Direct instead", false, 42);
            direct.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { transferRoute = "direct"; render(); }
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(42));
            params.setMargins(0, dp(12), 0, 0);
            card.addView(direct, params);
            addCard(card);
            return;
        }
        card.addView(body(lanReceiving
                ? "Reachable at " + lanAddress + " on this Wi-Fi. A phone on the same network sends to you — no Wi-Fi Direct, no pairing."
                : "One tap and any phone on this Wi-Fi can send to you over the network you are already using."));
        if (lanReceiving && localToken != null) {
            TextView code = text(ShortCode.format(localToken), 22f, accentSoft());
            code.setTypeface(Typeface.MONOSPACE);
            code.setGravity(Gravity.CENTER);
            code.setPadding(dp(12), dp(10), dp(12), dp(10));
            code.setTextIsSelectable(true);
            code.setBackground(rounded(withAlpha(accent(), 14), 12, withAlpha(accent(), 70)));
            LinearLayout.LayoutParams codeParams = new LinearLayout.LayoutParams(MATCH, WRAP);
            codeParams.setMargins(0, dp(10), 0, 0);
            card.addView(code, codeParams);
            TextView hint = text("Five characters. The other phone: Send → On this Wi-Fi → type this code.", 10.5f, muted());
            hint.setPadding(0, dp(6), 0, 0);
            card.addView(hint);
        }
        TextView action = pill(lanReceiving ? "Stop local receiving" : "Be reachable on this Wi-Fi", !lanReceiving, 42);
        action.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (lanReceiving) {
                    closeLanServer();
                    AemTransferService.stop(AemTransferActivity.this);
                    showBanner("Local receiving stopped", "This phone is no longer reachable on the Wi-Fi network.", TONE_ACCENT, 5000);
                    render();
                } else {
                    startLanReceive();
                }
            }
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH, dp(42));
        params.setMargins(0, dp(12), 0, 0);
        card.addView(action, params);
        addCard(card);
    }

    // ---- receiving ---------------------------------------------------------

    private void startReceivingFlow() {
        if (!hasNearbyPermission()) {
            pendingPermissionAction = "receive";
            requestNearbyPermission("receive");
            return;
        }
        receiveMode = true;
        senderRole = false;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, PERM_NOTIFICATIONS); }
            catch (Exception ignored) { }
        }
        if (!wifiReady()) {
            nearby = false;
            scanning = false;
            render();
            return;
        }
        if (p2p == null || p2pChannel == null) {
            showBanner("Wi-Fi Direct unavailable", "This phone does not expose Wi-Fi Direct to apps.", TONE_DANGER, 7000);
            return;
        }
        stopDiscovery();
        nearby = false;
        receiving = false;
        receivePreparing = true;
        // The session token IS the five-character code this phone shows. A longer token
        // buys nothing here: only members of the Wi-Fi Direct group can reach the port,
        // and the code is rotated every time Receive arms.
        localToken = ShortCode.generate();
        if (senderToken == null) senderToken = randomToken();
        startServer();
        receiveArmed = true;
        advertisementAttempts = 0;
        // Deliberately NOT advertised yet. A local service added before the group is
        // formed is dropped by the framework on several ROMs — the sender then sees a
        // Wi-Fi Direct peer with no AEM record, or nothing at all. Advertise from
        // onGroupInfoAvailable instead, when the group really exists.
        createReceiverGroup(0);
        render();
    }

    private void createReceiverGroup(final int attempt) {
        if (p2p == null || p2pChannel == null) return;
        try {
            p2p.removeGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { doCreateReceiverGroup(attempt); }
                @Override public void onFailure(int reason) { doCreateReceiverGroup(attempt); }
            });
        } catch (Exception error) {
            doCreateReceiverGroup(attempt);
        }
    }

    private void doCreateReceiverGroup(final int attempt) {
        if (p2p == null || p2pChannel == null) return;
        try {
            p2p.createGroup(p2pChannel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    logTiming("receiver_group_ready", "attempt=" + (attempt + 1));
                    receivePreparing = false;
                    receiving = true;
                    connected = false;
                    // Ask for the group rather than trusting a callback that some ROMs
                    // skip, so the record is advertised and the address published.
                    requestReceiverGroupInfo();
                    AemTransferService.start(AemTransferActivity.this, "Ready to receive", "Waiting for a nearby phone");
                    showBanner("Ready to receive", "This phone is visible as " + deviceName(), TONE_SUCCESS, 5000);
                    // Re-advertise after group creation to ensure TXT propagates (XOS needs this)
                    try {
                        if (localService == null) advertiseReceiver();
                        else {
                            // Keep existing advertisement, but ensure it's still valid after group
                            try { p2p.removeLocalService(p2pChannel, localService, noop()); } catch (Exception ignored) {}
                            localService = null;
                            advertiseReceiver();
                        }
                    } catch (Exception ignored) {}
                    render();
                }
                @Override public void onFailure(int reason) {
                    logTiming("receiver_group_create_failed", "attempt=" + (attempt + 1) + " reason=" + reason);
                    if (attempt < 2) {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() { createReceiverGroup(attempt + 1); }
                        }, 1200L);
                    } else {
                        receivePreparing = false;
                        receiving = false;
                        // The server may still be bound; without a group nothing can reach
                        // it, so close it rather than leave a receiver that looks ready.
                        closeServer();
                        lastGroupInfo = null;
                        groupOwnerAddress = null;
                        showBanner("Wi-Fi Direct did not start",
                                reason == WifiP2pManager.BUSY
                                        ? "Wi-Fi Direct is busy — another app or a stale group owns it. Turn Wi-Fi off and on, then try again."
                                        : "Android refused to create the group (" + reason + "). Turn Wi-Fi off and on, then try again.",
                                TONE_DANGER, 0, "Try again", new Runnable() {
                                    @Override public void run() { startReceivingFlow(); }
                                });
                        logTiming("receiver_group_create_gave_up", "reason=" + reason);
                        render();
                    }
                }
            });
        } catch (Exception error) {
            receivePreparing = false;
            receiving = false;
            showBanner("Could not start receiving", "Wi-Fi Direct is unavailable right now.", TONE_DANGER, 7000);
            render();
        }
    }

    private void advertiseReceiver() {
        if (p2p == null || p2pChannel == null || localToken == null) return;
        HashMap<String, String> record = new HashMap<>();
        record.put("role", "receiver");
        record.put("name", deviceName());
        record.put("token", localToken);
        record.put("port", String.valueOf(PORT));
        record.put("protocol", String.valueOf(PROTOCOL));
        String instance = "AEM-" + deviceName().replaceAll("[^A-Za-z0-9_-]", "-");
        if (instance.length() > 48) instance = instance.substring(0, 48);
        instance = instance + "-" + localToken.substring(0, 4);
        try {
            localService = WifiP2pDnsSdServiceInfo.newInstance(instance, "_aemtransfer._tcp", record);
            p2p.addLocalService(p2pChannel, localService, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    advertisementAttempts = 0;
                    logTiming("receiver_service_advertised", "protocol=" + PROTOCOL);
                    showBanner("Visible to other phones", "This phone is advertising as " + deviceName() + ".", TONE_SUCCESS, 4000);
                    render();
                }
                @Override public void onFailure(int reason) {
                    logTiming("receiver_service_advertisement_failed", "reason=" + reason);
                    localService = null;
                    // BUSY here usually means "the group is not ready yet", and the
                    // framework does not retry for us; a dropped advertisement is the
                    // "other phone cannot see mine" report. Retry briefly, then say so.
                    if (receiveArmed && advertisementAttempts < MAX_ADVERTISEMENT_ATTEMPTS) {
                        advertisementAttempts++;
                        ui.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (receiveArmed && localService == null) advertiseReceiver();
                            }
                        }, 1500L * advertisementAttempts);
                        return;
                    }
                    showBanner("Not visible to nearby phones",
                            "Android could not advertise this device (" + reason + "). The other phone can still connect with the five-character code.",
                            TONE_WARNING, 9000);
                }
            });
        } catch (Exception error) {
            logTiming("receiver_service_advertisement_failed", "exception=" + error.getClass().getSimpleName());
            localService = null;
        }
    }

    private void stopReceivingFlow(boolean rerender) {
        boolean wasActive = receiving || receivePreparing;
        receiving = false;
        receivePreparing = false;
        receiveArmed = false;
        connected = false;
        remoteName = null;
        localToken = null;
        remoteToken = null;
        acceptedTransferId = null;
        acceptedHost = null;
        sessionActive.set(false);
        sendingNow.set(false);
        closeServer();
        closeLanServer();
        synchronized (activeReceives) { activeReceives.clear(); }
        try { if (p2p != null && p2pChannel != null && localService != null) p2p.removeLocalService(p2pChannel, localService, noop()); } catch (Exception ignored) { }
        localService = null;
        try { if (p2p != null && p2pChannel != null) p2p.removeGroup(p2pChannel, noop()); } catch (Exception ignored) { }
        AemTransferService.stop(this);
        if (wasActive) showBanner("Receiving stopped", "This phone is no longer visible to nearby devices.", TONE_ACCENT, 4000);
        if (rerender) render();
    }

    private String randomToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private void showRenameDialog() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(deviceName());
        input.setSelectAllOnFocus(true);
        input.setTextColor(ink());
        input.setHintTextColor(muted());
        input.setBackground(rounded(sunken(), 12, sunkenBorder()));
        input.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(dp(20), dp(6), dp(20), dp(2));
        shell.addView(input, new LinearLayout.LayoutParams(MATCH, WRAP));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Transfer device name")
                .setMessage("This is the name the other phone sees. Use something recognisable.")
                .setView(shell)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        dialog.setOnShowListener(new android.content.DialogInterface.OnShowListener() {
            @Override public void onShow(android.content.DialogInterface ignored) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        String value = input.getText() == null ? "" : input.getText().toString().trim();
                        if (value.isEmpty()) value = Build.MODEL == null ? "Android phone" : Build.MODEL;
                        if (value.length() > 40) value = value.substring(0, 40).trim();
                        prefs.edit().putString("name", value).apply();
                        if (receiving) {
                            try { if (p2p != null && p2pChannel != null && localService != null) p2p.removeLocalService(p2pChannel, localService, noop()); } catch (Exception ignored) { }
                            localService = null;
                            advertiseReceiver();
                        }
                        dialog.dismiss();
                        render();
                    }
                });
            }
        });
        dialog.show();
        styleDialog(dialog);
        try {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            input.requestFocus();
        } catch (Exception ignored) { }
    }

    private String deviceName() {
        String saved = prefs == null ? null : prefs.getString("name", "");
        if (saved != null && !saved.trim().isEmpty()) return saved.trim();
        try {
            String system = Settings.Global.getString(getContentResolver(), "device_name");
            if (system != null && !system.trim().isEmpty()) return system.trim();
        } catch (Exception ignored) { }
        return Build.MODEL == null || Build.MODEL.trim().isEmpty() ? "Android phone" : Build.MODEL.trim();
    }

    // ------------------------------------------------------------------ storage

    /** The folder received files land in, created on demand. */
    private boolean wifiConnectedForLan() {
        return LanTransfer.onWifi(this) && lanReady();
    }

    private File transferDir() {
        File base = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = new File(getFilesDir(), "downloads");
        File dir = new File(base, TRANSFER_FOLDER);
        if (dir.exists() || dir.mkdirs()) return dir;
        File fallback = new File(getFilesDir(), TRANSFER_FOLDER);
        if (!fallback.exists()) fallback.mkdirs();
        return fallback;
    }

    /**
     * Copy a verified file into the public Download folder so a file manager, a gallery or any
     * other app can find it, and so the folder named on screen (SAVED_WHERE) is the truth rather
     * than a nickname for app-private storage. Best effort by design: the authoritative copy is
     * the one AEM just verified, and a refused copy must not fail a transfer that succeeded.
     *
     * Paths:
     *   Android 10+ (API 29+): MediaStore, no permission required.
     *   Android 8-9 (API 26-28): a direct write to the public Download folder, which those
     *   versions allow with WRITE_EXTERNAL_STORAGE. Without the permission this is skipped.
     *
     * Returns where it landed, or null when it could not be published.
     */
    private String publishToDownloads(File source) {
        if (source == null || !source.isFile()) return null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.content.ContentValues values = new android.content.ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, source.getName());
                values.put(MediaStore.MediaColumns.MIME_TYPE, guessMime(source.getName()));
                values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/" + TRANSFER_FOLDER);
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri target = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (target == null) return null;
                try (InputStream input = new java.io.FileInputStream(source);
                     java.io.OutputStream output = getContentResolver().openOutputStream(target)) {
                    if (output == null) throw new IOException("No stream for the published copy.");
                    byte[] buffer = new byte[256 * 1024];
                    int read;
                    while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
                }
                values.clear();
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(target, values, null, null);
                return "Downloads/" + TRANSFER_FOLDER + "/" + source.getName();
            }
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                return null;
            }
            File folder = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), TRANSFER_FOLDER);
            if (!folder.exists() && !folder.mkdirs()) return null;
            File destination = new File(folder, source.getName());
            try (InputStream input = new java.io.FileInputStream(source);
                 java.io.OutputStream output = new java.io.FileOutputStream(destination)) {
                byte[] buffer = new byte[256 * 1024];
                int read;
                while ((read = input.read(buffer)) > 0) output.write(buffer, 0, read);
            }
            return "Downloads/" + TRANSFER_FOLDER + "/" + destination.getName();
        } catch (Exception refused) {
            // Reported as a log line, never as a failed transfer: the file is already saved.
            logTiming("publish_copy_failed", "exception=" + refused.getClass().getSimpleName());
            return null;
        }
    }

    /** Best-effort MIME type for the published copy; the extension is what actually decides. */
    private String guessMime(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (lower.endsWith(".zip")) return "application/zip";
        if (lower.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    private File resumeDir() {
        File dir = new File(transferDir(), ".resume");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    /**
     * The size recorded in a `.done` marker, or -1 when there is no usable marker. A marker
     * that names a different length than the one just announced belongs to a different file
     * that happened to share a path, so it is not evidence that this one arrived.
     */
    private long readDoneSize(File marker) {
        if (marker == null || !marker.isFile()) return -1L;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return Long.parseLong(text);
        } catch (Exception unreadable) {
            return -1L;
        }
    }

    private File resumeFile(String id, int index, String suffix) {
        return new File(resumeDir(), id + "-" + index + "." + suffix);
    }

    private void collectTransferFiles(File dir, ArrayList<File> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (int index = 0; index < children.length; index++) {
            File child = children[index];
            if (child.isDirectory()) {
                if (!".resume".equals(child.getName())) collectTransferFiles(child, out);
            } else if (!child.getName().endsWith(".part") && !child.getName().endsWith(".done")) {
                out.add(child);
            }
        }
    }

    private void pruneResumeFiles() {
        File dir = new File(transferDir(), ".resume");
        File[] files = dir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 7L * 24L * 60L * 60L * 1000L;
        for (int index = 0; index < files.length; index++) {
            if (files[index].lastModified() < cutoff) files[index].delete();
        }
    }

    private String format(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double value = bytes;
        if (value < 1024d * 1024d) return String.format(Locale.US, "%.1f KB", value / 1024d);
        if (value < 1024d * 1024d * 1024d) return String.format(Locale.US, "%.1f MB", value / (1024d * 1024d));
        return String.format(Locale.US, "%.2f GB", value / (1024d * 1024d * 1024d));
    }

    private String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.US);
    }

    // ------------------------------------------------------------------ servers

    private void startServer() {
        synchronized (serverLock) {
            if (server != null && !server.isClosed()) return;
            try {
                ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(PORT));
                server = socket;
            } catch (Exception error) {
                showBanner("Could not open the receiver", linkFailureText("port_busy"), TONE_DANGER, 0,
                        "Retry", new Runnable() {
                            @Override public void run() { startServer(); }
                        });
                logTiming("receiver_server_start_failed", "port=" + PORT
                        + " exception=" + error.getClass().getSimpleName());
                return;
            }
        }
        logTiming("receiver_server_listening", "port=" + PORT);
        transferIo.execute(new Runnable() {
            @Override public void run() {
                while (!Thread.currentThread().isInterrupted()) {
                    ServerSocket current;
                    synchronized (serverLock) { current = server; }
                    if (current == null || current.isClosed()) break;
                    try {
                        final Socket socket = current.accept();
                        logTiming("receiver_socket_accepted", "armed=" + receiveArmed);
                        openSockets.add(socket);
                        transferIo.execute(new Runnable() {
                            @Override public void run() {
                                try { handleIncoming(socket); }
                                finally {
                                    openSockets.remove(socket);
                                    closeQuietly(socket);
                                }
                            }
                        });
                    } catch (Exception error) {
                        break;
                    }
                }
            }
        });
    }

    private void closeServer() {
        synchronized (serverLock) {
            try { if (server != null) server.close(); } catch (Exception ignored) { }
            server = null;
        }
        ArrayList<Socket> sockets;
        synchronized (openSockets) { sockets = new ArrayList<>(openSockets); }
        for (int index = 0; index < sockets.size(); index++) closeQuietly(sockets.get(index));
        openSockets.clear();
    }

    private void closeQuietly(Socket socket) {
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
    }

    /**
     * One dialog at a time even with several senders: two simultaneous prompts would
     * stack on top of each other and the second answer would go to the wrong socket.
     * The wait is per dialogs, not per transfer, so the acceptances still overlap.
     */
    private void closeIncomingDialog() {
        if (incomingDialog != null) {
            try { incomingDialog.dismiss(); } catch (Exception ignored) { }
            incomingDialog = null;
        }
    }

    // ------------------------------------------------------------------ sender

    private String activeSignature = null;

    private String signatureOf(List<Item> items) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            builder.append(item.path).append('\u0000').append(item.size).append('\n');
        }
        return builder.toString();
    }

    private void startSendingSelection() {
        final String host = activeHost != null ? activeHost : manualHost;
        if (host == null) {
            showBanner("Not connected", "Scan for the other phone again.", TONE_WARNING, 6000);
            return;
        }
        if (selected.isEmpty()) {
            toast("Pick something to send first");
            return;
        }
        if (!sendingNow.compareAndSet(false, true)) return;

        final ArrayList<Item> items = new ArrayList<>(selected);
        long selectedBytes = 0L;
        for (int index = 0; index < items.size(); index++) selectedBytes += items.get(index).size;
        logTiming("sender_selection_start", "item_count=" + items.size() + " total_bytes=" + selectedBytes);
        String signature = signatureOf(items);
        if (transferId == null || activeSignature == null || !activeSignature.equals(signature)) {
            transferId = UUID.randomUUID().toString();
            activeSignature = signature;
        }
        sessionActive.set(true);
        senderRole = true;
        sendAborted = false;
        // One row per file, so cancelling one file never cancels the batch and
        // each file keeps its own direction, hash and outcome.
        final ArrayList<String> attemptIds = new ArrayList<>();
        final String peerLabel = remoteName == null || remoteName.trim().isEmpty() ? "nearby phone" : remoteName;
        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            attemptIds.add(beginActivity(AemActivityStore.KIND_TRANSFER, AemActivityStore.DIRECTION_SEND, peerLabel, item.label(), item.size, ""));
        }
        transferActivityId = attemptIds.isEmpty() ? null : attemptIds.get(0);
        for (int index = 0; index < attemptIds.size(); index++) AemTransferControl.register(attemptIds.get(index), transferOwner);
        activeTransferCancel = new Runnable() {
            @Override public void run() {
                if (!sendingNow.get()) return;
                sendAborted = true;
                sessionActive.set(false);
                closeQuietly(activeSendSocket);
                activeSendSocket = null;
                activeTransferCancel = null;
                for (int index = 0; index < attemptIds.size(); index++) {
                    finishActivity(attemptIds.get(index), AemActivityStore.EVENT_CANCELLED, "Cancelled in the app", null);
                }
                showBanner("Transfer cancelled", "The link stays open so you can send again.", TONE_ACCENT, 4000);
                updateBottomBar();
            }
        };
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showTransferBanner("Connecting to the other phone", "Opening the Wi-Fi Direct connection…", 0, false);
        AemTransferService.start(this, "Sending files", "Connecting to the other phone");

        final long senderQueuedAt = SystemClock.elapsedRealtime();
        transferIo.execute(new Runnable() {
            @Override public void run() {
                logTiming("sender_worker_start", "queue_wait_ms=" + elapsedMillisSince(senderQueuedAt));
                final String error = runSend(host, items, attemptIds);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        sendingNow.set(false);
                        activeTransferCancel = null;
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        if (sendAborted) {
                            sendAborted = false;
                            for (int index = 0; index < attemptIds.size(); index++) {
                                if (!activityEndedElsewhere(attemptIds.get(index))) {
                                    finishActivity(attemptIds.get(index), AemActivityStore.EVENT_CANCELLED, "Cancelled in the app", null);
                                }
                            }
                            updateBottomBar();
                            render();
                            return;
                        }
                        if (error == null) {
                            for (int index = 0; index < attemptIds.size(); index++) {
                                if (activityEndedElsewhere(attemptIds.get(index))) continue;
                                updateActivity(attemptIds.get(index), AemActivityStore.EVENT_COMPLETED, -1L, -1L, AemActivityStore.STAGE_SAVING, "Verified on the other phone");
                                AemTransferControl.unregister(attemptIds.get(index), transferOwner);
                            }
                            for (int index = 0; index < items.size(); index++) {
                                Item item = items.get(index);
                                recordHistory("SENT", item.path, item.size, "Verified");
                            }
                            for (int index = 0; index < items.size(); index++) {
                                Item item = items.get(index);
                                selected.remove(item);
                                selectedKeys.remove(item.key);
                            }
                            transferId = null;
                            activeSignature = null;
                            updateBottomBar();
                            if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
                            else AemTransferService.stop(AemTransferActivity.this);
                            showBanner("Transfer complete",
                                    items.size() + (items.size() == 1 ? " item sent and verified." : " items sent and verified."),
                                    TONE_SUCCESS, 7000);
                            render();
                        } else {
                            for (int index = 0; index < attemptIds.size(); index++) {
                                if (activityEndedElsewhere(attemptIds.get(index))) continue;
                                finishActivity(attemptIds.get(index), AemActivityStore.EVENT_FAILED, "Interrupted", error);
                                // The attempt ended, but the screen still owns these ids: a
                                // retry reuses them. Unregistering here used to make the
                                // notification's Cancel unreachable until the screen was
                                // reopened, so a user could not stop the retry from the shade.
                            }
                            AemTransferService.stop(AemTransferActivity.this);
                            if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
                            showBanner("Transfer interrupted", error, TONE_DANGER, 0, "Retry", new Runnable() {
                                @Override public void run() { startSendingSelection(); }
                            });
                            render();
                        }
                    }
                });
            }
        });
    }

    private String runSend(String host, ArrayList<Item> items, ArrayList<String> attemptIds) {
        final long transferStartedAt = SystemClock.elapsedRealtime();
        String lastError = "The transfer stopped.";
        // A link blip is expected on XOS/HiOS and on any ROM that re-forms the group;
        // the receiver resumes from committed offsets, so those do not spend the
        // budget meant for a genuinely broken transfer.
        int attemptBudget = 3;
        int resumableBlips = 0;
        for (int attempt = 1; attempt <= attemptBudget; attempt++) {
            if (!sessionActive.get() || sendAborted) {
                logTiming("sender_transfer_cancelled", "attempt=" + attempt + " elapsed_ms=" + elapsedMillisSince(transferStartedAt));
                return "The transfer was stopped.";
            }
            long attemptStartedAt = SystemClock.elapsedRealtime();
            logTiming("sender_attempt_start", "attempt=" + attempt + " item_count=" + items.size());
            try {
                sendOnce(host, items, attemptIds, attempt);
                logTiming("sender_transfer_complete", "attempt=" + attempt + " elapsed_ms=" + elapsedMillisSince(transferStartedAt));
                return null;
            } catch (FatalTransferException error) {
                logTiming("sender_transfer_rejected", "attempt=" + attempt + " elapsed_ms=" + elapsedMillisSince(transferStartedAt));
                return describe(error);
            } catch (Exception error) {
                lastError = describe(error);
                android.util.Log.w(TIMING_TAG, "event=sender_attempt_failed attempt=" + attempt
                        + " elapsed_ms=" + elapsedMillisSince(attemptStartedAt)
                        + " stage=" + errorStage(error)
                        + " exception=" + error.getClass().getSimpleName());
                if (!sessionActive.get() || sendAborted) return "The transfer was stopped.";
                boolean blip = isResumableLinkError(error);
                if (blip && resumableBlips < MAX_RESUMABLE_BLIPS) {
                    resumableBlips++;
                    attemptBudget++;
                    logTiming("sender_resumable_retry", "blip=" + resumableBlips);
                } else if (attempt < attemptBudget) {
                    sleep(500L * attempt);
                } else {
                    break;
                }
            }
        }
        logTiming("sender_transfer_failed", "elapsed_ms=" + elapsedMillisSince(transferStartedAt));
        return lastError;
    }

    private void sendOnce(String host, ArrayList<Item> items, ArrayList<String> attemptIds, int attempt) throws Exception {
        final long attemptStartedAt = SystemClock.elapsedRealtime();
        Socket socket = new Socket();
        activeSendSocket = socket;
        openSockets.add(socket);
        try {
            postTransferStage("Connecting to the other phone", "Opening the Wi-Fi Direct connection…", 0, false);
            long connectStartedAt = SystemClock.elapsedRealtime();
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(1024 * 1024);
            int targetPort = manualPort > 0 ? manualPort : PORT;
            try {
                socket.connect(new InetSocketAddress(host, targetPort), 12_000);
            } catch (Exception error) {
                logTiming("sender_socket_connect_failed", "attempt=" + attempt
                        + " connect_ms=" + elapsedMillisSince(connectStartedAt)
                        + " exception=" + error.getClass().getSimpleName());
                throw error;
            }
            socket.setSoTimeout(120_000);
            logTiming("sender_socket_connected", "attempt=" + attempt + " connect_ms=" + elapsedMillisSince(connectStartedAt));

            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 256 * 1024));
            out.writeInt(PROTOCOL);
            out.writeUTF(transferId == null ? UUID.randomUUID().toString() : transferId);
            out.writeUTF(deviceName());
            out.writeUTF(remoteToken == null ? "" : remoteToken);
            out.writeUTF(senderToken == null ? "" : senderToken);

            long total = 0L;
            for (int index = 0; index < items.size(); index++) total += items.get(index).size;
            out.writeInt(items.size());
            out.writeLong(total);
            for (int index = 0; index < items.size(); index++) {
                Item item = items.get(index);
                byte[] name = item.path.getBytes(StandardCharsets.UTF_8);
                if (name.length == 0 || name.length > 16000) throw new IOException("A file name is too long to send.");
                out.writeInt(name.length);
                out.write(name);
                out.writeLong(item.size);
            }
            out.flush();

            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 128 * 1024));
            postTransferStage("Waiting for receiver approval", "Confirm the incoming request on the other phone.", 0, false);
            long decisionStartedAt = SystemClock.elapsedRealtime();
            int accepted = in.readInt();
            logTiming("sender_receiver_decision", "attempt=" + attempt + " accepted=" + (accepted == 1)
                    + " wait_ms=" + elapsedMillisSince(decisionStartedAt));
            if (accepted != 1) throw new FatalTransferException("The other phone declined this transfer.");

            long resumeSetupStartedAt = SystemClock.elapsedRealtime();
            long[] offsets = new long[items.size()];
            long done = 0L;
            for (int index = 0; index < items.size(); index++) {
                offsets[index] = in.readLong();
                if (offsets[index] < 0 || offsets[index] > items.get(index).size) {
                    throw new IOException("The other phone reported an invalid resume point.");
                }
                done += offsets[index];
            }
            logTiming("sender_resume_offsets_ready", "attempt=" + attempt + " resume_setup_ms="
                    + elapsedMillisSince(resumeSetupStartedAt) + " resumed_bytes=" + done);

            long payloadBytes = 0L;
            for (int index = 0; index < items.size(); index++) {
                payloadBytes += Math.max(0L, items.get(index).size - offsets[index]);
            }
            long payloadStartedAt = SystemClock.elapsedRealtime();
            SpeedMeter meter = new SpeedMeter();
            byte[] buffer = new byte[512 * 1024];
            long paintedAt = 0L;

            for (int index = 0; index < items.size(); index++) {
                Item item = items.get(index);
                long offset = offsets[index];
                // Deliberately `>=`: protocol 6's receiver creates a zero-byte file from the
                // manifest and never reads a digest for it, so sending an empty body here would
                // leave 32 unread bytes on the wire and desync every file after it. The LAN
                // path, which has no such branch, uses a size+1 sentinel instead.
                if (offset >= item.size) continue;

                long itemStartedAt = SystemClock.elapsedRealtime();
                InputStream input = openItem(item);
                if (input == null) throw new IOException("Cannot read " + item.label() + ".");
                try {
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    long remaining = offset;
                    while (remaining > 0) {
                        int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (read < 0) throw new EOFException("The source file changed while sending.");
                        digest.update(buffer, 0, read);
                        remaining -= read;
                    }
                    long left = item.size - offset;
                    while (left > 0) {
                        if (!sessionActive.get()) throw new IOException("The transfer was stopped.");
                        // A cancel written by the notification is authoritative even
                        // if the banner-driven flag has not been read yet.
                        if (index < attemptIds.size() && activityStore().isTerminal(attemptIds.get(index))) {
                            AemActivityStore.Row row = activityStore().get(attemptIds.get(index));
                            if (row != null && AemActivityStore.STATE_CANCELLED.equals(row.state)) {
                                sendAborted = true;
                                throw new IOException("The transfer was cancelled.");
                            }
                        }
                        int read = input.read(buffer, 0, (int) Math.min(buffer.length, left));
                        if (read < 0) throw new EOFException("The source file changed while sending.");
                        out.write(buffer, 0, read);
                        digest.update(buffer, 0, read);
                        left -= read;
                        done += read;
                        long now = System.currentTimeMillis();
                        if (now - paintedAt > 150L) {
                            paintedAt = now;
                            final String detail = percent(done, total) + "% · " + meter.update(done) + " · " + item.label();
                            final int value = percent(done, total);
                            // The store decides whether progress still applies: a
                            // row cancelled from the shade stays cancelled.
                            updateActivity(index < attemptIds.size() ? attemptIds.get(index) : null,
                                    AemActivityStore.EVENT_PROGRESS, done, total,
                                    AemActivityStore.STAGE_TRANSFERRING, percent(done, total) + "% · " + meter.update(done));
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    showTransferBanner("Sending " + (items.size() == 1 ? "1 item" : items.size() + " items"), detail, value, true);
                                }
                            });
                        }
                    }
                    out.write(digest.digest());
                    out.flush();
                    logTiming("sender_item_payload_flushed", "attempt=" + attempt + " item_index=" + index
                            + " payload_bytes=" + (item.size - offset) + " elapsed_ms=" + elapsedMillisSince(itemStartedAt));
                } finally {
                    try { input.close(); } catch (Exception ignored) { }
                }
            }

            long payloadFinishedAt = SystemClock.elapsedRealtime();
            logTiming("sender_payload_complete", "attempt=" + attempt + " payload_bytes=" + payloadBytes
                    + " payload_ms=" + (payloadFinishedAt - payloadStartedAt));
            postTransferStage("Verifying received files", "The other phone is checking and saving the transferred bytes…", 100, true);
            long finalResponseStartedAt = SystemClock.elapsedRealtime();
            int result = in.readInt();
            logTiming("sender_final_ack", "attempt=" + attempt + " accepted=" + (result == 1)
                    + " wait_ms=" + elapsedMillisSince(finalResponseStartedAt)
                    + " total_ms=" + elapsedMillisSince(attemptStartedAt));
            if (result != 1) throw new IOException("The other phone could not verify the files.");
        } finally {
            if (activeSendSocket == socket) activeSendSocket = null;
            openSockets.remove(socket);
            closeQuietly(socket);
        }
    }

    private InputStream openItem(Item item) throws IOException {
        if (item.uri != null) return getContentResolver().openInputStream(item.uri);
        if (item.file != null) return new BufferedInputStream(new FileInputStream(item.file), 512 * 1024);
        return null;
    }

    // ------------------------------------------------------------------ receiver

    /** How many phones may send to this one at the same time. */
    private static final int MAX_INBOUND_SENDERS = 4;

    /**
     * A counting slot, not a boolean. The old single `incomingBusy` flag refused a
     * second sender outright; a phone that is the group owner can serve several, and
     * refusing one is a failure the user cannot do anything about.
     */
    private boolean acquireInboundSlot() {
        // `get() >= max` followed by `incrementAndGet()` is a check-then-act. It is safe today
        // only because the surrounding block makes it atomic, which means the AtomicInteger
        // was doing nothing; compare-and-set states the invariant directly and the monitor
        // disappears. Same reason for the guarded decrement below.
        for (;;) {
            int held = inboundSenders.get();
            if (held >= MAX_INBOUND_SENDERS) return false;
            if (inboundSenders.compareAndSet(held, held + 1)) return true;
        }
    }

    private void releaseInboundSlot() {
        for (;;) {
            int held = inboundSenders.get();
            if (held <= 0) return;
            if (inboundSenders.compareAndSet(held, held - 1)) return;
        }
    }

    /** True when no phone is currently sending, used by the idle-state UI. */
    private boolean noInboundSender() {
        return inboundSenders.get() == 0;
    }

    private void handleIncoming(Socket socket) {
        boolean completed = false;
        // Declared outside the try: the failure path reports on the same rows, and a
        // local declared inside the try is invisible to the catch that follows it.
        final ArrayList<String> receiveIds = new ArrayList<>();
        ArrayList<Header> headers = new ArrayList<>();
        String id = null;
        String host = null;
        long total = 0L;
        boolean locked = false;
        String stage = "connection_setup";
        final ActiveReceive active = new ActiveReceive();
        try {
            logTiming("receiver_handshake_started", "armed=" + receiveArmed);
            host = socket.getInetAddress() == null ? "nearby phone" : socket.getInetAddress().getHostAddress();
            if (!receiveArmed) throw new IOException("This phone is not receiving.");
            // A ROM may hand the group to the sending phone. That is a role difference,
            // not a reason to refuse bytes: the sender was able to reach this server,
            // so accept it and say so in the log instead of failing one pair of phones.
            boolean thisPhoneOwnsGroup = false;
            WifiP2pInfo info = lastGroupInfo;
            if (info != null && info.groupFormed) thisPhoneOwnsGroup = info.isGroupOwner;
            if (!thisPhoneOwnsGroup) logTiming("receiver_accepted_as_client", "sender_is_owner=true");
            // More than one phone may send at once (Xender allows four). Each inbound
            // sender gets its own slot and its own row; the only shared state is the
            // list of active receives, which is already synchronised.
            if (!acquireInboundSlot()) {
                throw new IOException("Too many phones are already sending (" + MAX_INBOUND_SENDERS + "). Wait for one to finish.");
            }
            locked = true;

            socket.setTcpNoDelay(true);
            socket.setReceiveBufferSize(1024 * 1024);
            socket.setSoTimeout(120_000);
            // A receive can take minutes on a slow link; letting the screen sleep is the
            // documented way to lose a transfer on aggressive ROMs. Hold it awake for
            // the duration of the receive and release it when the socket closes.
            runOnUiThread(new Runnable() {
                @Override public void run() { getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }
            });

            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 256 * 1024));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 128 * 1024));

            stage = "protocol";
            int protocol = in.readInt();
            if (protocol != PROTOCOL) {
                logTiming("receiver_protocol_mismatch", "received=" + protocol + " expected=" + PROTOCOL);
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Different AEM version", "Update AEM on the other phone, then try again.", TONE_WARNING, 0);
                    }
                });
                return;
            }

            stage = "identity";
            id = in.readUTF();
            if (id == null || !id.matches("[A-Za-z0-9-]{8,64}")) throw new IOException("Invalid transfer identifier.");
            String senderName = in.readUTF();
            if (senderName == null || senderName.trim().isEmpty()) senderName = "A nearby phone";
            if (senderName.length() > 64) senderName = senderName.substring(0, 64);
            String token = in.readUTF();
            String peerToken = in.readUTF();
            if (localToken == null || token == null || !MessageDigest.isEqual(
                    localToken.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
                throw new IOException("The handshake did not match this phone.");
            }
            if (peerToken == null || peerToken.trim().isEmpty()) throw new IOException("The other phone did not identify itself.");
            logTiming("receiver_handshake_validated", "protocol=" + protocol);
            stage = "manifest";
            remoteToken = peerToken;
            remoteName = senderName.trim();
            final String senderLabel = remoteName;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (receiving && receiveMode) render();
                }
            });

            int count = in.readInt();
            if (count < 1 || count > MAX_ITEMS) throw new IOException("Invalid item count.");
            total = in.readLong();
            if (total < 0 || total > MAX_TOTAL_BYTES) throw new IOException("The transfer is too large.");

            long declared = 0L;
            for (int index = 0; index < count; index++) {
                int nameLength = in.readInt();
                if (nameLength < 1 || nameLength > 16000) throw new IOException("Invalid file name.");
                byte[] nameBytes = new byte[nameLength];
                in.readFully(nameBytes);
                String path = safePath(new String(nameBytes, StandardCharsets.UTF_8));
                long size = in.readLong();
                if (size < 0 || size > MAX_ITEM_BYTES) throw new IOException("Invalid file size.");
                declared += size;
                if (declared > MAX_TOTAL_BYTES) throw new IOException("The transfer is too large.");
                headers.add(new Header(path, size));
            }
            if (declared != total) total = declared;
            final String summary = count + (count == 1 ? " item" : " items") + " · " + format(total);

            final String signature = signatureOfHeaders(headers);
            String completedId = prefs.getString("completed_id", "");
            String completedSignature = prefs.getString("completed_signature", "");
            boolean replay = id.equals(completedId) && signature.equals(completedSignature);

            final String localId = id;
            stage = "approval";
            // Same preflight as the LAN path: a replay is already on disk, so only a fresh
            // transfer needs the room.
            final String space = replay ? "" : LanTransfer.spaceProblem(transferDir(), total);
            if (!space.isEmpty()) {
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                logTiming("receiver_no_space", "needed=" + total);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Not enough space", space, TONE_DANGER, 9000);
                    }
                });
                return;
            }
            boolean accepted = replay || confirmIncoming(senderLabel, count, total, host, localId);
            if (!accepted) {
                try { out.writeInt(0); out.flush(); } catch (Exception ignored) { }
                final String declinedBy = senderLabel;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Transfer declined", declinedBy + " was not accepted.", TONE_WARNING, 5000);
                    }
                });
                recordHistory("DECLINED", senderLabel, total, "Declined on this phone");
                for (int index = 0; index < headers.size(); index++) {
                    String declinedId = beginActivity(AemActivityStore.KIND_TRANSFER, AemActivityStore.DIRECTION_RECEIVE,
                            senderLabel, baseName(headers.get(index).path), headers.get(index).size, "");
                    AemActivityStore.Row row = activityStore().get(declinedId);
                    if (row != null) finishActivity(declinedId, AemActivityStore.EVENT_DECLINED, "Declined on this phone", null);
                }
                return;
            }

            stage = "payload";
            logTiming("receiver_transfer_accepted", "item_count=" + count + " total_bytes=" + total);
            connected = true;
            out.writeInt(1);
            File destination = transferDir();
            // Start one receiving row per incoming file, named after the sender so
            // the shade says "Receiving from <phone>" and "from" is never guessed.
            for (int index = 0; index < count; index++) {
                Header header = headers.get(index);
                receiveIds.add(beginActivity(AemActivityStore.KIND_TRANSFER, AemActivityStore.DIRECTION_RECEIVE,
                        senderLabel, baseName(header.path), header.size, ""));
            }
            receiveActivityId = receiveIds.isEmpty() ? null : receiveIds.get(0);
            for (int index = 0; index < receiveIds.size(); index++) AemTransferControl.register(receiveIds.get(index), transferOwner);
            long[] offsets = new long[count];
            for (int index = 0; index < count; index++) {
                if (replay) {
                    offsets[index] = headers.get(index).size;
                    continue;
                }
                File done = resumeFile(id, index, "done");
                if (done.exists()) {
                    offsets[index] = headers.get(index).size;
                    continue;
                }
                File part = resumeFile(id, index, "part");
                long length = part.exists() ? part.length() : 0L;
                if (length > headers.get(index).size) {
                    part.delete();
                    length = 0L;
                }
                offsets[index] = length;
            }
            for (int index = 0; index < count; index++) out.writeLong(offsets[index]);
            out.flush();

            if (replay) {
                out.writeInt(1);
                out.flush();
                completed = true;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        showBanner("Already received", "This transfer was completed earlier — nothing was duplicated.", TONE_SUCCESS, 6000);
                    }
                });
                return;
            }

            long doneBytes = 0L;
            for (int index = 0; index < count; index++) doneBytes += offsets[index];
            long receivedPayloadBytes = 0L;
            final long receivePayloadStartedAt = SystemClock.elapsedRealtime();
            final SpeedMeter meter = new SpeedMeter();
            byte[] buffer = new byte[512 * 1024];
            long paintedAt = 0L;
            active.sender = senderLabel;
            active.total = total;
            active.done = doneBytes;
            active.count = count;
            active.startedAt = System.currentTimeMillis();
            active.completed = false;
            synchronized (activeReceives) { activeReceives.clear(); activeReceives.add(active); }
            // Pre-populate Downloads banner if user already on that tab
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if ("Downloads".equals(section)) render();
                }
            });

            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!receiving) return;
                    showBanner("Receiving from " + senderLabel, summary + " · keep this screen open", TONE_ACCENT, 0);
                    AemTransferService.start(AemTransferActivity.this, "Receiving files", senderLabel + " · " + summary);
                }
            });

            for (int index = 0; index < count; index++) {
                if (!receiveArmed) throw new IOException("Receiving was stopped.");
                if (index < receiveIds.size()) {
                    AemActivityStore.Row row = activityStore().get(receiveIds.get(index));
                    if (row != null && AemActivityStore.STATE_CANCELLED.equals(row.state)) {
                        throw new IOException("Receiving was cancelled.");
                    }
                }
                Header header = headers.get(index);
                long offset = offsets[index];
                if (header.size == 0L && !resumeFile(id, index, "done").exists()) {
                    File emptyTarget = unique(new File(destination, header.path));
                    File emptyParent = emptyTarget.getParentFile();
                    if (emptyParent != null && !emptyParent.exists() && !emptyParent.mkdirs()) {
                        throw new IOException("Cannot create the destination folder.");
                    }
                    if (!emptyTarget.createNewFile() && !emptyTarget.exists()) {
                        throw new IOException("Cannot create " + baseName(header.path) + ".");
                    }
                    resumeFile(id, index, "done").createNewFile();
                    // An empty file still has to be findable; the publish copy is what makes
                    // "saved to Downloads/AEM Transfer" true for it too.
                    publishToDownloads(emptyTarget);
                    recordHistory("RECEIVED", emptyTarget.getName(), 0L, "Verified");
                    if (index < receiveIds.size()) updateActivity(receiveIds.get(index), AemActivityStore.EVENT_COMPLETED, 0L, 0L, AemActivityStore.STAGE_SAVING, "Saved to " + SAVED_WHERE);
                    continue;
                }
                // Mirrors the sender above: `>=` keeps zero-byte files on the manifest
                // branch that created them, instead of waiting on a digest nobody sends.
                if (offset >= header.size) continue;
                File part = resumeFile(id, index, "part");
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                // Resume only needs a disk read for the already-present prefix. Hash new bytes
                // as they arrive so the receiver does not reread the entire APK after writing it.
                if (offset > 0L) {
                    long prefixLeft = offset;
                    try (InputStream prefix = new BufferedInputStream(new FileInputStream(part), 256 * 1024)) {
                        while (prefixLeft > 0L) {
                            int read = prefix.read(buffer, 0, (int) Math.min(buffer.length, prefixLeft));
                            if (read < 0) throw new EOFException("The saved partial file is shorter than its resume point.");
                            if (read == 0) continue;
                            digest.update(buffer, 0, read);
                            prefixLeft -= read;
                        }
                    }
                }
                try (OutputStream fileOut = new BufferedOutputStream(new FileOutputStream(part, true), 256 * 1024)) {
                    long left = header.size - offset;
                    while (left > 0) {
                        int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                        if (read < 0) throw new EOFException("The connection ended early.");
                        fileOut.write(buffer, 0, read);
                        digest.update(buffer, 0, read);
                        left -= read;
                        receivedPayloadBytes += read;
                        doneBytes += read;
                        active.done = doneBytes;
                        long now = System.currentTimeMillis();
                        if (now - paintedAt > 150L) {
                            paintedAt = now;
                            final long doneSnapshot = doneBytes;
                            final long totalSnapshot = total;
                            final String detail = percent(doneSnapshot, totalSnapshot) + "% · " + meter.update(doneSnapshot) + " · " + baseName(header.path);
                            final int value = percent(doneSnapshot, totalSnapshot);
                            updateActivity(index < receiveIds.size() ? receiveIds.get(index) : null,
                                    AemActivityStore.EVENT_PROGRESS, doneSnapshot, totalSnapshot,
                                    AemActivityStore.STAGE_TRANSFERRING, percent(doneSnapshot, totalSnapshot) + "% · " + meter.update(doneSnapshot));
                            runOnUiThread(new Runnable() {
                                @Override public void run() {
                                    showTransferBanner("Receiving from " + senderLabel, detail, value, true);
                                    if (active.pctView != null && active.pctView.getParent() != null) {
                                        active.pctView.setText(totalSnapshot > 0 ? value + "%" : "…");
                                    }
                                    if (active.progressBar != null && active.progressBar.getParent() != null) {
                                        active.progressBar.setProgress(value);
                                    }
                                    if (active.detailView != null && active.detailView.getParent() != null) {
                                        active.detailView.setText(active.count + (active.count == 1 ? " file" : " files") + " · " + format(doneSnapshot) + " / " + format(totalSnapshot));
                                    }
                                }
                            });
                        }
                    }
                }

                long finalizeStartedAt = SystemClock.elapsedRealtime();
                byte[] expected = new byte[32];
                in.readFully(expected);
                byte[] actual = digest.digest();
                if (!Arrays.equals(expected, actual)) {
                    part.delete();
                    throw new IOException("The integrity check failed for " + baseName(header.path) + ".");
                }

                File target = unique(new File(destination, header.path));
                File parent = target.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create the destination folder.");
                if (!part.renameTo(target)) {
                    copyFile(part, target);
                    part.delete();
                }
                File done = resumeFile(id, index, "done");
                if (!done.createNewFile() && !done.exists()) throw new IOException("Cannot store resume state.");
                // The verified copy is the authority; this adds a copy a file manager can see.
                final String published = publishToDownloads(target);
                recordHistory("RECEIVED", target.getName(), target.length(),
                        published == null ? "Verified" : "Saved to " + SAVED_WHERE);
                if (index < receiveIds.size() && !activityEndedElsewhere(receiveIds.get(index))) {
                    updateActivity(receiveIds.get(index), AemActivityStore.EVENT_COMPLETED, target.length(), target.length(),
                            AemActivityStore.STAGE_SAVING, "Saved to " + SAVED_WHERE);
                }
                logTiming("receiver_file_saved", "item_index=" + index + " bytes=" + header.size
                        + " finalize_ms=" + elapsedMillisSince(finalizeStartedAt));
            }

            logTiming("receiver_transfer_verified", "item_count=" + count + " received_payload_bytes="
                    + receivedPayloadBytes + " receive_and_save_ms=" + elapsedMillisSince(receivePayloadStartedAt));
            out.writeInt(1);
            out.flush();

            prefs.edit()
                    .putString("completed_id", id)
                    .putString("completed_signature", signature)
                    .apply();
            for (int index = 0; index < count; index++) {
                resumeFile(id, index, "part").delete();
                resumeFile(id, index, "done").delete();
            }
            completed = true;
            acceptedTransferId = id;
            acceptedHost = host;
            active.completed = true;
            synchronized (activeReceives) { activeReceives.remove(active); }

            final int doneCount = count;
            final long totalBytes = total;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    connected = true;
                    showBanner("Transfer complete",
                            doneCount + (doneCount == 1 ? " item" : " items") + " · " + format(totalBytes) + " saved to Downloads",
                            TONE_SUCCESS, 8000, "Downloads", new Runnable() {
                                @Override public void run() {
                                    section = "Downloads";
                                    render();
                                }
                            });
                    AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
                    render();
                }
            });
        } catch (Exception error) {
            logTiming("receiver_connection_failed", "stage=" + stage
                    + " exception=" + error.getClass().getSimpleName());
            final String message = describe(error);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    showBanner("Incoming transfer stopped", message, TONE_DANGER, 8000);
                    if (receiving) AemTransferService.update("Ready to receive", "Waiting for a nearby phone");
                    if ("Transfer".equals(section)) render();
                }
            });
            if (!completed && !headers.isEmpty()) {
                Header first = headers.get(0);
                recordHistory("FAILED", first.path, total,
                        "Interrupted · partial data kept for resume");
                for (int index = 0; index < receiveIds.size(); index++) {
                    if (activityEndedElsewhere(receiveIds.get(index))) continue;
                    finishActivity(receiveIds.get(index), AemActivityStore.EVENT_FAILED,
                            "Interrupted · partial data kept for resume", message);
                }
            }
        } finally {
            if (locked) releaseInboundSlot();
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (!sendingNow.get()) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
            closeIncomingDialog();
            if (!completed) {
                synchronized (activeReceives) { activeReceives.remove(active); }
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if ("Downloads".equals(section)) render();
                    }
                });
            }
            if (!completed && receiving) {
                // The link stays alive; a retry from the sender can resume from the receiver's offsets.
                runOnUiThread(new Runnable() {
                    @Override public void run() { updateBottomBar(); }
                });
            }
        }
    }

    private boolean confirmIncoming(final String from, final int count, final long total,
                                    final String host, final String id) {
        if (id.equals(acceptedTransferId) && acceptedHost != null && acceptedHost.equals(host)) return true;

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean accepted = new AtomicBoolean(false);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (isFinishing() || isDestroyed()) {
                    latch.countDown();
                    return;
                }
                closeIncomingDialog();
                AlertDialog dialog = new AlertDialog.Builder(AemTransferActivity.this)
                        .setTitle("Incoming transfer")
                        .setMessage(from + " wants to send " + count + (count == 1 ? " item" : " items")
                                + " · " + format(total) + ".\n\nAccept only if you know this phone.")
                        .setPositiveButton("Accept", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface ignored, int which) {
                                accepted.set(true);
                                acceptedTransferId = id;
                                acceptedHost = host;
                                latch.countDown();
                            }
                        })
                        .setNegativeButton("Decline", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface ignored, int which) {
                                latch.countDown();
                            }
                        })
                        .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                            @Override public void onCancel(android.content.DialogInterface ignored) {
                                latch.countDown();
                            }
                        })
                        .create();
                dialog.setCanceledOnTouchOutside(false);
                incomingDialog = dialog;
                try {
                    dialog.show();
                    styleDialog(dialog);
                } catch (Exception error) {
                    incomingDialog = null;
                    latch.countDown();
                }
            }
        });

        boolean answered = false;
        try { answered = latch.await(60, TimeUnit.SECONDS); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        if (!answered) {
            runOnUiThread(new Runnable() {
                @Override public void run() { closeIncomingDialog(); }
            });
        }
        return accepted.get();
    }

    private String signatureOfHeaders(ArrayList<Header> headers) {
        StringBuilder builder = new StringBuilder();
        for (int index = 0; index < headers.size(); index++) {
            builder.append(headers.get(index).path).append('\u0000').append(headers.get(index).size).append('\n');
        }
        return builder.toString();
    }

    private String safePath(String raw) {
        String value = raw == null ? "" : raw.replace('\\', '/');
        StringBuilder out = new StringBuilder();
        String[] parts = value.split("/");
        for (int index = 0; index < parts.length; index++) {
            String part = parts[index].replaceAll("[\\x00-\\x1F]", "").replaceAll("[\\\\:*?\"<>|]", "_").trim();
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) continue;
            if (part.length() > 120) part = part.substring(0, 120);
            if (out.length() > 0) out.append('/');
            out.append(part);
        }
        return out.length() == 0 ? "AEM-file" : out.toString();
    }

    private String baseName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private File unique(File file) {
        if (!file.exists()) return file;
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int index = 1;
        File candidate;
        do {
            candidate = new File(file.getParentFile(), base + " (" + (index++) + ")" + extension);
        } while (candidate.exists());
        return candidate;
    }

    private void copyFile(File source, File target) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(source), 256 * 1024);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 256 * 1024)) {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) if (read > 0) out.write(buffer, 0, read);
        }
    }

    private int percent(long done, long total) {
        if (total <= 0L) return 0;
        return (int) Math.max(0L, Math.min(100L, done * 100L / total));
    }

    private String describe(Exception error) {
        String message = error == null ? null : error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return linkFailureText(errorStage(error));
        }
        // A bare socket message ("Connection reset") tells the user nothing and read
        // like a hardware fault. Name the stage and the next action instead; the
        // exception type is already in the timing log for a bug report.
        String lower = message.toLowerCase(Locale.US);
        if (lower.contains("connection reset") || lower.contains("broken pipe")
                || lower.contains("econnreset") || lower.contains("connection aborted")) {
            return linkFailureText("timeout");
        }
        if (lower.contains("econnrefused") || lower.contains("connection refused")) {
            return linkFailureText("refused");
        }
        if (lower.contains("eaddrnotavail") || lower.contains("enotsup") || lower.contains("ehostunreach")) {
            return linkFailureText("no_group");
        }
        return message;
    }

    /** One sentence per failure stage: what happened and what to do next. */
    private String linkFailureText(String stage) {
        if ("refused".equals(stage)) return "The other phone is not accepting transfers. Open AEM → Receive on it, then retry.";
        if ("timeout".equals(stage)) return "The link exists but the other phone stopped answering. Keep both screens on, then retry.";
        if ("no_group".equals(stage)) return "The Wi-Fi Direct link dropped. Scan again to rebuild it; received files are not re-sent.";
        if ("port_busy".equals(stage)) return "Another app is using AEM's transfer port. Close other transfer apps, then retry.";
        if ("storage".equals(stage)) return "The receiving phone could not save the file. Free some space there, then retry.";
        if ("declined".equals(stage)) return "The other phone declined this transfer.";
        return "The transfer stopped. Tap Retry; the other phone continues from where it stopped.";
    }

    private void sleep(long millis) {
        try { Thread.sleep(millis); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); }
    }

    // ------------------------------------------------------------------ selection

    private void showSelectionDialog() {
        if (selected.isEmpty()) {
            toast("Nothing is selected yet");
            return;
        }
        final LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(18), dp(6), dp(18), dp(4));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(rows, new ScrollView.LayoutParams(MATCH, WRAP));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Selected items")
                .setView(scroll)
                .setPositiveButton("Done", null)
                .setNegativeButton("Clear all", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface ignored, int which) { clearSelection(); }
                })
                .create();
        fillSelectionRows(rows, dialog);
        dialog.show();
        styleDialog(dialog);
    }

    private void fillSelectionRows(final LinearLayout rows, final AlertDialog dialog) {
        rows.removeAllViews();
        ArrayList<Item> snapshot = new ArrayList<>(selected);
        for (int index = 0; index < snapshot.size(); index++) {
            final Item item = snapshot.get(index);
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = text(item.label(), 13f, ink());
            name.setTypeface(bold());
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(name);
            TextView meta = text(format(item.size) + (item.path.contains("/") ? " · " + item.path : ""), 10f, muted());
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            texts.addView(meta);
            row.addView(texts, new LinearLayout.LayoutParams(0, WRAP, 1f));

            TextView remove = text("×", 20f, secondary());
            remove.setGravity(Gravity.CENTER);
            remove.setBackground(rounded(sunken(), 14));
            remove.setClickable(true);
            remove.setFocusable(true);
            row.addView(remove, new LinearLayout.LayoutParams(dp(30), dp(30)));
            remove.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    removeItem(item);
                    updateBottomBar();
                    if (selected.isEmpty()) {
                        dialog.dismiss();
                        toast("Selection cleared");
                    } else {
                        fillSelectionRows(rows, dialog);
                    }
                }
            });

            rows.addView(row, new LinearLayout.LayoutParams(MATCH, WRAP));
            if (index < snapshot.size() - 1) rows.addView(divider());
        }
    }

    private void pickFiles() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_FILES);
        } catch (Exception error) {
            toast("No file picker is available on this phone");
        }
    }

    private void pickFolder() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_FOLDER);
        } catch (Exception error) {
            toast("No folder picker is available on this phone");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_FILES) {
            final ArrayList<Uri> picked = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int index = 0; index < clip.getItemCount(); index++) {
                    Uri uri = clip.getItemAt(index).getUri();
                    if (uri != null) picked.add(uri);
                }
            } else if (data.getData() != null) {
                picked.add(data.getData());
            }
            if (picked.isEmpty()) return;
            showBanner("Adding files", picked.size() + (picked.size() == 1 ? " file" : " files"), TONE_ACCENT, 0);
            io.execute(new Runnable() {
                @Override public void run() {
                    int added = 0;
                    for (int index = 0; index < picked.size(); index++) {
                        Item item = materializeUri(picked.get(index));
                        if (item != null) {
                            addItem(item);
                            added++;
                        }
                    }
                    final int count = added;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            hideBanner();
                            if (count == 0) toast("Those files could not be read");
                            else toast(count + (count == 1 ? " file added" : " files added"));
                            if ("Files".equals(category)) render();
                            updateBottomBar();
                        }
                    });
                }
            });
        } else if (requestCode == REQ_FOLDER) {
            final Uri tree = data.getData();
            if (tree == null) return;
            try { getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
            catch (Exception ignored) { }
            showBanner("Adding folder", "Reading the folder structure…", TONE_ACCENT, 0);
            io.execute(new Runnable() {
                @Override public void run() {
                    final ArrayList<Item> found = new ArrayList<>();
                    addTree(tree, "", found);
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            hideBanner();
                            for (int index = 0; index < found.size(); index++) addItem(found.get(index));
                            toast(found.isEmpty() ? "The folder is empty" : found.size() + (found.size() == 1 ? " file added" : " files added"));
                            updateBottomBar();
                        }
                    });
                }
            });
        }
    }

    private Item materializeUri(Uri uri) {
        try {
            String name = displayName(uri);
            long size = sizeOf(uri);
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            if (size < 0L) {
                // Providers may not expose a size. Stage a copy so the wire protocol has exact lengths.
                File dir = new File(getCacheDir(), "aem-picked");
                if (!dir.exists() && !dir.mkdirs()) return null;
                File staged = new File(dir, UUID.randomUUID().toString().replace("-", "") + "-" + safePath(name));
                InputStream input = getContentResolver().openInputStream(uri);
                if (input == null) return null;
                try (InputStream in = new BufferedInputStream(input, 256 * 1024);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(staged), 256 * 1024)) {
                    byte[] buffer = new byte[256 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) if (read > 0) out.write(buffer, 0, read);
                }
                if (!staged.isFile()) return null;
                return Item.fromFile(staged, name);
            }
            return Item.fromUri(uri, name, size);
        } catch (Exception error) {
            return null;
        }
    }

    private void addTree(Uri tree, String relative, ArrayList<Item> out) {
        Cursor cursor = null;
        try {
            String documentId = DocumentsContract.getTreeDocumentId(tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId);
            String[] projection = {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
            };
            cursor = getContentResolver().query(children, projection, null, null, null);
            if (cursor == null) return;
            int idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            int mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE);
            int sizeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE);
            while (cursor.moveToNext() && out.size() < MAX_ITEMS) {
                String document = cursor.getString(idColumn);
                String name = cursor.getString(nameColumn);
                String mime = cursor.getString(mimeColumn);
                Uri child = DocumentsContract.buildDocumentUriUsingTree(tree, document);
                String path = relative.isEmpty() ? name : relative + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    addTree(child, path, out);
                } else {
                    long size = cursor.isNull(sizeColumn) ? sizeOf(child) : cursor.getLong(sizeColumn);
                    if (size < 0L) {
                        Item staged = materializeUri(child);
                        if (staged != null) out.add(retarget(staged, path));
                    } else {
                        out.add(Item.fromUri(child, path, size));
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private Item retarget(Item staged, String path) {
        if (staged.file != null) return Item.fromFile(staged.file, path);
        return Item.fromUri(staged.uri, path, staged.size);
    }

    private String displayName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) return name;
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        String last = uri.getLastPathSegment();
        return last == null || last.trim().isEmpty() ? "AEM-file" : last;
    }

    private long sizeOf(Uri uri) {
        long value = -1L;
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                value = cursor.getLong(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        try (android.content.res.AssetFileDescriptor descriptor = getContentResolver().openAssetFileDescriptor(uri, "r")) {
            long length = descriptor == null ? -1L : descriptor.getLength();
            if (length > 0L) return length;
            if (length == 0L && value < 0L) return 0L;
        } catch (Exception ignored) { }
        return value;
    }

    // ------------------------------------------------------------------ files

    private String mimeFor(File file) {
        String extension = extensionOf(file.getName());
        if ("apks".equals(extension) || "xapk".equals(extension) || "apkm".equals(extension)) {
            return "application/vnd.android.package-archive";
        }
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        return mime == null ? "*/*" : mime;
    }

    private Uri uriFor(File file) {
        try {
            return FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
        } catch (Exception error) {
            return null;
        }
    }

    private void openTransferredFile(File file) {
        Uri uri = uriFor(file);
        if (uri == null) {
            toast("Cannot open " + file.getName() + " from this location");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, mimeFor(file));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(intent); }
        catch (Exception error) { toast("No app can open " + file.getName()); }
    }

    private void shareTransferredFile(File file) {
        Uri uri = uriFor(file);
        if (uri == null) {
            toast("Cannot share " + file.getName() + " from this location");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(mimeFor(file));
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(Intent.createChooser(intent, "Share " + file.getName())); }
        catch (Exception error) { toast("No app can share this file"); }
    }

    private void confirmDelete(final File file) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Delete file?")
                .setMessage(file.getName() + " will be removed from this phone. This cannot be undone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface ignored, int which) {
                        if (file.delete()) {
                            recordHistory("DELETED", file.getName(), 0L, "Removed");
                            toast("Deleted " + file.getName());
                            render();
                        } else {
                            toast("Could not delete " + file.getName());
                        }
                    }
                })
                .create();
        showDialog(dialog);
    }

    // ---- package installation ---------------------------------------------

    private boolean isPackageFile(File file) {
        String extension = extensionOf(file.getName());
        if ("apk".equals(extension) || "apks".equals(extension) || "xapk".equals(extension) || "apkm".equals(extension)) {
            return true;
        }
        return "zip".equals(extension) && archiveHasApk(file);
    }

    private boolean archiveHasApk(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().toLowerCase(Locale.US).endsWith(".apk")) return true;
            }
        } catch (Exception ignored) {
        } finally {
            try { if (zip != null) zip.close(); } catch (Exception ignored) { }
        }
        return false;
    }

    private String installedPackageFor(File file) {
        if (!"apk".equals(extensionOf(file.getName()))) return null;
        try {
            PackageInfo info = getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), PackageManager.GET_META_DATA);
            return info == null ? null : info.packageName;
        } catch (Exception error) {
            return null;
        }
    }

    private boolean isPackageInstalled(File file) {
        String packageName = installedPackageFor(file);
        if (packageName == null) return false;
        try { getPackageManager().getPackageInfo(packageName, 0); return true; }
        catch (Exception error) { return false; }
    }

    private void openInstalledPackage(File file) {
        String packageName = installedPackageFor(file);
        if (packageName == null) {
            openTransferredFile(file);
            return;
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
        if (launch == null) {
            toast("Installed, but this app has no launch screen");
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(launch); }
        catch (Exception error) { toast("Could not open the installed app"); }
    }

    private boolean canInstallPackages() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    private void installPackage(final File file) {
        if (!isPackageFile(file)) {
            openTransferredFile(file);
            return;
        }
        logTiming("receiver_install_request", "extension=" + extensionOf(file.getName()) + " bytes=" + file.length());
        if (Build.VERSION.SDK_INT >= 26 && !canInstallPackages()) {
            pendingInstall = file;
            AlertDialog installDialog = new AlertDialog.Builder(this)
                    .setTitle("Allow installs from AEM")
                    .setMessage("Android needs permission before AEM Transfer can hand an APK to the installer. You will be brought back here afterwards.")
                    .setNegativeButton("Cancel", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface ignored, int which) { pendingInstall = null; }
                    })
                    .setPositiveButton("Open settings", new android.content.DialogInterface.OnClickListener() {
                        @Override public void onClick(android.content.DialogInterface ignored, int which) {
                            try {
                                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + getPackageName())));
                            } catch (Exception error) {
                                toast("Open Settings → Apps → AEM → Install unknown apps");
                            }
                        }
                    })
                    .create();
            showDialog(installDialog);
            return;
        }
        installingName = file.getName();
        showBanner("Installing " + file.getName(), "Confirm with Android to finish", TONE_ACCENT, 0);
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    installNow(file);
                } catch (final Exception error) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            showBanner("Install failed", describe(error), TONE_DANGER, 7000);
                            recordHistory("FAILED", file.getName(), 0L, "Install failed");
                        }
                    });
                }
            }
        });
    }

    private void installNow(File file) throws Exception {
        final long installStartedAt = SystemClock.elapsedRealtime();
        long extractionStartedAt = SystemClock.elapsedRealtime();
        ArrayList<File> apks = new ArrayList<>();
        File staging = null;
        try {
            if ("apk".equals(extensionOf(file.getName()))) {
                apks.add(file);
            } else {
                staging = new File(getCacheDir(), "aem-install-" + System.nanoTime());
                if (!staging.mkdirs()) throw new IOException("Cannot create an install staging folder");
                extractApks(file, staging, apks);
            }
            if (apks.isEmpty()) throw new IOException("No APK files were found inside " + file.getName());

            long extractionMs = elapsedMillisSince(extractionStartedAt);
            long total = 0L;
            for (int index = 0; index < apks.size(); index++) total += apks.get(index).length();
            logTiming("receiver_install_prepared", "components=" + apks.size() + " bytes=" + total
                    + " archive_extract_ms=" + extractionMs);
            long sessionWriteStartedAt = SystemClock.elapsedRealtime();
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            if (total > 0L) params.setSize(total);

            int sessionId = installer.createSession(params);
            PackageInstaller.Session session = installer.openSession(sessionId);
            try {
                byte[] buffer = new byte[256 * 1024];
                for (int index = 0; index < apks.size(); index++) {
                    File apk = apks.get(index);
                    try (InputStream in = new BufferedInputStream(new FileInputStream(apk), 256 * 1024);
                         OutputStream out = session.openWrite("apk-" + index + "-" + apk.getName(), 0, apk.length())) {
                        int read;
                        while ((read = in.read(buffer)) != -1) if (read > 0) out.write(buffer, 0, read);
                        session.fsync(out);
                    }
                }
                logTiming("receiver_install_session_written", "components=" + apks.size() + " bytes=" + total
                        + " session_write_ms=" + elapsedMillisSince(sessionWriteStartedAt));
                Intent callback = new Intent(ACTION_INSTALL_STATUS);
                callback.setPackage(getPackageName());
                callback.putExtra("aem_name", file.getName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pending = PendingIntent.getBroadcast(this, 4300 + (sessionId % 100000), callback, flags);
                session.commit(pending.getIntentSender());
                logTiming("receiver_install_commit_requested", "elapsed_ms=" + elapsedMillisSince(installStartedAt));
            } finally {
                session.close();
            }
        } finally {
            if (staging != null) deleteTree(staging);
        }
    }

    private void extractApks(File archive, File targetDir, ArrayList<File> out) throws IOException {
        out.addAll(AemPackageArchive.extract(archive, targetDir));
    }

    private void registerInstallReceiver() {
        installReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                logTiming("receiver_install_result", "status=" + status);
                String name = intent.getStringExtra("aem_name");
                if (name == null || name.trim().isEmpty()) name = installingName == null ? "Package" : installingName;
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try { startActivity(confirm); }
                        catch (Exception error) { toast("Android could not show the install confirmation"); }
                    }
                } else if (status == PackageInstaller.STATUS_SUCCESS) {
                    recordHistory("INSTALLED", name, 0L, "Installed");
                    showBanner("Installed", name + " is ready to open.", TONE_SUCCESS, 6000);
                    if ("Downloads".equals(section)) render();
                } else {
                    String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    showBanner("Install failed", message == null || message.isEmpty()
                            ? "Android rejected the package." : message, TONE_DANGER, 8000);
                    recordHistory("FAILED", name, 0L, "Install failed");
                }
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_INSTALL_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(installReceiver, filter);
    }

    // ------------------------------------------------------------------ history

    private synchronized void recordHistory(String action, String name, long size, String detail) {
        String safeName = name == null ? "" : name.replace('|', '/');
        String safeDetail = detail == null ? "" : detail.replace('|', '/');
        String line = System.currentTimeMillis() + "|" + action + "|" + safeName + "|" + size + "|" + safeDetail;
        String existing = prefs.getString(HISTORY_KEY, "");
        String combined = existing == null || existing.isEmpty() ? line : line + "\n" + existing;
        String[] lines = combined.split("\n");
        if (lines.length > 250) {
            StringBuilder trimmed = new StringBuilder();
            for (int index = 0; index < 250; index++) {
                if (index > 0) trimmed.append('\n');
                trimmed.append(lines[index]);
            }
            combined = trimmed.toString();
        }
        prefs.edit().putString(HISTORY_KEY, combined).apply();
    }

    private ArrayList<HistoryEntry> readHistory() {
        ArrayList<HistoryEntry> entries = new ArrayList<>();
        String raw = prefs.getString(HISTORY_KEY, "");
        if (raw == null || raw.trim().isEmpty()) return entries;
        String[] lines = raw.split("\n");
        for (int index = 0; index < lines.length && entries.size() < 250; index++) {
            String[] parts = lines[index].split("\\|", -1);
            if (parts.length < 5) continue;
            HistoryEntry entry = new HistoryEntry();
            try { entry.time = Long.parseLong(parts[0]); }
            catch (Exception error) { entry.time = 0L; }
            entry.action = parts[1] == null || parts[1].isEmpty() ? "INFO" : parts[1];
            entry.name = parts[2] == null || parts[2].isEmpty() ? "AEM Transfer" : parts[2];
            try { entry.size = Long.parseLong(parts[3]); }
            catch (Exception error) { entry.size = 0L; }
            entry.detail = parts[4];
            entries.add(entry);
        }
        return entries;
    }

    private void confirmClearHistory() {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Clear history?")
                .setMessage("The history is stored only on this phone. Received files are not deleted.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface ignored, int which) {
                        prefs.edit().remove(HISTORY_KEY).apply();
                        render();
                    }
                })
                .create();
        showDialog(dialog);
    }

    private static final class HistoryEntry {
        long time;
        String action;
        String name;
        long size;
        String detail;
    }

    // ------------------------------------------------------------------ utilities

    private void finishWithConfirmation() {
        boolean busy = sendingNow.get() || (receiving && !noInboundSender());
        if (!busy) {
            finish();
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Transfer in progress")
                .setMessage("Leaving AEM Transfer now will stop the transfer. Partial data stays on both phones and can resume next time.")
                .setNegativeButton("Stay", null)
                .setPositiveButton("Leave", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface ignored, int which) { finish(); }
                })
                .create();
        showDialog(dialog);
    }

    @Override public void onBackPressed() {
        if (!"Transfer".equals(section)) {
            section = "Transfer";
            render();
            return;
        }
        if (nearby) {
            stopDiscovery();
            nearby = false;
            scanning = false;
            render();
            return;
        }
        if (receiveMode) {
            if (receiving || receivePreparing) {
                AlertDialog confirm = new AlertDialog.Builder(this)
                        .setTitle("Stop receiving?")
                        .setMessage("This phone will no longer be visible to nearby AEM phones.")
                        .setNegativeButton("Keep receiving", null)
                        .setPositiveButton("Stop", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface ignored, int which) { stopReceivingFlow(true); }
                        })
                        .create();
                showDialog(confirm);
            } else {
                receiveMode = false;
                render();
            }
            return;
        }
        if (sendingNow.get() || (receiving && !noInboundSender())) {
            finishWithConfirmation();
            return;
        }
        finish();
    }

    private void toast(String message) {
        if (isFinishing()) return;
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private String readText(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] data = new byte[(int) Math.min(file.length(), 64 * 1024)];
            int offset = 0;
            while (offset < data.length) {
                int read = in.read(data, offset, data.length - offset);
                if (read < 0) break;
                offset += read;
            }
            return new String(data, 0, offset, StandardCharsets.UTF_8);
        } catch (Exception error) {
            return "";
        }
    }

    private void writeText(File file, String text) {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (int index = 0; index < children.length; index++) deleteTree(children[index]);
        }
        file.delete();
    }
}
