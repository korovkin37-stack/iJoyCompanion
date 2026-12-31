package com.vinnineo.ijoycompanion;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.util.List;
import java.util.function.BooleanSupplier;

/** Запускает выбранный плеер и ждёт подтверждения воспроизведения от его медиасессии. */
public final class MusicLauncher {
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static Runnable pending;
    private static String pendingPackage;
    private static BooleanSupplier pendingRoute;
    private MusicLauncher() {}

    private static boolean launch(Context ctx, String pkg) {
        try {
            // v0.4: приложение музыки выбирается в настройках (по умолчанию Яндекс.Музыка)
            PackageManager pm = ctx.getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) {
                // v0.29: «только запуск музыки» — приложение есть, но launcher-активности нет
                // (или она не exported). Ищем ACTION_MAIN/CATEGORY_LAUNCHER по пакету и стартуем явно.
                Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                main.setPackage(pkg);
                List<ResolveInfo> rr = pm.queryIntentActivities(main, 0);
                if (!rr.isEmpty()) {
                    i = new Intent(main);
                    i.setComponent(new ComponentName(pkg, rr.get(0).activityInfo.name));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
            }
            if (i == null) { CompanionService.log("музыка: нет launch-интента " + pkg); return false; }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            CompanionService.log("музыка: запрошен запуск " + pkg);
            return true;
        } catch (Throwable t) {
            CompanionService.log("музыка FAIL: " + t);
            return false;
        }
    }

    private static MediaController findSession(Context ctx, String pkg) {
        try {
            MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) {
                List<MediaController> sessions = msm.getActiveSessions(new ComponentName(ctx, NotifListener.class));
                MediaController match = null;
                for (MediaController c : sessions) {
                    if (!pkg.equals(c.getPackageName())) continue;
                    if (state(c) == PlaybackState.STATE_PLAYING) return c;
                    if (match == null) match = c;
                }
                return match;
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    private static int state(MediaController c) {
        PlaybackState s = c != null ? c.getPlaybackState() : null;
        return s != null ? s.getState() : PlaybackState.STATE_NONE;
    }

    private static void sendPlayKey(Context ctx, String pkg) {
        try {
            for (int action : new int[]{KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
                Intent key = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg);
                key.putExtra(Intent.EXTRA_KEY_EVENT, new KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PLAY));
                ctx.sendOrderedBroadcast(key, null);
            }
        } catch (Throwable ignored) {}
    }

    public static void launchAndPlay(Context ctx) {
        launchAndPlay(ctx, null);
    }

    static void launchAndPlay(Context ctx, BooleanSupplier ready) {
        Context app = ctx.getApplicationContext();
        if (Looper.myLooper() == ui.getLooper()) start(app, ready);
        else ui.post(() -> start(app, ready));
    }

    private static void start(Context ctx, BooleanSupplier ready) {
        if (ready != null && !ready.getAsBoolean()) return;
        String pkg = ctx.getSharedPreferences("companion", 0).getString("music_pkg", Proto.MUSIC_PKG);
        if (pending != null && pkg.equals(pendingPackage)
                && (pendingRoute == null || (ready != null && pendingRoute.getAsBoolean()))) return;
        if (pending != null) ui.removeCallbacks(pending);
        pending = null;
        pendingRoute = null;
        MediaController session = findSession(ctx, pkg);
        int playbackState = state(session);
        if (playbackState == PlaybackState.STATE_PLAYING) return;
        if (playbackState == PlaybackState.STATE_NONE || playbackState == PlaybackState.STATE_STOPPED
                || playbackState == PlaybackState.STATE_ERROR) {
            launch(ctx, pkg);
        }
        long start = SystemClock.elapsedRealtime();
        pendingPackage = pkg;
        pendingRoute = ready;
        pending = new Runnable() {
            long nextPlay;
            boolean keySent;

            @Override public void run() {
                if (ready != null && !ready.getAsBoolean()) {
                    pending = null;
                    pendingRoute = null;
                    return;
                }
                MediaController controller = findSession(ctx, pkg);
                int playback = state(controller);
                long now = SystemClock.elapsedRealtime();
                if (playback == PlaybackState.STATE_PLAYING || now - start >= 18_000) {
                    pending = null;
                    pendingRoute = null;
                    CompanionService.log(playback == PlaybackState.STATE_PLAYING
                            ? "музыка: воспроизведение подтверждено " + pkg
                            : "музыка: " + (controller == null ? "нет медиасессии " : "плеер не начал воспроизведение ") + pkg);
                    return;
                }
                if (controller != null && now >= nextPlay && playback != PlaybackState.STATE_BUFFERING
                        && playback != PlaybackState.STATE_CONNECTING) {
                    nextPlay = now + 2500;
                    try { controller.getTransportControls().play(); }
                    catch (RuntimeException e) { CompanionService.log("музыка: Play не отправлен " + pkg); }
                } else if (controller == null && !keySent && now - start >= 3500) {
                    keySent = true;
                    sendPlayKey(ctx, pkg);
                }
                ui.postDelayed(this, 700);
            }
        };
        ui.postDelayed(pending, session == null ? 700 : 0);
    }
}
