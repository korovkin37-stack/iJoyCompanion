package com.vinnineo.ijoycompanion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Foreground-сервис компаньона: держит BT-линк к ГУ, шлёт время/батарею/уведомления/
 *  обложки, по BT-подключению запускает Яндекс.Музыку. */
public class CompanionService extends Service implements BtLink.Listener {
    public static final String ACT_BT_CONNECTED = "bt_connected";   // наше ГУ: линк + музыка
    public static final String ACT_MUSIC_ONLY = "music_only";       // v0.5: другая машина: только музыка
    public static final String ACT_ACL_GONE = "acl_gone";           // v0.9 (В5): ГУ ушло из зоны
    static final String ACT_CONNECT_NOW = "connect_now";
    static final String ACT_CHECK_LINK = "check_link";
    private static final String CH = "companion";
    private static volatile CompanionService sInstance;
    private volatile String lastFullMac;   // ГУ, к которому сейчас подключаемся
    private String aclFullMac;             // подтверждён событием ACL или успешным SPP
    private Runnable linkProbe;
    private String linkCheckStatus = "";
    enum LinkState {
        DISCONNECTED, CONNECTING, RETRY_WAIT, SOCKET_UP_WAIT_HELLO, ONLINE, ONLINE_LEGACY, HU_GONE_WAIT_ACL;

        boolean online() { return this == ONLINE || this == ONLINE_LEGACY; }
    }

    private LinkState linkState = LinkState.DISCONNECTED; // UI thread
    static Runnable linkListener;

    static LinkState linkState() {
        CompanionService service = sInstance;
        return service != null ? service.linkState : LinkState.DISCONNECTED;
    }

    private void showLinkState(LinkState state) {
        if (linkState == state) return;
        linkState = state;
        if (linkListener != null) linkListener.run();
    }

    private void onProtocolResponse(BtLink.Connection source, boolean hello) {
        if (stopping || huGone || source != link.connection()) return;
        if (hello) {
            showLinkState(LinkState.ONLINE);
            updateLinkCheck("Связь с ГУ установлена");
        } else if (linkState == LinkState.SOCKET_UP_WAIT_HELLO) {
            showLinkState(LinkState.ONLINE_LEGACY);
            updateLinkCheck("Bluetooth на связи · возможности ГУ не объявлены");
        }
    }
    // v0.9 (В5): переподключение с backoff после разрыва, пока ГУ не «ушло»
    private static final long[] RETRY_DELAYS = {3000, 6000, 12000, 24000, 30000, 30000};
    private volatile boolean huGone;
    private volatile boolean stopping;
    private Thread connectThread;
    private volatile int retryIdx;
    private volatile boolean retryPending;
    private final Runnable retryRun = () -> {
        retryPending = false;
        startConnect();
    };
    private boolean srcBtPending;   // выбор BT один раз за подключение к машине
    private BluetoothA2dp a2dp;
    private final java.util.Set<String> audioDevices = new java.util.HashSet<>();
    private final BluetoothProfile.ServiceListener audioProfile = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (stopping) {
                BluetoothAdapter.getDefaultAdapter().closeProfileProxy(profile, proxy);
                return;
            }
            a2dp = (BluetoothA2dp) proxy;
            audioDevices.clear();
            for (BluetoothDevice device : a2dp.getConnectedDevices()) audioDevices.add(device.getAddress());
            onDashAudioReady();
        }

        @Override public void onServiceDisconnected(int profile) {
            a2dp = null;
            audioDevices.clear();
        }
    };
    private final BroadcastReceiver audioChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (device == null) return;
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                audioDevices.add(device.getAddress());
                if (device.getAddress().equals(lastFullMac)) onDashAudioReady();
            } else {
                audioDevices.remove(device.getAddress());
            }
        }
    };
    private long lastTimeSent;
    private final BroadcastReceiver timeChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!stopping && !huGone && link.isConnected()) sendTime();
        }
    };

    /** v0.5: режимы устройств mac→FULL/MUSIC (+ старый hu_mac как FULL). */
    public static java.util.Map<String, String> deviceModes(Context ctx) {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        SharedPreferences p = ctx.getSharedPreferences("companion", 0);
        java.util.Set<String> set = p.getStringSet("dev_modes", null);
        if (set != null) for (String e : set) {
            int i = e.lastIndexOf(':');
            if (i > 0) m.put(e.substring(0, i), e.substring(i + 1));
        }
        String old = p.getString("hu_mac", null);
        if (old != null && !m.containsKey(old)) m.put(old, "FULL");
        return m;
    }

    // v0.4: общий буфер событий для экрана ЛОГИ
    private static final java.util.ArrayDeque<String> LOG = new java.util.ArrayDeque<>();
    private static final java.text.SimpleDateFormat LFMT = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
    public static void log(String s) {
        synchronized (LOG) {
            LOG.addLast(LFMT.format(new java.util.Date()) + "  " + s);
            while (LOG.size() > 500) LOG.removeFirst();
        }
    }
    public static java.util.List<String> logSnapshot() {
        synchronized (LOG) { return new java.util.ArrayList<>(LOG); }
    }
    public static void clearLog() { synchronized (LOG) { LOG.clear(); } }

    private BtLink link;
    private android.os.PowerManager.WakeLock wakeLock;   // v0.2: не даём CPU уснуть (поток обложек/BT)
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private MediaSessionManager msm;
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener = this::onSessions;
    private android.telephony.TelephonyManager tm;   // v0.30: поле для onDestroy
    // v0.15: очередь и «нравится» Яндекс Музыки (класс YM v1, перенос из ymproto)
    private YandexMusicController ym;
    // v0.25: GPS телефона — второй канал для даша
    private PhoneGps phoneGps;
    private long lastGpsSent;
    // v0.16 (п.7): сводка о телефоне (сигнал в реальном времени)
    private int lastSignal = -1;
    private android.telephony.PhoneStateListener signalListener;
    private String lastArtKey = "";
    // v0.8: обложка — фон + кэш + повторы (Яндекс отдаёт ART_URI позже старта трека,
    // синхронная загрузка в UI-потоке давала задержку «в плеере уже есть, у нас нет»)
    private final java.util.concurrent.ExecutorService artExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final android.util.LruCache<String, Bitmap> artMem = new android.util.LruCache<String, Bitmap>(24);
    private String artTrackKey = "";      // трек, для которого ищем/шлём обложку
    private String pendingArtUri, pendingArtKey;
    private BtLink.Connection pendingArtPeer;
    private int artTries = 0;
    private boolean artRetryPending, artGaveUp;
    private final Runnable artRetryRun = new Runnable() {
        @Override public void run() {
            artRetryPending = false;
            String k = artTrackKey;
            if (!k.isEmpty() && k.equals(currentTrackKey())) attemptArt(k, false);
        }
    };
    public static boolean forward(JSONObject msg) {
        CompanionService s = sInstance;
        return s != null && s.link != null && s.link.send(msg);
    }

    // v0.7: настройки ГУ, полученные по линку (cfg), и слушатель для UI
    public static volatile JSONObject lastCfg;
    public static volatile Runnable cfgListener;
    // v0.11: показания климата от ГУ + слушатель для вкладки КЛИМАТ
    public static volatile JSONObject lastClim;
    public static volatile Runnable climListener;
    // v0.13: рукопожатие ГУ (версия/proto/caps); null = legacy ГУ без hello
    public static volatile JSONObject lastHello;
    private android.os.HandlerThread journalThread;
    private android.os.Handler journalWorker;
    private JournalSync journal;
    static java.util.function.Consumer<String> tripsListener;
    // v0.30: сессия обновления дашборда ГУ по линку (файл → чанки → sha256 → установка на ГУ)
    public static volatile String dashStatus;
    public static volatile Runnable dashListener;
    private volatile DashUpdateSender dashSender;

    // Методы журнала вызываются с UI-потока.
    static boolean requestTrips() {
        CompanionService service = sInstance;
        BtLink.Connection source = service == null ? null : service.link.connection();
        return source != null && service.journalWorker.post(() -> {
            if (service.link.connection() == source) service.journal.refreshIndex();
        });
    }

    static void requestTrip(String id, boolean retry) {
        if (id == null) return;
        CompanionService service = sInstance;
        BtLink.Connection source = service == null ? null : service.link.connection();
        if (source != null) service.journalWorker.post(() -> {
            if (service.link.connection() != source) return;
            service.journal.prioritize(id, retry);
        });
    }

    static org.json.JSONArray journalIndex(Context context) {
        CompanionService service = sInstance;
        return service != null ? service.journal.index() : JournalSync.cachedIndex(context);
    }

    static String journalFailure(String id) {
        CompanionService service = sInstance;
        return service != null ? service.journal.failure(id) : null;
    }

    static String journalIndexStatus() {
        CompanionService service = sInstance;
        return service != null ? service.journal.indexStatus() : null;
    }

    private void notifyTrips(String id) {
        if (tripsListener != null) tripsListener.accept(id);
    }

    /** v0.11: команда климата на ГУ (вкладка КЛИМАТ). */
    public static boolean sendClim(String op) {
        CompanionService s = sInstance;
        if (s == null || s.link == null || !s.link.isConnected()) return false;
        try {
            return s.link.send(new JSONObject().put("t", "clim_set").put("op", op));
        } catch (Throwable t) { return false; }
    }

    /** v0.17: тема оформления на ГУ (кладётся в сторедж, применение в модалке ТЕМЫ). */
    public static boolean sendTheme(JSONObject theme) {
        CompanionService s = sInstance;
        if (s == null || s.link == null || !s.link.isConnected() || theme == null) return false;
        try {
            s.link.send(new JSONObject().put("t", "theme").put("theme", theme));
            log("тема → ГУ: " + theme.optString("name", "?"));
            return true;
        } catch (Throwable t) { return false; }
    }

    /** v0.7: запрос на изменение настройки ГУ (тумблеры в приложении). */
    public static boolean sendSetCfg(String key, String value) {
        CompanionService s = sInstance;
        if (s == null || s.link == null || !s.link.isConnected()) return false;
        try {
            s.link.send(new JSONObject().put("t", "setcfg").put("key", key).put("value", value));
            log("настройка ГУ → " + key + "=" + value);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** v0.3: тестовое уведомление — проверить, как выглядит на ГУ.
     *  v0.10: с именем приложения и иконкой (раньше ГУ показывал имя пакета). */
    public static boolean sendTest() {
        CompanionService s = sInstance;
        if (s == null || s.link == null || !s.link.isConnected()) return false;
        try {
            JSONObject msg = new JSONObject();
            msg.put("t", "notif");
            msg.put("id", "test-" + System.currentTimeMillis());
            msg.put("pkg", "com.vinnineo.ijoycompanion");
            msg.put("app", "iJoy Companion");
            msg.put("title", "Тест iJoy");
            msg.put("text", "Проверка уведомления на ГУ");
            msg.put("ts", System.currentTimeMillis());
            try {
                Bitmap bm = NotifListener.drawableToBitmap(s.getPackageManager().getApplicationIcon(s.getPackageName()));
                Bitmap sc = Bitmap.createScaledBitmap(bm, 48, 48, true);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                sc.compress(Bitmap.CompressFormat.PNG, 90, bos);
                msg.put("icon", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
            } catch (Throwable ignored) {}
            s.link.send(msg);
            return true;
        } catch (Throwable t) { return false; }
    }

    /** v0.10: жив ли сервис (для вкладки ДЕБАГ). */
    public static boolean isAlive() { return sInstance != null; }

    /** v0.11: запрос текущих настроек ГУ (кнопка в ДЕБАГ). */
    public static boolean requestCfg() {
        CompanionService s = sInstance;
        if (s == null || s.link == null || !s.link.isConnected()) return false;
        try {
            s.link.send(new JSONObject().put("t", "cfg_get"));
            return true;
        } catch (Throwable t) { return false; }
    }

    static final long DASH_MAX_SIZE = 32L * 1024 * 1024;
    static final String DASH_PACKAGE = "com.vinnineo.ijoydash";

    static synchronized boolean startDashUpdate(java.io.File apk, int vc, String vn, JSONObject peerHello) {
        CompanionService s = sInstance;
        BtLink.Connection connection = s != null && s.link != null ? s.link.connection() : null;
        if (connection == null || peerHello == null || peerHello != lastHello || isDashBusy()
                || vc <= peerHello.optInt("vc", 0) || !hasCap(peerHello, "dash_update")) return false;
        DashUpdateSender sender = new DashUpdateSender(s, connection, apk, vc, vn, hasCap(peerHello, "dash_update_session"));
        s.dashSender = sender;
        sender.postDashStatus("подготовка APK…");
        new Thread(sender, "dash-upd").start();
        return true;
    }

    static boolean hasCap(JSONObject hello, String cap) {
        if (hello == null) return false;
        org.json.JSONArray caps = hello.optJSONArray("caps");
        if (caps != null) {
            for (int i = 0; i < caps.length(); i++) if (cap.equals(caps.optString(i))) return true;
        } else {
            for (String value : hello.optString("caps").split(",")) if (cap.equals(value.trim())) return true;
        }
        return false;
    }

    static void cancelDashUpdate() {
        DashUpdateSender s = activeDashSender();
        if (s != null) s.cancel();
    }

    static boolean isDashBusy() {
        DashUpdateSender s = activeDashSender();
        return s != null && !s.done;
    }

    static int dashProgress() {
        DashUpdateSender sender = activeDashSender();
        return sender != null ? sender.progress : -1;
    }

    static boolean canCancelDashUpdate() {
        DashUpdateSender s = activeDashSender();
        return s != null && !s.done && !s.awaitingInstall && !s.cancelled && !s.linkDown;
    }

    private static DashUpdateSender activeDashSender() {
        CompanionService service = sInstance;
        return service != null ? service.dashSender : null;
    }

    static String linkCheckStatus() {
        CompanionService service = sInstance;
        return service != null ? service.linkCheckStatus : "";
    }

    private void updateLinkCheck(String status) {
        linkCheckStatus = status;
        Runnable listener = dashListener;
        if (listener != null) listener.run();
    }

    private void clearRetry() {
        retryPending = false;
        ui.removeCallbacks(retryRun);
    }

    /** Проверка по существующему протоколу cfg_get; не обрывает работающую передачу. */
    private void checkLinkNow() {
        if (linkProbe != null) ui.removeCallbacks(linkProbe);
        BtLink.Connection current = link.connection();
        if (current == null) {
            huGone = false;
            retryIdx = 0;
            clearRetry();
            updateLinkCheck(deviceModes(this).containsValue("FULL")
                    ? "Подключаюсь к ГУ…" : "Выберите ГУ в режиме «Дашборд + музыка» на вкладке «Статус»");
            startConnect();
            scheduleLinkCheck(5000);
            return;
        }
        JSONObject previous = lastCfg;
        long lastRx = current.lastRx;
        updateLinkCheck("Проверяю ответ ГУ…");
        link.send(Proto.obj("cfg_get"));
        linkProbe = () -> {
            if (link.connection() != current) return;
            if (lastCfg != previous || current.lastRx > lastRx) {
                updateLinkCheck("ГУ отвечает");
            } else if (isDashBusy()) {
                updateLinkCheck("Ожидаю ответ ГУ в текущем обновлении");
            } else {
                updateLinkCheck("ГУ не ответило — переподключаюсь…");
                retryIdx = 0;
                current.close();
            }
        };
        ui.postDelayed(linkProbe, 3500);
    }

    private static final class DashUpdateSender implements Runnable {
        final CompanionService svc;
        final BtLink.Connection connection;
        final java.io.File apk;
        final int vc;
        final String vn;
        final String sid;
        final Object lock = new Object();
        volatile boolean done, cancelled, linkDown, awaitingInstall;
        volatile boolean confirmedByHello;
        volatile JSONObject ready, result, installed, dialog;
        volatile String error;
        private boolean began;
        private int lastPct;
        private long lastChunkFlushedAt;
        // Состояние для экрана и уведомления, обновляется в UI-потоке.
        private int progress = -1;
        private long lastProgressNotice;

        DashUpdateSender(CompanionService svc, BtLink.Connection connection, java.io.File apk, int vc,
                         String vn, boolean sessionIds) {
            this.svc = svc;
            this.connection = connection;
            this.apk = apk;
            this.vc = vc;
            this.vn = vn;
            sid = sessionIds ? java.util.UUID.randomUUID().toString() : "";
        }

        void onPhoneMsg(String t, JSONObject m) {
            synchronized (lock) {
                if (done || svc.link.connection() != connection || !sid.equals(m.optString("sid", ""))) return;
                switch (t) {
                    case "dash_update_ready":
                        if (!awaitingInstall) ready = m;
                        break;
                    case "dash_update_result":
                        if (awaitingInstall) result = m;
                        break;
                    case "dash_update_installed":
                        if (awaitingInstall && m.optInt("vc", -1) == vc) {
                            if ("dialog".equals(m.optString("result"))) dialog = m;
                            else installed = m;
                        }
                        break;
                    case "dash_update_err":
                        error = m.optString("msg", "Ошибка приёма APK на ГУ");
                        break;
                }
                lock.notifyAll();
            }
        }

        void onHello(BtLink.Connection from, JSONObject hello) {
            synchronized (lock) {
                if (done || !awaitingInstall || from == null || from == connection || !connection.mac.equals(from.mac)
                        || !"iJoyDash".equals(hello.optString("name")) || hello.optInt("vc", -1) != vc) return;
                confirmedByHello = true;
                lock.notifyAll();
            }
        }

        void cancel() {
            synchronized (lock) {
                if (done || awaitingInstall || cancelled) return;
                cancelled = true;
                lock.notifyAll();
            }
            postDashStatus("отмена передачи…");
        }

        void onLinkDown() {
            synchronized (lock) {
                if (done) return;
                linkDown = true;
                lock.notifyAll();
            }
        }

        @Override public void run() {
            String finalStatus;
            try {
                finalStatus = transfer();
            } catch (Exception e) {
                finalStatus = cancelled ? "передача отменена" : error != null ? error
                        : linkDown ? "обрыв передачи: линк потерян" : "ошибка обновления: " + e.getMessage();
            }
            if (began && !awaitingInstall && !linkDown) {
                try {
                    if (!connection.sendUpdate(message("dash_update_cancel"), 1500)) connection.close();
                } catch (Exception e) { connection.close(); }
            }
            apk.delete();
            done = true;
            postDashStatus(finalStatus, true);
        }

        private String transfer() throws Exception {
            long size = apk.length();
            if (size <= 0 || size > DASH_MAX_SIZE) return "размер APK вне допустимого диапазона";
            byte[] buffer = new byte[8192];
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            try (java.io.FileInputStream in = new java.io.FileInputStream(apk)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    checkTransfer();
                    digest.update(buffer, 0, n);
                }
            }
            String sha = String.format(java.util.Locale.US, "%064x", new java.math.BigInteger(1, digest.digest()));
            postDashStatus("запрос приёма на ГУ…");
            send(message("dash_update_begin").put("name", "iJoyDash-v" + vc + ".apk")
                    .put("size", size).put("sha256", sha).put("vc", vc).put("vn", vn));
            began = true;
            waitFor(() -> ready != null || failedTransfer(), 30000);
            checkTransfer();
            if (ready == null) return "ГУ не ответило на запрос обновления";
            int chunk = Math.min(buffer.length, ready.optInt("max_chunk", buffer.length));
            if (chunk <= 0) return "ГУ сообщило неверный размер блока";
            postDashStatus("Передача на ГУ · 0%", false, 0);
            synchronized (lock) { lastChunkFlushedAt = android.os.SystemClock.elapsedRealtime(); }
            try (java.io.FileInputStream in = new java.io.FileInputStream(apk)) {
                int n, seq = 0;
                long sent = 0;
                while ((n = in.read(buffer, 0, chunk)) != -1) {
                    String b64 = android.util.Base64.encodeToString(buffer, 0, n, android.util.Base64.NO_WRAP);
                    sent += n;
                    int percent = (int) (sent * 100 / size);
                    send(message("dash_update_chunk").put("seq", seq++).put("b64", b64),
                            () -> onChunkFlushed(percent));
                }
            }
            synchronized (lock) {
                while (lastPct < 100) {
                    checkTransfer();
                    long remaining = 15_000 - (android.os.SystemClock.elapsedRealtime() - lastChunkFlushedAt);
                    if (remaining <= 0) {
                        connection.close();
                        throw new java.io.IOException("передача остановилась");
                    }
                    lock.wait(remaining);
                }
                checkTransfer();
                awaitingInstall = true;   // После end ГУ уже может начать установку.
            }
            postDashStatus("ГУ проверяет APK…");
            send(message("dash_update_end"));
            waitFor(() -> result != null || installed != null || error != null || confirmedByHello || linkDown, 60000);
            if (confirmedByHello) return success();
            if (error != null) return "ГУ: " + error;
            if (result != null && !result.optBoolean("ok")) return "ГУ: " + result.optString("err", "APK не принят");
            if (result == null && installed == null && !linkDown) return "ГУ не подтвердило приём APK";

            postDashStatus(linkDown ? "ожидание переподключения ГУ…" : "ГУ устанавливает обновление…");
            waitFor(() -> installed != null || confirmedByHello || dialog != null || error != null, 180000);
            if (dialog != null && installed == null && !confirmedByHello && error == null) {
                postDashStatus("подтвердите установку на экране ГУ");
                waitFor(() -> installed != null || confirmedByHello || error != null, 180000);
            }
            if (confirmedByHello || (installed != null && "ok".equals(installed.optString("result")))) return success();
            if (installed != null) return "ГУ: " + installed.optString("err", "установка не удалась");
            if (error != null) return "ГУ: " + error;
            return "установка не подтверждена — проверьте экран ГУ";
        }

        private String success() { return "дашборд обновлён на ГУ: " + (vn.isEmpty() ? "v" + vc : vn); }

        private void onChunkFlushed(int percent) {
            synchronized (lock) {
                lastChunkFlushedAt = android.os.SystemClock.elapsedRealtime();
                if (percent != lastPct) {
                    lastPct = percent;
                    postDashStatus("Передача на ГУ · " + percent + "%", false, percent);
                }
                lock.notifyAll();
            }
        }

        private boolean failedTransfer() { return cancelled || linkDown || error != null; }

        private void checkTransfer() throws java.io.IOException {
            if (failedTransfer() || connection.closed) throw new java.io.IOException("передача остановлена");
        }

        private JSONObject message(String type) throws org.json.JSONException {
            JSONObject message = new JSONObject().put("t", type);
            if (!sid.isEmpty()) message.put("sid", sid);
            return message;
        }

        private void send(JSONObject msg) throws Exception {
            send(msg, null);
        }

        private void send(JSONObject msg, Runnable flushed) throws Exception {
            long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
            do {
                checkTransfer();
                if (connection.sendUpdate(msg, 250, flushed)) return;
            } while (android.os.SystemClock.elapsedRealtime() < deadline);
            connection.close();
            throw new java.io.IOException("ГУ не читает данные");
        }

        private void waitFor(java.util.function.BooleanSupplier condition, long timeout) throws InterruptedException {
            synchronized (lock) {
                long deadline = android.os.SystemClock.elapsedRealtime() + timeout;
                while (!condition.getAsBoolean()) {
                    long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                    if (remaining <= 0) return;
                    lock.wait(remaining);
                }
            }
        }

        private void postDashStatus(String st) { postDashStatus(st, false); }

        private void postDashStatus(String st, boolean terminal) {
            postDashStatus(st, terminal, -1);
        }

        private void postDashStatus(String st, boolean terminal, int percent) {
            svc.ui.post(() -> {
                if (svc.dashSender != this || (!terminal && done)) return;
                if (percent >= 0 && (cancelled || linkDown)) return;
                dashStatus = st;
                progress = percent;
                if (terminal) svc.dashSender = null;
                long now = android.os.SystemClock.elapsedRealtime();
                if (percent <= 0 || percent == 100 || now - lastProgressNotice >= 350) {
                    svc.showDashNotification(st, percent, terminal);
                    lastProgressNotice = now;
                }
                Runnable l = dashListener;
                if (l != null) l.run();
                if (percent < 0 || percent == 100) android.util.Log.i("iJoyComp", "dash: " + st);
            });
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        sInstance = this;
        prefs = getSharedPreferences("companion", 0);
        startForeground(1, buildNotification("iJoy Companion", "ожидание подключения"));
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "iJoy:companion");
            // v0.9 (В7): acquire() здесь больше нет — лок берётся с таймаутом на попытку подключения
        } catch (Throwable ignored) {}
        link = new BtLink(this);
        journalThread = new android.os.HandlerThread("journal-sync");
        journalThread.start();
        journalWorker = new android.os.Handler(journalThread.getLooper());
        journal = new JournalSync(this, journalWorker, link, id -> ui.post(() -> {
            if (!stopping) notifyTrips(id);
        }));
        registerReceiver(batteryRx, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        registerReceiver(timeChanged, new IntentFilter(Intent.ACTION_TIME_CHANGED));
        registerReceiver(audioChanged, new IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED));
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) adapter.getProfileProxy(this, audioProfile, BluetoothProfile.A2DP);
        try {
            msm = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            msm.addOnActiveSessionsChangedListener(sessionsListener, new ComponentName(this, NotifListener.class), ui);
            onSessions(msm.getActiveSessions(new ComponentName(this, NotifListener.class)));
        } catch (Throwable ignored) {}
        // v0.15: очередь/«нравится» ЯМ (свой доступ к сессии через слушатель уведомлений)
        ym = new YandexMusicController(this, ymListener, ui);
        ym.start();
        // v0.16 (п.7): сигнал сети в реальном времени → phone_info
        try {
            tm = (android.telephony.TelephonyManager) getSystemService(TELEPHONY_SERVICE);
            signalListener = new android.telephony.PhoneStateListener() {
                @Override public void onSignalStrengthsChanged(android.telephony.SignalStrength s) {
                    int lvl = s != null ? s.getLevel() : -1;   // 0..4
                    if (lvl != lastSignal) { lastSignal = lvl; sendPhoneInfo(); }
                }
            };
            tm.listen(signalListener, android.telephony.PhoneStateListener.LISTEN_SIGNAL_STRENGTHS);
        } catch (Throwable ignored) {}
        // v0.25: GPS телефона → даш (второй канал, ~1 с при линке)
        phoneGps = new PhoneGps(this);
        phoneGps.setListener((l, su, st, age) -> ui.post(() -> sendPhoneGps(l, su, st, age)));
        phoneGps.start();
        log("сервис запущен");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, buildNotification("iJoy Companion",
                link != null && link.isConnected() ? "Подключено к ГУ" : "Ожидание подключения к ГУ"));
        String act = intent != null ? intent.getAction() : null;
        String mac = intent != null ? intent.getStringExtra("mac") : null;
        if (ACT_BT_CONNECTED.equals(act) && mac != null) {
            if (huGone || !mac.equals(aclFullMac)) srcBtPending = true;
            if (lastFullMac != null && !mac.equals(lastFullMac)) link.close();
            lastFullMac = mac;
            aclFullMac = mac;
            huGone = false;
            retryIdx = 0;
            log("ACL_CONNECTED: наше ГУ → подключаю дашборд");
            startConnect();
            scheduleLinkCheck(15000);
            onDashAudioReady();
        } else if (ACT_MUSIC_ONLY.equals(act)) {
            log("другая машина → только музыка (без дашборда)");
            MusicLauncher.launchAndPlay(this);
        } else if (ACT_ACL_GONE.equals(act)) {
            if (mac != null && mac.equals(aclFullMac)) aclFullMac = null;
            if (mac != null && mac.equals(lastFullMac)) {
                huGone = true;
                srcBtPending = false;
                clearRetry();
                ui.removeCallbacks(autoConnectTick);
                link.close();
                clearPeerState();
                showLinkState(LinkState.HU_GONE_WAIT_ACL);
                updateLinkCheck("ГУ отключилось");
                releaseWake();
                log("ГУ ушло (ACL_DISCONNECTED) — переподключение остановлено");
            }
        } else if (ACT_CHECK_LINK.equals(act)) {
            checkLinkNow();
        } else {
            if (ACT_CONNECT_NOW.equals(act)) {
                huGone = false;
                retryIdx = 0;
                log("Подключиться: запускаю ручную попытку");
            }
            startConnect();
            scheduleLinkCheck(5000);   // Bluetooth мог быть уже подключён до запуска сервиса
        }
        return START_STICKY;
    }

    private void startConnect() {
        // v0.6: событийно — без фонового поллинга. v0.9 (В5): после разрыва — backoff
        // 3/6/12/24/30/30 с, пока ГУ не «ушло»; один поток подключения одновременно.
        if (link != null && link.isConnected()) return;
        if (huGone || stopping) return;
        if (connectThread != null && connectThread.isAlive()) return;
        java.util.Map<String, String> modes = deviceModes(this);
        String mac = lastFullMac;
        if (!"FULL".equals(modes.get(mac))) mac = null;
        if (mac == null) mac = connectedFullMac();   // v0.19: BT уже поднят без ребра ACL
        if (mac == null) {
            for (java.util.Map.Entry<String, String> e : modes.entrySet())
                if ("FULL".equals(e.getValue())) { mac = e.getKey(); break; }
        }
        if (mac == null) { showLinkState(LinkState.DISCONNECTED); return; }
        lastFullMac = mac;
        clearRetry();
        showLinkState(LinkState.CONNECTING);
        acquireWake();   // v0.9 (В7): лок на время попытки, таймаут 3 ч
        final String m = mac;
        connectThread = new Thread(() -> {
            android.util.Log.i("iJoyCompBT", "Начинаю подключение SPP");
            link.connect(m, () -> !stopping && !huGone && m.equals(lastFullMac));
        }, "bt-connect");
        connectThread.start();
    }

    // v0.19 (п.1): BT уже установлен до старта сервиса / даш переустановлен — ребра ACL нет.
    // Находим уже подключённое FULL-ГУ при старте или после разрыва без нового ACL_CONNECTED.
    private String connectedFullMac() {
        try {
            android.bluetooth.BluetoothAdapter a = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (a == null || !a.isEnabled()) return null;
            java.util.Set<android.bluetooth.BluetoothDevice> bonded = a.getBondedDevices();
            if (bonded == null) return null;
            java.util.Map<String, String> modes = deviceModes(this);
            for (android.bluetooth.BluetoothDevice d : bonded) {
                if (!"FULL".equals(modes.get(d.getAddress()))) continue;
                Boolean up = (Boolean) android.bluetooth.BluetoothDevice.class.getMethod("isConnected").invoke(d);
                if (Boolean.TRUE.equals(up)) return d.getAddress();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private final Runnable autoConnectTick = new Runnable() {
        @Override public void run() {
            if (huGone || stopping) return;
            if (link.silenceExpired()) {
                log("BT-линк: нет входящих 80 с — пересоздаю сокет");
                link.close();
            } else if (link.isConnected()) {
                if (android.os.SystemClock.elapsedRealtime() - lastTimeSent >= 60_000) sendTime();
                scheduleLinkCheck(15000);
            } else {
                android.bluetooth.BluetoothAdapter adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
                if (adapter == null || !adapter.isEnabled()) return;
                String mac = connectedFullMac();
                if (mac == null && aclFullMac != null && "FULL".equals(deviceModes(CompanionService.this).get(aclFullMac))) {
                    mac = aclFullMac;
                }
                if (mac == null) return;
                lastFullMac = mac;
                // Пока ACL жив, пропавший SPP может вернуться и без нового события Bluetooth.
                if (!retryPending) {
                    if (retryIdx >= RETRY_DELAYS.length) retryIdx = 0;
                    startConnect();
                }
                scheduleLinkCheck(15000);
            }
        }
    };

    private void scheduleLinkCheck(long delay) {
        ui.removeCallbacks(autoConnectTick);
        if (!huGone && !stopping) ui.postDelayed(autoConnectTick, delay);
    }

    // v0.9 (В7): wake lock только на время попыток подключения, не постоянно
    private void acquireWake() {
        try {
            if (wakeLock != null && !wakeLock.isHeld())
                wakeLock.acquire(3 * 60 * 60 * 1000L);
        } catch (Throwable ignored) {}
    }

    private void releaseWake() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
    }

    // ---- BtLink.Listener ----
    @Override public void onConnected() {
        BtLink.Connection connection = link.connection();
        if (stopping || huGone || connection == null || !connection.mac.equals(lastFullMac)) {
            link.close();
            return;
        }
        log("BT-линк к ГУ установлен");
        android.util.Log.i("iJoyCompBT", "SPP подключён");
        ui.post(() -> {
            if (stopping || huGone || link.connection() != connection) return;
            if (aclFullMac == null) srcBtPending = true; // сервис поднялся после ACL
            aclFullMac = connection.mac;
            retryIdx = 0;
            clearRetry();
            scheduleLinkCheck(15000);
            updateNotification("Подключено к ГУ");
            showLinkState(LinkState.SOCKET_UP_WAIT_HELLO);
            ui.postDelayed(() -> onProtocolResponse(connection, false), 3500);
            updateLinkCheck("Bluetooth подключён, ждём ответ ГУ…");
            sendHello(); sendTime(); sendBattery(); sendPhoneInfo();   // v0.16 (п.7)
            onDashAudioReady();
            // v0.7: запрашиваем текущие настройки ГУ для карточки «НАСТРОЙКИ ГУ»
            try { link.send(new JSONObject().put("t", "cfg_get")); } catch (Throwable ignored) {}
            // v0.8: сразу отдаём текущий трек+обложку (ГУ могло перезапуститься и потерять их)
            sendMedia(true);
            // v0.15: очередь и «нравится» при подключении
            sendQueue(); sendLikeState(ym != null ? ym.liked() : null);
            journalWorker.post(() -> {
                if (link.connection() == connection) journal.connected(connection);
            });
        });
    }

    private void onDashAudioReady() {
        BtLink.Connection peer = link.connection();
        if (!srcBtPending || peer == null || !dashAudioReady(peer.mac) || !peer.mac.equals(lastFullMac)) return;
        try {
            JSONObject source = new JSONObject().put("t", "src").put("src", "BT");
            if (!link.send(peer, source.toString())) return;
            srcBtPending = false;
            log("A2DP ГУ подключён → выбираю BT и запускаю музыку");
            MusicLauncher.launchAndPlay(this, () -> peer.mac.equals(lastFullMac) && dashAudioReady(peer.mac));
        } catch (org.json.JSONException ignored) {}
    }

    private boolean dashAudioReady(String mac) {
        return !stopping && !huGone && audioDevices.contains(mac);
    }

    @Override public void onDisconnected(String reason) {
        if (stopping) return;
        log("BT-линк разорван: " + reason);
        android.util.Log.i("iJoyCompBT", "SPP закрыт: " + reason);
        releaseWake();   // v0.9 (В7): между попытками лок не держим
        clearPeerState();
        // v0.30: обрыв в середине dash-передачи — sender не докрутит файл в пустоту (send дропает молча)
        DashUpdateSender ds = dashSender;
        if (ds != null && ds.svc == this) ds.onLinkDown();
        ui.post(() -> {
            if (stopping || link.isConnected()) return;
            updateNotification("Нет связи с ГУ");
            updateLinkCheck("Нет ответа ГУ" + (huGone ? "" : " · можно повторить проверку"));
            if (!huGone && retryIdx < RETRY_DELAYS.length) {
                clearRetry();
                long d = RETRY_DELAYS[retryIdx++];
                log("повтор подключения через " + d / 1000 + " с");
                retryPending = true;
                showLinkState(LinkState.RETRY_WAIT);
                ui.postDelayed(retryRun, d);
            } else if (!huGone) {
                showLinkState(LinkState.DISCONNECTED);
                log("попытки подключения исчерпаны — проверю, жив ли ACL");
            }
            scheduleLinkCheck(15000);
        });
    }

    private void clearPeerState() {
        lastCfg = null;
        lastClim = null;
        lastHello = null;
        ui.post(() -> {
            if (stopping) notifyTrips(null);
            else if (!link.isConnected()) journalWorker.post(journal::disconnected);
            if (cfgListener != null) cfgListener.run();
            if (climListener != null) climListener.run();
            if (dashListener != null) dashListener.run();
        });
    }

    @Override public void onMessage(JSONObject msg) {
        BtLink.Connection peer = link.connection();
        if (stopping || huGone || peer == null) return;
        String t = msg.optString("t");
        switch (t) {
            case "cfg": case "clim": case "ping": case "pong": case "trips": case "trip":
            case "clim_err": case "phone_info_req": case "launch_music":
                ui.post(() -> onProtocolResponse(peer, false));
                break;
        }
        if ("launch_music".equals(t)) ui.post(() -> MusicLauncher.launchAndPlay(this));
        else if ("ping".equals(t)) link.send(Proto.obj("pong"));
        // v0.15: очередь/«нравится» — команды с ГУ (раздел BT в МЕДИА)
        else if ("skip_to".equals(t)) { if (ym != null) ui.post(() -> ym.skipToQueueItem(msg.optLong("id"))); }
        else if ("like_toggle".equals(t)) { if (ym != null) ui.post(() -> ym.toggleLike()); }
        else if ("like".equals(t)) { if (ym != null) ui.post(() -> ym.setLiked(msg.optBoolean("value"))); }
        else if ("queue_req".equals(t)) ui.post(this::sendQueue);
        // v0.29 (п.перемотка): ползунок ГУ → seek на телефоне (сессия ЯМ/телефона у компаньона)
        else if ("seek_to".equals(t) || "seek_rel".equals(t)) {
            BtLink.Connection source = link.connection();
            boolean relative = "seek_rel".equals(t);
            long position = msg.optLong("pos", relative ? 0 : -1);
            ui.post(() -> {
                MediaController controller = primary;
                if (stopping || controller == null || source == null || link.connection() != source) return;
                if (!relative && position < 0) return;
                long target = position;
                if (relative) {
                    PlaybackState state = controller.getPlaybackState();
                    if (state == null || state.getPosition() < 0) return;
                    double base = state.getPosition();
                    long updatedAt = state.getLastPositionUpdateTime();
                    if (state.getState() == PlaybackState.STATE_PLAYING && updatedAt > 0) {
                        base += Math.max(0, android.os.SystemClock.elapsedRealtime() - updatedAt) * (double) state.getPlaybackSpeed();
                    }
                    target = (long) Math.max(0, base + position);
                }
                MediaMetadata metadata = controller.getMetadata();
                long duration = metadata != null ? metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
                controller.getTransportControls().seekTo(duration > 0 ? Math.min(target, duration) : target);
            });
        }
        // v0.16 (п.8): фото контакта по номеру для вкладки ТЕЛЕФОН на ГУ
        else if ("contact_photo_req".equals(t)) {
            String number = msg.optString("number");
            ui.post(() -> sendContactPhoto(peer, number));
        }
        else if ("phone_info_req".equals(t)) ui.post(this::sendPhoneInfo);
        // v0.7: удаление уведомлений на телефоне по запросу ГУ
        else if ("notif_cancel".equals(t)) NotifListener.cancelOne(msg.optString("id"));
        else if ("notif_clear".equals(t)) NotifListener.cancelAll();
        // v0.7: настройки ГУ — сохраняем и обновляем UI
        else if ("cfg".equals(t)) {
            ui.post(() -> {
                if (peer != link.connection()) return;
                lastCfg = msg;
                if (cfgListener != null) cfgListener.run();
            });
        }
        // v0.11: климат — показания и ошибки гейта
        else if ("clim".equals(t)) {
            ui.post(() -> {
                if (peer != link.connection()) return;
                lastClim = msg;
                if (climListener != null) climListener.run();
            });
        }
        // v0.13: ГУ представился — версия/возможности для UI и подсказок
        else if ("hello".equals(t)) {
            ui.post(() -> {
                if (stopping || huGone || peer != link.connection()) return;
                lastHello = msg;
                onProtocolResponse(peer, true);
                android.util.Log.i("iJoyCompBT", "Ответ ГУ: " + msg.optString("ver"));
                DashUpdateSender update = dashSender;
                if (update != null && update.svc == this) update.onHello(peer, msg);
                if (cfgListener != null) cfgListener.run();
                if (climListener != null) climListener.run();
                if (dashListener != null) dashListener.run();
            });
        }
        else if ("trips".equals(t) || "trip".equals(t)) {
            BtLink.Connection source = link.connection();
            if (source == null) return;
            ui.post(() -> {
                if (stopping) return;
                journalWorker.post(() -> {
                    if (stopping) return;
                    if ("trips".equals(t)) journal.receiveIndex(source, msg.optJSONArray("list"));
                    else journal.receiveDetail(source, msg);
                });
            });
        }
        else if ("clim_err".equals(t)) {
            final String m = msg.optString("msg");
            ui.post(() -> android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_LONG).show());
        }
        else if (t.startsWith("dash_update")) {
            DashUpdateSender s = dashSender;
            if (s != null && s.svc == this) s.onPhoneMsg(t, msg);
        }
    }

    // ---- отправка ----
    private void sendHello() {
        try {
            JSONObject m = new JSONObject();
            m.put("t", "hello"); m.put("name", android.os.Build.MODEL); m.put("ver", 1);
            // v0.13: протокол совместимости — версия приложения, proto, возможности
            m.put("verName", appVersionName());
            m.put("proto", 2);
            m.put("caps", new org.json.JSONArray(new String[]{
                    "notif", "art", "music", "time", "bat", "cfg_ui", "clim_ui", "notif_cancel",
                    "queue", "like", "phone_info", "contact_photo", "theme", "nav", "gps"}));   // v0.15–0.25
            link.send(m);
        } catch (Throwable ignored) {}
    }

    /** v0.13: версия приложения для рукопожатия. */
    public String appVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) { return "?"; }
    }

    /** v0.13: линк жив (для подсказок о версии ГУ). */
    public static boolean isLinkUp() {
        CompanionService s = sInstance;
        return s != null && s.link != null && s.link.isConnected();
    }

    static String connectedDeviceName() {
        CompanionService service = sInstance;
        BtLink.Connection connection = service == null ? null : service.link.connection();
        if (connection == null) return null;
        try {
            return connection.socket.getRemoteDevice().getName();
        } catch (SecurityException ignored) {
            return null;
        }
    }

    private void sendTime() {
        try {
            if (link.send(new JSONObject().put("t", "time").put("epoch", System.currentTimeMillis()))) {
                lastTimeSent = android.os.SystemClock.elapsedRealtime();
            }
        } catch (Throwable ignored) {}
    }

    private void sendBattery() {
        try {
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return;
            int level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            int status = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                    || status == android.os.BatteryManager.BATTERY_STATUS_FULL;
            link.send(new JSONObject().put("t", "bat")
                    .put("level", level * 100 / Math.max(1, scale)).put("charging", charging));
        } catch (Throwable ignored) {}
    }

    private final BroadcastReceiver batteryRx = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { sendBattery(); sendPhoneInfo(); }
    };

    // ---- v0.16 (п.7): сводка о телефоне → карточка ТЕЛЕФОН на ГУ ----
    private void sendPhoneInfo() {
        if (link == null || !link.isConnected()) return;
        try {
            int level = -1; boolean charging = false;
            Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int l = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
                int sc = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
                level = l * 100 / Math.max(1, sc);
                int st = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
                charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING
                        || st == android.os.BatteryManager.BATTERY_STATUS_FULL;
            }
            JSONObject m = new JSONObject().put("t", "phone_info")
                    .put("level", level).put("charging", charging)
                    .put("signal", lastSignal)
                    .put("net", networkName())
                    .put("model", android.os.Build.MODEL)
                    .put("ver", appVersionName());
            link.send(m);
        } catch (Throwable ignored) {}
    }

    /** v0.26: повторная регистрация телефон-GPS после выдачи разрешения. */
    public static void refreshPhoneGps() {
        CompanionService s = sInstance;
        if (s != null && s.phoneGps != null) s.phoneGps.start();
    }

    /** v0.25: GPS телефона на даш (троттлинг ~1 с, только при линке). */
    private void sendPhoneGps(android.location.Location l, int su, int st, long age) {
        if (link == null || !link.isConnected()) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastGpsSent < 1000) return;
        lastGpsSent = now;
        try {
            link.send(new JSONObject().put("t", "gps")
                    .put("lat", l.getLatitude()).put("lon", l.getLongitude())
                    .put("speed", l.getSpeed() * 3.6).put("alt", l.getAltitude())
                    .put("acc", l.getAccuracy()).put("bearing", l.getBearing())
                    .put("sats", su).put("satsTotal", st).put("age", age)
                    .put("provider", l.getProvider()));
        } catch (Throwable ignored) {}
    }

    /** Тип сети данных (LTE/5G/…), без оператора (п.7 — оператор не нужен). */
    private String networkName() {
        try {
            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager) getSystemService(TELEPHONY_SERVICE);
            int t = tm.getDataNetworkType();
            switch (t) {
                case 20: return "5G";   // NETWORK_TYPE_NR (константа с API 29, jar 28)
                case android.telephony.TelephonyManager.NETWORK_TYPE_LTE: return "LTE";
                case android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP:
                case android.telephony.TelephonyManager.NETWORK_TYPE_HSPA:
                case android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA:
                case android.telephony.TelephonyManager.NETWORK_TYPE_UMTS: return "3G";
                case android.telephony.TelephonyManager.NETWORK_TYPE_EDGE:
                case android.telephony.TelephonyManager.NETWORK_TYPE_GPRS: return "2G";
                case android.telephony.TelephonyManager.NETWORK_TYPE_UNKNOWN: return "—";
                default: return "моб.";
            }
        } catch (Throwable t) { return "—"; }
    }

    // ---- v0.16 (п.8): фото контакта по номеру (READ_CONTACTS) ----
    private void sendContactPhoto(BtLink.Connection peer, String number) {
        if (peer != link.connection() || number.isEmpty()) return;
        try {
            android.net.Uri uri = android.net.Uri.withAppendedPath(
                    android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(number));
            android.database.Cursor c = getContentResolver().query(uri,
                    new String[]{android.provider.ContactsContract.PhoneLookup._ID}, null, null, null);
            long id = -1;
            if (c != null) { if (c.moveToFirst()) id = c.getLong(0); c.close(); }
            Bitmap bmp = null;
            if (id >= 0) {
                android.content.ContentResolver cr = getContentResolver();
                android.net.Uri contactUri = android.content.ContentUris.withAppendedId(
                        android.provider.ContactsContract.Contacts.CONTENT_URI, id);
                java.io.InputStream is = android.provider.ContactsContract.Contacts.openContactPhotoInputStream(cr, contactUri, true);
                if (is != null) { bmp = android.graphics.BitmapFactory.decodeStream(is); is.close(); }
            }
            JSONObject m = new JSONObject().put("t", "contact_photo").put("number", number);
            if (bmp != null) {
                Bitmap sc = scaleArt(bmp);   // 640 пропорционально
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                sc.compress(Bitmap.CompressFormat.JPEG, 85, bos);
                m.put("bmp", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
            }
            link.send(peer, m.toString());   // bmp отсутствует = фото нет (ГУ покажет заглушку)
        } catch (Throwable ignored) {}
    }

    // ---- медиа-сессии телефона: состояние + обложки ----
    private volatile MediaController primary;
    private int playSeq;          // v0.9 (В3): номер воспроизведения для треков без метаданных
    private int lastPlayState = -1;
    private final MediaController.Callback mcCb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata m) { ui.post(() -> sendMedia(false)); }
        @Override public void onPlaybackStateChanged(PlaybackState s) {
            int st = s != null ? s.getState() : -1;
            boolean nowPlaying = st == PlaybackState.STATE_PLAYING;
            boolean wasPlaying = lastPlayState == PlaybackState.STATE_PLAYING;
            lastPlayState = st;
            if (nowPlaying && !wasPlaying) {
                playSeq++;   // v0.9 (В3): старт после паузы/стопа — обложку запрашиваем заново
                ui.post(() -> sendMedia(true));
            } else {
                ui.post(() -> sendMedia(false));
            }
        }
    };

    // ---- v0.15: очередь и «нравится» ЯМ → ГУ ----
    private final YandexMusicController.Listener ymListener = new YandexMusicController.Listener() {
        @Override public void onLog(String line) { log(line); }
        @Override public void onSessionChanged(boolean attached) {
            if (!attached) { sendQueue(); sendLikeState(null); }   // честное пустое состояние
            else { sendQueue(); sendLikeState(ym.liked()); }
        }
        @Override public void onQueueChanged() { sendQueue(); }
        @Override public void onLikedChanged(Boolean liked) { sendLikeState(liked); }
    };

    /** Очередь играющего плейлиста: список + текущий + сколько всего/дальше. */
    private void sendQueue() {
        if (link == null || !link.isConnected() || ym == null) return;
        try {
            List<android.media.session.MediaSession.QueueItem> q = ym.getQueue();
            org.json.JSONArray items = new org.json.JSONArray();
            for (android.media.session.MediaSession.QueueItem it : q) {
                android.media.MediaDescription d = it.getDescription();
                String title = d.getTitle() != null ? d.getTitle().toString() : "";
                String artist = d.getSubtitle() != null ? d.getSubtitle().toString() : "";
                items.put(new JSONObject().put("id", it.getQueueId())
                        .put("title", title).put("artist", artist));
            }
            link.send(new JSONObject().put("t", "queue")
                    .put("items", items)
                    .put("current", ym.currentIndex())
                    .put("total", q.size())
                    .put("upcoming", ym.upcomingCount()));
        } catch (Throwable ignored) {}
    }

    /** «Нравится» текущего трека: true/false, null — приложение не сообщает. */
    private void sendLikeState(Boolean liked) {
        if (link == null || !link.isConnected()) return;
        try {
            link.send(new JSONObject().put("t", "like_state")
                    .put("liked", liked == null ? JSONObject.NULL : liked));
        } catch (Throwable ignored) {}
    }

    /** v0.9 (В3): ключ трека = title|artist|album|MEDIA_ID; всё пусто → номер воспроизведения.
     *  Одинаковые названия двух треков больше не путают обложки. */
    private String trackKey(MediaMetadata m) {
        String title = m != null ? m.getString(MediaMetadata.METADATA_KEY_TITLE) : null;
        String artist = m != null ? m.getString(MediaMetadata.METADATA_KEY_ARTIST) : null;
        String album = m != null ? m.getString(MediaMetadata.METADATA_KEY_ALBUM) : null;
        String mediaId = m != null ? m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) : null;
        boolean empty = (title == null || title.isEmpty()) && (artist == null || artist.isEmpty())
                && (album == null || album.isEmpty()) && (mediaId == null || mediaId.isEmpty());
        if (empty) return "play#" + playSeq;
        return nz(title) + "|" + nz(artist) + "|" + nz(album) + "|" + nz(mediaId);
    }

    private static String nz(String s) { return s != null ? s : ""; }

    private void onSessions(List<MediaController> list) {
        // v0.24: приоритет настроенному музыкальному приложению (Яндекс), а не «что попало играет»
        // (YouTube на домашнем WiFi не должен подменять трек на ГУ).
        String musicPkg = getSharedPreferences("companion", 0).getString("music_pkg", Proto.MUSIC_PKG);
        MediaController pick = null;
        if (list != null) {
            for (MediaController c : list)
                if (musicPkg.equals(c.getPackageName()) && playing(c)) { pick = c; break; }
            if (pick == null)
                for (MediaController c : list)
                    if (musicPkg.equals(c.getPackageName())) { pick = c; break; }
        }
        if (primary != null) { try { primary.unregisterCallback(mcCb); } catch (Throwable ignored) {} }
        primary = pick;
        if (primary != null) { try { primary.registerCallback(mcCb, ui); } catch (Throwable ignored) {} }
        sendMedia(true);
    }

    private static boolean playing(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }

    private void sendMedia(boolean forceArt) {
        if (link == null || !link.isConnected()) return;
        if (primary == null) {
            link.send("{\"t\":\"music\",\"state\":\"paused\",\"title\":\"\",\"artist\":\"\"}");
            return;
        }
        try {
            MediaMetadata m = primary.getMetadata();
            String title = m != null ? m.getString(MediaMetadata.METADATA_KEY_TITLE) : null;
            String artist = m != null ? m.getString(MediaMetadata.METADATA_KEY_ARTIST) : null;
            PlaybackState s = primary.getPlaybackState();
            boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
            String key = trackKey(m);   // v0.9 (В3/В4): ключ трека уходит и в music, и в art
            long durMs = m != null ? m.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0;
            JSONObject msg = new JSONObject().put("t", "music")
                    .put("state", playing ? "playing" : "paused")
                    .put("title", title != null ? title : "")
                    .put("artist", artist != null ? artist : "")
                    .put("key", key);
            if (durMs > 0) msg.put("dur", durMs);   // v0.29 (п.перемотка): ползунок ГУ — абсолютный seek
            if (s != null && s.getPosition() >= 0) {
                double speed = playing ? s.getPlaybackSpeed() : 0;
                long updatedAt = s.getLastPositionUpdateTime();
                long elapsed = updatedAt > 0 ? Math.max(0, android.os.SystemClock.elapsedRealtime() - updatedAt) : 0;
                long position = Math.max(0, s.getPosition() + (long) (elapsed * speed));
                msg.put("pos", durMs > 0 ? Math.min(position, durMs) : position).put("speed", speed);
            }
            link.send(msg);
            // v0.8: новый трек — сброс поиска обложки; уже отправленную не дублируем
            if (!key.equals(artTrackKey)) {
                artTrackKey = key;
                artTries = 0;
                artGaveUp = false;
                ui.removeCallbacks(artRetryRun);
                artRetryPending = false;
                lastArtKey = "";
            }
            if (key.equals(lastArtKey) && !forceArt) return;
            attemptArt(key, forceArt);
        } catch (Throwable ignored) {}
    }

    private String currentTrackKey() {
        if (primary == null) return "";
        return trackKey(primary.getMetadata());
    }

    /** v0.8: одна попытка достать обложку: bitmap метаданных → кэш → фон-загрузка по URI.
     *  v0.9 (В2): ссылки ART_URI / ALBUM_ART_URI / DISPLAY_ICON_URI. */
    private void attemptArt(String key, boolean force) {
        BtLink.Connection peer = link != null ? link.connection() : null;
        if (peer == null || primary == null) return;
        if (key.equals(lastArtKey) && !force) return;
        MediaMetadata m = primary.getMetadata();
        Bitmap art = m != null ? m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) : null;
        if (art == null && m != null) art = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
        if (art == null && m != null) art = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        if (art != null) { sendArt(peer, key, art); return; }
        String uri = m != null ? m.getString(MediaMetadata.METADATA_KEY_ART_URI) : null;
        if (uri == null && m != null) uri = m.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
        if (uri == null && m != null) uri = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI);
        if (uri != null) { loadArtAsync(peer, key, uri); return; }
        scheduleArtRetry(false);   // ссылки ещё нет — Яндекс может отдать её следующим обновлением
    }

    /** v0.9 (В2): разные причины повтора — «ссылки нет» и «ссылка не загрузилась». */
    private void scheduleArtRetry(boolean hadUri) {
        if (artTries >= 3) {
            if (!artGaveUp) {
                artGaveUp = true;
                log("обложка: нет после 3 попыток (" + (hadUri ? "ссылка не грузится" : "ссылки нет") + "): " + artTrackKey);
            }
            return;
        }
        if (artRetryPending) return;
        long[] delays = {1000, 3000, 7000};
        long d = delays[artTries++];
        artRetryPending = true;
        log("обложка: " + (hadUri ? "ссылка не загрузилась" : "ссылки нет") + ", повтор через " + d / 1000 + " с");
        ui.postDelayed(artRetryRun, d);
    }

    /** v0.8: загрузка по URI в фоне (не UI-поток), кэш память+диск. */
    private void loadArtAsync(BtLink.Connection peer, String key, String uri) {
        if (peer == pendingArtPeer && key.equals(pendingArtKey) && uri.equals(pendingArtUri)) return;
        pendingArtPeer = peer;
        pendingArtKey = key;
        pendingArtUri = uri;
        artExec.execute(() -> {
            Bitmap b = artMem.get(uri);
            if (b == null) b = diskGet(uri);
            if (b == null) b = loadArtUri(uri);
            if (b != null) {
                Bitmap scaled = scaleArt(b);   // v0.15: 640 по большей стороне, пропорционально
                artMem.put(uri, scaled);
                diskPut(uri, scaled);
                b = scaled;
            }
            final Bitmap fb = b;
            ui.post(() -> {
                if (peer != pendingArtPeer || !key.equals(pendingArtKey) || !uri.equals(pendingArtUri)) return;
                pendingArtPeer = null;
                if (peer != link.connection() || !key.equals(currentTrackKey())) return;
                if (fb != null) sendArt(peer, key, fb);
                else scheduleArtRetry(true);   // v0.9 (В2): ссылка есть, но не загрузилась
            });
        });
    }

    private void sendArt(BtLink.Connection peer, String key, Bitmap art) {
        if (peer != link.connection()) return;
        try {
            Bitmap scaled = scaleArt(art);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, bos);   // v0.15: q85 (было 70)
            String b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            if (!link.send(peer, new JSONObject().put("t", "art").put("bmp", b64).put("key", key).toString())) return;
            lastArtKey = key;
            log("обложка отправлена: " + key + " (" + scaled.getWidth() + "x" + scaled.getHeight() + ")");
        } catch (Throwable ignored) {}
    }

    /** v0.15: обложка для ГУ — 640 по большей стороне, ПРОПОРЦИОНАЛЬНО (не квадрат).
     *  Было 160×160 q70: на растянутом поле спидометра (~900×660) мыло/квадраты/искажение.
     *  ГУ рисует centerCrop — пропорциональный источник большего размера смотрится чисто. */
    private static Bitmap scaleArt(Bitmap b) {
        if (b == null) return null;
        int w = b.getWidth(), h = b.getHeight();
        int max = Math.max(w, h);
        if (max <= 640) return b;
        float k = 640f / max;
        return Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)), true);
    }

    // ---- v0.8: дисковый кэш обложек (переживает перезапуск, повторно не качаем) ----
    private File artCacheDir() {
        File d = new File(getCacheDir(), "art");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String artFileName(String uri) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] h = md.digest(uri.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : h) sb.append(String.format("%02x", x));
            return sb.toString() + ".jpg";
        } catch (Throwable t) { return uri.hashCode() + ".jpg"; }
    }

    private Bitmap diskGet(String uri) {
        try {
            File f = new File(artCacheDir(), artFileName(uri));
            if (!f.exists()) return null;
            return android.graphics.BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) { return null; }
    }

    private void diskPut(String uri, Bitmap scaled) {
        try {
            File f = new File(artCacheDir(), artFileName(uri));
            FileOutputStream fos = new FileOutputStream(f);
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, fos);
            fos.close();
        } catch (Throwable ignored) {}
    }

    private String lastArtFailKey = "";   // v0.9 (В2): лог отказа — один раз на трек

    /** v0.9 (В2): сначала inJustDecodeBounds, затем inSampleSize до стороны ≥640 px (v0.15) —
     *  большая картинка не декодируется целиком. Отказ логируется со схемой ссылки. */
    private Bitmap loadArtUri(String uri) {
        String scheme = uri.startsWith("content://") ? "content"
                : uri.startsWith("file://") ? "file"
                : uri.startsWith("http") ? "http" : "other";
        try {
            byte[] data;
            java.io.InputStream is;
            if (uri.startsWith("content://")) {
                is = getContentResolver().openInputStream(android.net.Uri.parse(uri));
            } else {
                java.net.URLConnection c = new java.net.URL(uri).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(10000);
                is = c.getInputStream();
            }
            if (is == null) throw new java.io.IOException("поток null");
            data = readAll(is);
            is.close();
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int side = Math.max(o.outWidth, o.outHeight);
            int sample = 1;
            while (side / (sample * 2) >= 640) sample *= 2;   // v0.15: декодируем до ≥640 (было 160)
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            Bitmap b = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (b == null) throw new java.io.IOException("decode null");
            return b;
        } catch (Throwable t) {
            if (!artTrackKey.equals(lastArtFailKey)) {
                lastArtFailKey = artTrackKey;
                log("обложка: не загрузилась (" + scheme + ") " + uri + " — " + t);
            }
            return null;
        }
    }

    private static byte[] readAll(java.io.InputStream is) throws java.io.IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ---- уведомление foreground ----
    private static final int DASH_NOTICE = 2;

    private void showDashNotification(String text, int percent, boolean terminal) {
        Intent intent = new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_SHOW_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(this, DASH_NOTICE, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder notification = new Notification.Builder(this, CH)
                .setContentTitle("Обновление iJoyDash").setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(open).setOnlyAlertOnce(true)
                .setOngoing(!terminal).setAutoCancel(terminal);
        if (!terminal) notification.setProgress(100, Math.max(0, percent), percent < 0);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.notify(DASH_NOTICE, notification.build());
    }

    private Notification buildNotification(String title, String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH, "iJoy Companion", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        // v0.5: тап по уведомлению открывает компаньон
        Intent ci = new Intent(this, MainActivity.class);
        ci.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 0, ci,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT);
        return b.setContentTitle(title).setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true).build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification("iJoy Companion", text));
    }

    @Override public void onDestroy() {
        stopping = true;
        sInstance = null;
        if (linkListener != null) linkListener.run();
        DashUpdateSender update = dashSender;
        dashSender = null;
        if (update != null && !update.done) {
            dashStatus = "Сервис остановлен";
            synchronized (update.lock) {
                update.error = "Сервис остановлен";
                update.lock.notifyAll();
            }
            showDashNotification(dashStatus, -1, true);
        }
        ui.removeCallbacksAndMessages(null);
        journalWorker.removeCallbacksAndMessages(null);
        journalThread.quitSafely();
        clearPeerState();
        if (ym != null) ym.stop();   // v0.15: гасим подписку на сессию ЯМ
        artExec.shutdownNow();   // v0.8: гасим фоновую загрузку обложек
        try { unregisterReceiver(batteryRx); } catch (Throwable ignored) {}
        unregisterReceiver(timeChanged);
        unregisterReceiver(audioChanged);
        if (a2dp != null) BluetoothAdapter.getDefaultAdapter().closeProfileProxy(BluetoothProfile.A2DP, a2dp);
        // v0.30: снимаем системные слушатели (иначе накопление при каждом рестарте сервиса в том же процессе)
        if (msm != null) try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Throwable ignored) {}
        try { if (tm != null && signalListener != null) tm.listen(signalListener, android.telephony.PhoneStateListener.LISTEN_NONE); } catch (Throwable ignored) {}
        if (primary != null) try { primary.unregisterCallback(mcCb); } catch (Throwable ignored) {}
        if (phoneGps != null) phoneGps.stop();   // v0.30: снимаем requestLocationUpdates + GnssStatus
        if (link != null) link.close();
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
