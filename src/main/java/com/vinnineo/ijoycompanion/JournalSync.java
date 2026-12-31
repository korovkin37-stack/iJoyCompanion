package com.vinnineo.ijoycompanion;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Индекс и детали поездок. Очередь, ответы и сохранение обрабатываются в потоке журнала. */
final class JournalSync {
    private static final int RECENT_LIMIT = 20;
    private static final int CACHE_LIMIT = 25;
    private static final long RESPONSE_TIMEOUT_MS = 15_000;

    private final SharedPreferences cache;
    private final Handler worker;
    private final BtLink link;
    private final Consumer<String> changed;
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private final LinkedHashSet<String> recent = new LinkedHashSet<>();
    private final LinkedHashSet<String> requested = new LinkedHashSet<>();
    private final ConcurrentHashMap<String, String> failures = new ConcurrentHashMap<>();
    private final Runnable indexTimeout = this::sendIndexRequest;
    private final Runnable detailTimeout = this::sendDetailRequest;
    private BtLink.Connection connection;
    private volatile JSONArray index;
    private volatile String indexStatus;
    private String priority;
    private String inFlight;
    private int indexAttemptsLeft;
    private int detailAttemptsLeft;

    JournalSync(Context context, Handler worker, BtLink link, Consumer<String> changed) {
        cache = cache(context);
        index = cachedIndex(context);
        this.worker = worker;
        this.link = link;
        this.changed = changed;
    }

    void connected(BtLink.Connection source) {
        reset();
        connection = source;
        refreshIndex();
        changed.accept(null);
    }

    void disconnected() {
        reset();
        changed.accept(null);
    }

    private void reset() {
        connection = null;
        priority = null;
        inFlight = null;
        pending.clear();
        recent.clear();
        requested.clear();
        failures.clear();
        indexStatus = null;
        worker.removeCallbacks(indexTimeout);
        worker.removeCallbacks(detailTimeout);
    }

    private boolean isConnected() {
        return connection != null && link.connection() == connection;
    }

    void refreshIndex() {
        if (!isConnected()) return;
        worker.removeCallbacks(indexTimeout);
        indexStatus = "Обновляем список поездок…";
        failures.clear();
        indexAttemptsLeft = 2;
        sendIndexRequest();
    }

    private void sendIndexRequest() {
        if (!isConnected()) return;
        if (indexAttemptsLeft == 0) {
            indexStatus = index == null ? "ГУ не прислало журнал."
                    : "ГУ не обновило список. Показаны сохранённые поездки.";
            changed.accept(null);
            return;
        }
        indexAttemptsLeft--;
        link.send(connection, Proto.obj("trips_req"));
        worker.postDelayed(indexTimeout, RESPONSE_TIMEOUT_MS);
    }

    void receiveIndex(BtLink.Connection source, JSONArray list) {
        if (source != connection || list == null) return;
        worker.removeCallbacks(indexTimeout);
        indexStatus = null;
        index = list;
        cache.edit().putString("index", list.toString())
                .putLong("sync", System.currentTimeMillis()).apply();
        pending.clear();
        recent.clear();
        // ГУ передаёт индекс от старых поездок к новым.
        for (int i = list.length() - 1; i >= 0 && recent.size() < RECENT_LIMIT; i--) {
            JSONObject row = list.optJSONObject(i);
            String id = row == null ? "" : row.optString("id");
            if (id.isEmpty() || !recent.add(id)) continue;
            if (!id.equals(inFlight) && !failures.containsKey(id)
                    && !isComplete(readTrip(cache, id))) pending.addLast(id);
        }
        requestNext();
        changed.accept(null);
    }

    void prioritize(String id, boolean retry) {
        if (!isConnected() || id == null || id.isEmpty() || isComplete(readTrip(cache, id))) return;
        boolean retrying = retry && failures.remove(id) != null;
        if (id.equals(inFlight) || failures.containsKey(id)) return;
        priority = id;
        requestNext();
        if (retrying) changed.accept(id);
    }

    private void requestNext() {
        if (!isConnected() || inFlight != null) return;
        if (priority != null) {
            inFlight = priority;
            pending.remove(priority);
            priority = null;
        } else {
            inFlight = pending.pollFirst();
        }
        if (inFlight == null) return;
        detailAttemptsLeft = 2;
        sendDetailRequest();
    }

    private void sendDetailRequest() {
        if (!isConnected() || inFlight == null) return;
        if (CompanionService.isDashBusy()) {
            // Длинный ответ с графиком не задерживает подтверждения обновления дашборда.
            worker.postDelayed(detailTimeout, 3_000);
            return;
        }
        if (detailAttemptsLeft == 0) {
            finishDetail("ГУ не ответило. Попробуйте обновить поездку.");
            return;
        }
        detailAttemptsLeft--;
        boolean sent;
        try {
            sent = link.send(connection, new JSONObject().put("t", "trip_req").put("id", inFlight).toString());
        } catch (org.json.JSONException e) {
            finishDetail("Не удалось запросить поездку.");
            return;
        }
        if (sent) requested.add(inFlight);
        worker.postDelayed(detailTimeout, sent ? RESPONSE_TIMEOUT_MS : 1_000);
    }

    void receiveDetail(BtLink.Connection source, JSONObject detail) {
        if (source != connection) return;
        String id = detail.optString("id");
        if (!requested.contains(id)) return;
        if (isComplete(detail)) {
            saveTrip(id, detail);
            requested.remove(id);
            failures.remove(id);
            pending.remove(id);
            if (id.equals(priority)) priority = null;
            if (id.equals(inFlight)) finishDetail(null);
            else changed.accept(id);
        } else if (id.equals(inFlight) && detail.optBoolean("missing")) {
            requested.remove(id);
            finishDetail("Поездка не найдена на ГУ.");
        }
        // Неполный ответ не затирает кэш и оставляет повтор по таймеру.
    }

    private void finishDetail(String failure) {
        worker.removeCallbacks(detailTimeout);
        String id = inFlight;
        if (failure != null) failures.put(id, failure);
        inFlight = null;
        requestNext();
        changed.accept(id);
    }

    private void saveTrip(String id, JSONObject detail) {
        JSONArray previous = parseArray(cache.getString("ids", null));
        LinkedHashSet<String> keep = new LinkedHashSet<>();
        keep.add(id);
        // Ручное открытие старой поездки не вытесняет детали недавних поездок.
        for (String recentId : recent) {
            if (cache.contains("trip_" + recentId)) keep.add(recentId);
        }
        SharedPreferences.Editor edit = cache.edit().putString("trip_" + id, detail.toString());
        if (previous != null) {
            for (int i = 0; i < previous.length(); i++) {
                String old = previous.optString(i);
                if (old.isEmpty() || keep.contains(old)) continue;
                if (keep.size() < CACHE_LIMIT) keep.add(old);
                else edit.remove("trip_" + old);
            }
        }
        edit.putString("ids", new JSONArray(keep).toString()).apply();
    }

    JSONArray index() { return index; }

    String indexStatus() { return indexStatus; }

    String failure(String id) { return failures.get(id); }

    static boolean isComplete(JSONObject trip) {
        if (trip == null || trip.optBoolean("missing")) return false;
        JSONArray times = trip.optJSONArray("tArr");
        JSONArray speeds = trip.optJSONArray("vArr");
        if (times == null || speeds == null || times.length() == 0 || times.length() != speeds.length()) return false;
        int samples = trip.optInt("samples", -1);
        return samples < 0 || times.length() == samples;
    }

    private static SharedPreferences cache(Context context) {
        return context.getSharedPreferences("journal", Context.MODE_PRIVATE);
    }

    private static JSONArray parseArray(String value) {
        if (value == null) return null;
        try { return new JSONArray(value); }
        catch (org.json.JSONException ignored) { return null; }
    }

    static JSONArray cachedIndex(Context context) {
        return parseArray(cache(context).getString("index", null));
    }

    static long syncTime(Context context) { return cache(context).getLong("sync", 0); }

    static JSONObject cachedTrip(Context context, String id) {
        return readTrip(cache(context), id);
    }

    private static JSONObject readTrip(SharedPreferences prefs, String id) {
        String value = prefs.getString("trip_" + id, null);
        if (value == null) return null;
        try { return new JSONObject(value); }
        catch (org.json.JSONException ignored) { return null; }
    }
}
