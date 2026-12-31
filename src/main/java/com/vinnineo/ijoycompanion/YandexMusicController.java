package com.vinnineo.ijoycompanion;

// YandexMusicController — компаньон 0.15-companion (класс YM v1), 23.12.2026.
//
// Перенос из прототипа ymproto (0.3.1–0.5, проверено в поле: realme RMX5000, Android 16,
// Яндекс Музыка 2026.12.2) — только то, что в поле подтверждено и не требует включения экрана
// телефона: ОЧЕРЕДЬ (список, текущий трек, сколько дальше, переход к треку по тапу) и «НРАВИТСЯ»
// (состояние трека + поставить/снять). Канал — медиасессия Яндекс Музыки; система отдаёт её только
// слушателю уведомлений, доступ у компаньона уже есть (NotifListener). Без API Яндекса и токена.
//
// Чего здесь нет — потому что в поле НЕ заработало: запуск плейлистов и подборок со стороны,
// перемешивание/повтор, медиатека (список плейлистов — закрыт белым списком ЯМ).
// Автозапуск «Моей волны» ссылкой открывает приложение (включает экран телефона) — остаётся
// в MusicLauncher, в класс не входит.
//
// Класс самостоятельный: конструктор (context, listener, handler), свои подписки на сессию.
// Интеграция в CompanionService — отдельно (экран ГУ ждёт новые сообщения протокола).

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.media.MediaMetadata;
import android.media.Rating;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.provider.Settings;
import android.os.Handler;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

public final class YandexMusicController {

    public static final String PKG = Proto.MUSIC_PKG;   // "ru.yandex.music"
    static final String TAG = "iJoyCompanion";

    /** События. Все вызовы — в потоке handler'а, переданного в конструктор. */
    public interface Listener {
        void onLog(String line);
        void onSessionChanged(boolean attached);
        /** Очередь сменилась или текущий трек переставился: перечитать getQueue()/currentIndex(). */
        void onQueueChanged();
        /** «Нравится» сменилось. null — приложение состояние не сообщает. */
        void onLikedChanged(Boolean liked);
    }

    private final Context ctx;
    private final Handler handler;
    private final Listener listener;

    private MediaSessionManager msm;
    private MediaSessionManager.OnActiveSessionsChangedListener sessionsListener;
    private boolean started;

    private MediaController ctl;
    private PlaybackState state;
    private List<MediaSession.QueueItem> queue;
    private Boolean liked;               // последнее отправленное состояние (чтобы не спамить)
    private int lastSessionsCount = -1;
    private long lastQueueItemId = -1L;    // v0.30: для дедупа onQueueChanged (раньше спамило на каждый buffering)

    private final Runnable rescanTick = new Runnable() {
        @Override public void run() {
            if (!started) return;
            rescan();
            handler.postDelayed(this, 2000);
        }
    };

    private final MediaController.Callback ctlCb = new MediaController.Callback() {
        @Override public void onSessionDestroyed() {
            log("ЯМ: сессия закрыта");
            detachAll();
            listener.onSessionChanged(false);
            rescan();
        }

        @Override public void onMetadataChanged(MediaMetadata m) {
            Boolean now = readLiked(m);
            if (now == null ? liked != null : !now.equals(liked)) {
                liked = now;
                listener.onLikedChanged(now);
            }
        }

        @Override public void onPlaybackStateChanged(PlaybackState s) {
            // v0.30: очередь шлём только при смене activeQueueItemId (раньше — на каждый play/pause/buffering,
            // а это самый pesado-msg протокола: все items + id/title/artist)
            long newId = s != null ? s.getActiveQueueItemId() : -1L;
            boolean queueMoved = newId != lastQueueItemId;
            state = s;
            if (queueMoved) {
                lastQueueItemId = newId;
                listener.onQueueChanged();
            }
        }

        @Override public void onQueueChanged(List<MediaSession.QueueItem> q) {
            queue = q;
            log("ЯМ: очередь " + queueHeader());
            listener.onQueueChanged();
        }
    };

    public YandexMusicController(Context ctx, Listener listener, Handler handler) {
        this.ctx = ctx;
        this.listener = listener;
        this.handler = handler;
    }

    // ------------------------------------------------------------------
    // Доступ и жизнь сессии
    // ------------------------------------------------------------------

    /** Разрешён ли компаньону доступ к уведомлениям (слушатель NotifListener включён в настройках).
     *  Без него систему не отдаёт медиасессии чужих приложений. */
    public boolean hasNotificationAccess() {
        String flat = null;
        try {
            flat = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
        } catch (Throwable ignored) {
        }
        if (flat == null || flat.isEmpty()) return false;
        ComponentName me = listenerComponent();
        return flat.contains(me.flattenToString()) || flat.contains(me.flattenToShortString());
    }

    /** Открыть системные настройки «Доступ к уведомлениям». */
    public boolean openNotificationAccessSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (Throwable t) {
            log("настройки доступа: не открылись — " + t);
            return false;
        }
    }

    private ComponentName listenerComponent() {
        return new ComponentName(ctx.getPackageName(), NotifListener.class.getName());
    }

    /** Начать следить за сессией Яндекс Музыки. Повторные вызовы безопасны.
     *  v0.30: rescanTick ставится ДО проверки hasNotificationAccess — иначе при позднем granting'е
     *  (доступ выдан после старта сервиса) rescan/selfCheck никем не вызываются и очередь/лайк мертвы до рестарта. */
    public void start() {
        if (msm == null) msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        handler.removeCallbacks(rescanTick);
        handler.post(rescanTick);
        if (started) return;
        started = true;
        if (sessionsListener == null) {
            sessionsListener = new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override public void onActiveSessionsChanged(List<MediaController> controllers) {
                    rescan();
                }
            };
            try {
                msm.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent(), handler);
            } catch (Throwable t) {
                log("ЯМ: подписка на сессии не удалась — " + t);
            }
        }
        if (!hasNotificationAccess()) {
            log("ЯМ: доступа к уведомлениям нет — очередь и «нравится» не появятся");
            return;
        }
    }

    /** Прекратить следить. */
    public void stop() {
        if (!started) return;
        started = false;
        handler.removeCallbacks(rescanTick);
        if (msm != null && sessionsListener != null) {
            try {
                msm.removeOnActiveSessionsChangedListener(sessionsListener);
            } catch (Throwable ignored) {
            }
        }
        detachAll();
    }

    /** Есть ли сессия Яндекс Музыки. */
    public boolean isAttached() {
        return ctl != null;
    }

    /** Почему сессии нет — словами, для журнала. */
    public String sessionHint() {
        if (!hasNotificationAccess()) return "нет доступа к уведомлениям";
        if (!started) return "не запущен";
        if (lastSessionsCount == -1) return "сессии ещё не прочитаны";
        if (lastSessionsCount == 0) return "музыка не играет";
        return "играет другое приложение";
    }

    /** Перечитать сессии сейчас. */
    public void rescanNow() {
        rescan();
    }

    private void rescan() {
        if (!started || msm == null || !hasNotificationAccess()) return;
        MediaController found = null;
        List<MediaController> list;
        try {
            list = msm.getActiveSessions(listenerComponent());
        } catch (Throwable t) {
            lastSessionsCount = -1;
            log("ЯМ: активные сессии не читаются — " + t);
            return;
        }
        int n = list.size();
        if (n != lastSessionsCount) {
            lastSessionsCount = n;
            log("ЯМ: активных сессий " + n);
        }
        for (MediaController c : list) {
            if (PKG.equals(c.getPackageName())) {
                found = c;
                break;
            }
        }
        if (found != null && ctl == null) {
            attach(found);
        } else if (found == null && ctl != null) {
            log("ЯМ: сессия исчезла");
            detachAll();
            listener.onSessionChanged(false);
        }
    }

    private void attach(MediaController c) {
        try {
            c.registerCallback(ctlCb, handler);
        } catch (Throwable t) {
            log("ЯМ: подписка не удалась — " + t);
            return;
        }
        ctl = c;
        state = c.getPlaybackState();
        queue = c.getQueue();
        liked = readLiked(c.getMetadata());
        log("ЯМ: сессия подключена | " + queueHeader() + " | нравится: " + likedText(liked));
        listener.onLikedChanged(liked);
        listener.onQueueChanged();
        listener.onSessionChanged(true);
    }

    private void detachAll() {
        if (ctl != null) {
            try {
                ctl.unregisterCallback(ctlCb);
            } catch (Throwable ignored) {
            }
        }
        ctl = null;
        state = null;
        queue = null;
        liked = null;
    }

    /** Диагностика в журнал. */
    public void selfCheck() {
        log("ЯМ: ── самопроверка ──");
        log("ЯМ: доступ к уведомлениям: " + (hasNotificationAccess() ? "есть" : "НЕТ"));
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(PKG, 0);
            log("ЯМ: версия " + pi.versionName + " (" + pi.versionCode + ")");
        } catch (Throwable t) {
            log("ЯМ: не установлена");
        }
        rescan();
        log("ЯМ: итог — сессия " + (ctl != null ? "есть" : "нет (" + sessionHint() + ")"));
        log("ЯМ: ── конец самопроверки ──");
    }

    // ------------------------------------------------------------------
    // Очередь (в поле проверено: приходит целиком для альбомов и плейлистов;
    // у «Моей волны» следующих треков нет — только прошедшие и текущий)
    // ------------------------------------------------------------------

    /** Очередь целиком. Пустой список = очереди нет. */
    public List<MediaSession.QueueItem> getQueue() {
        return queue == null ? new ArrayList<MediaSession.QueueItem>() : queue;
    }

    /** Номер текущего трека в очереди (с нуля) или -1. */
    public int currentIndex() {
        long active = state == null ? -1 : state.getActiveQueueItemId();
        if (queue == null) return -1;
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).getQueueId() == active) return i;
        }
        return -1;
    }

    /** Сколько треков ПОСЛЕ текущего. 0 = следующего нет («Моя волна»). */
    public int upcomingCount() {
        int cur = currentIndex();
        return cur < 0 ? 0 : queue.size() - cur - 1;
    }

    /** Перейти к треку очереди (в поле: переключает мгновенно, экран телефона не нужен). */
    public boolean skipToQueueItem(long queueId) {
        if (ctl == null) {
            log("ЯМ: переход к треку не отправлен — сессии нет (" + sessionHint() + ")");
            return false;
        }
        try {
            ctl.getTransportControls().skipToQueueItem(queueId);
            log("ЯМ: переход к треку id=" + queueId);
            return true;
        } catch (Throwable t) {
            log("ЯМ: переход к треку — сбой: " + t);
            return false;
        }
    }

    /** Строка «сколько всего / дальше / играет» — для журнала и статуса. */
    public String queueHeader() {
        if (!isAttached()) return "очереди нет (" + sessionHint() + ")";
        if (queue == null || queue.isEmpty()) return "очередь пуста";
        return "всего " + queue.size() + ", дальше " + upcomingCount();
    }

    // ------------------------------------------------------------------
    // «Нравится» (в поле проверено: ставится и снимается оценкой-сердечком)
    // ------------------------------------------------------------------

    /** Состояние «нравится» у текущего трека: true/false, null — приложение не сообщает. */
    public Boolean liked() {
        return readLiked(ctl == null ? null : ctl.getMetadata());
    }

    /** Поставить или снять «нравится». Экран телефона не нужен. */
    public boolean setLiked(boolean value) {
        if (ctl == null) {
            log("ЯМ: «нравится» не отправлено — сессии нет (" + sessionHint() + ")");
            return false;
        }
        try {
            ctl.getTransportControls().setRating(Rating.newHeartRating(value));
            log("ЯМ: нравится=" + value + " отправлено");
            return true;
        } catch (Throwable t) {
            log("ЯМ: «нравится» — сбой: " + t);
            return false;
        }
    }

    /** Переключить «нравится». */
    public boolean toggleLike() {
        Boolean cur = liked();
        return setLiked(cur == null || !cur);
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    /** Оценка из метаданных: heart «выбрано» = true, «не выбрано» = false, ключа нет = null. */
    private static Boolean readLiked(MediaMetadata m) {
        if (m == null || !m.containsKey(MediaMetadata.METADATA_KEY_USER_RATING)) return null;
        try {
            Rating r = m.getRating(MediaMetadata.METADATA_KEY_USER_RATING);
            if (r == null || r.getRatingStyle() != Rating.RATING_HEART) return null;
            return r.isRated() && r.hasHeart();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String likedText(Boolean liked) {
        return liked == null ? "не сообщается" : liked ? "да" : "нет";
    }

    private void log(String msg) {
        Log.d(TAG, msg);
        listener.onLog(msg);
    }
}
