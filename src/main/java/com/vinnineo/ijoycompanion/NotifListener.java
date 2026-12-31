package com.vinnineo.ijoycompanion;

import android.app.Notification;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/** Слушатель уведомлений телефона → пересылка на ГУ через CompanionService.
 *  v0.7: ГУ может удалить конкретное уведомление / все — гасим их и на телефоне.
 *  v0.30: forward() → boolean (не помечаем forwarded при мёртвом линке); дедуп репостов по хэшу контента. */
public class NotifListener extends NotificationListenerService {
    private static volatile NotifListener sInstance;
    // v0.9 (В8): ключи пересланных на ГУ уведомлений — удаляем ТОЛЬКО их,
    // «УДАЛИТЬ ВСЕ» на ГУ не стирает уведомления приложений не из списка отправителей
    private static final java.util.Set<String> forwarded =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    // v0.30: хэши контента по ключу — репост того же уведомления (progress/обновление текста) не спамим заново
    private static final java.util.Map<String, String> contentHash =
            java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    @Override public void onListenerConnected() { sInstance = this; }
    @Override public void onListenerDisconnected() { sInstance = null; }

    /** Удалить одно уведомление на телефоне (запрос с ГУ) — только если оно пересылалось. */
    public static void cancelOne(String key) {
        NotifListener l = sInstance;
        if (l == null || key == null || key.isEmpty()) return;
        if (!forwarded.contains(key)) {
            CompanionService.log("удаление с ГУ: уведомление не пересылалось — не трогаем");
            return;
        }
        try {
            l.cancelNotification(key);
            forwarded.remove(key);   // v0.30: remove после успешного cancel (иначе при гонке ключ теряется)
            contentHash.remove(key);
            CompanionService.log("уведомление удалено на телефоне (запрос ГУ)");
        } catch (Throwable t) { CompanionService.log("cancelNotification FAIL: " + t); }
    }

    /** Удалить все ПЕРЕСЛАННЫЕ уведомления на телефоне (запрос с ГУ). */
    public static void cancelAll() {
        NotifListener l = sInstance;
        if (l == null) return;
        int n = 0;
        for (String key : new java.util.ArrayList<>(forwarded)) {
            try { l.cancelNotification(key); n++; } catch (Throwable ignored) {}
            forwarded.remove(key);
            contentHash.remove(key);
        }
        CompanionService.log("удалены пересланные уведомления на телефоне: " + n + " (запрос ГУ)");
    }

    // v0.19 (п.2): навигационные подсказки (Я.Навигатор / 2ГИС / Google Maps) → ГУ на главную
    private static final java.util.Set<String> NAV_PKGS = new java.util.HashSet<>(java.util.Arrays.asList(
            "ru.yandex.yandexnavi", "ru.dublgis.dgismobile", "com.google.android.apps.maps"));

    private static boolean isNav(StatusBarNotification sbn, Notification n) {
        return NAV_PKGS.contains(sbn.getPackageName())
                || Notification.CATEGORY_NAVIGATION.equals(n.category);
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            // v0.19 (п.2): навигация — отдельный поток подсказок (ongoing, не обычные уведомления)
            if (isNav(sbn, n)) {
                CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
                CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
                JSONObject msg = new JSONObject();
                msg.put("t", "nav");
                msg.put("pkg", sbn.getPackageName());
                msg.put("title", title != null ? title.toString() : "");
                msg.put("text", text != null ? text.toString() : "");
                Bitmap bm = navIcon(n, sbn.getPackageName());
                if (bm != null) {
                    try {
                        Bitmap sc = Bitmap.createScaledBitmap(bm, 48, 48, true);
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        sc.compress(Bitmap.CompressFormat.PNG, 90, bos);
                        msg.put("icon", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
                    } catch (Throwable ignored) {}
                }
                CompanionService.forward(msg);
                return;
            }
            // v0.3: не шлём постоянные/фоновые (VPN-скорость, плеер) и сводки групп
            if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
            if ((n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) return;
            if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
            // v0.3: только от выбранных приложений (как в часах)
            String pkg = sbn.getPackageName();
            java.util.Set<String> allowed = getSharedPreferences("companion", 0)
                    .getStringSet("notif_apps", null);
            if (allowed == null || !allowed.contains(pkg)) return;
            CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
            // v0.30: дедуп репостов — progress/обновление текста того же уведомления не шлём заново
            String key = sbn.getKey();
            String hash = Integer.toHexString((title != null ? title.toString() : "").hashCode() * 31
                    + (text != null ? text.toString() : "").hashCode());
            String oldHash = contentHash.get(key);
            if (hash.equals(oldHash)) return;   // контент не изменился — это репост, не новое уведомление
            JSONObject msg = new JSONObject();
            msg.put("t", "notif");
            msg.put("id", key);
            msg.put("pkg", pkg);
            msg.put("title", title != null ? title.toString() : "");
            msg.put("text", text != null ? text.toString() : "");
            msg.put("ts", sbn.getPostTime());
            // v0.6: имя приложения + иконка (на ГУ пакета нет — иконку шлём bitmap'ом)
            android.content.pm.PackageManager pm = getPackageManager();
            String appLabel = pkg;
            try { appLabel = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); } catch (Throwable ignored) {}
            msg.put("app", appLabel);
            try {
                Bitmap bm = drawableToBitmap(pm.getApplicationIcon(pkg));
                Bitmap sc = Bitmap.createScaledBitmap(bm, 48, 48, true);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                sc.compress(Bitmap.CompressFormat.PNG, 90, bos);
                msg.put("icon", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
            } catch (Throwable ignored) {}
            boolean sent = CompanionService.forward(msg);
            if (sent) {
                forwarded.add(key);   // v0.9 (В8): помечаем пересланное
                contentHash.put(key, hash);   // v0.30: хэш контента для дедупа репостов
                CompanionService.log("уведомление → ГУ: " + appLabel + " · " + (title != null ? title : ""));
            }
        } catch (Throwable ignored) {}
    }

    /** v0.22: иконка манёвра навигации. largeIcon (часто манёвр) → smallIcon контекстом
     *  пакета навигации (чужой drawable не грузится контекстом компаньона) → иконка приложения. */
    private Bitmap navIcon(Notification n, String pkg) {
        try {
            if (n.getLargeIcon() != null) {
                Drawable ld = n.getLargeIcon().loadDrawable(this);
                if (ld instanceof BitmapDrawable) return ((BitmapDrawable) ld).getBitmap();
                if (ld != null) return drawableToBitmap(ld);
            }
        } catch (Throwable ignored) {}
        try {
            android.content.Context pc = createPackageContext(pkg, 0);
            Drawable d = n.getSmallIcon().loadDrawable(pc);
            if (d != null) return drawableToBitmap(d);
        } catch (Throwable ignored) {}
        try { return drawableToBitmap(getPackageManager().getApplicationIcon(pkg)); }
        catch (Throwable t) { return null; }
    }

    public static Bitmap drawableToBitmap(Drawable d) {
        if (d instanceof BitmapDrawable) return ((BitmapDrawable) d).getBitmap();
        int w = Math.max(1, d.getIntrinsicWidth()), h = Math.max(1, d.getIntrinsicHeight());
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, w, h);
        d.draw(c);
        return b;
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        try {
            String key = sbn.getKey();
            contentHash.remove(key);   // v0.30: чистим хэш
            // v0.19 (п.2): навигация снята — гасим подсказку на ГУ
            if (isNav(sbn, sbn.getNotification())) {
                CompanionService.forward(new JSONObject().put("t", "nav_rm"));
                return;
            }
            boolean was = forwarded.remove(key);   // v0.9 (В8): ушло с телефона — больше не наше
            // v0.30: notif_rm шлём только если уведомление реально было переслано (иначе флудим канал)
            if (was) {
                JSONObject msg = new JSONObject();
                msg.put("t", "notif_rm");
                msg.put("id", key);
                CompanionService.forward(msg);
            }
        } catch (Throwable ignored) {}
    }
}
