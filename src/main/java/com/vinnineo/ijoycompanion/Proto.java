package com.vinnineo.ijoycompanion;

import org.json.JSONObject;

import java.util.UUID;

/** Протокол телефон↔ГУ: JSON-строки через BT SPP. UUID общий с сервером на ГУ. */
public final class Proto {
    // Стандартный SPP UUID — одинаковый на телефоне (клиент) и ГУ (сервер).
    public static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    public static final String SERVICE_NAME = "iJoyLink";
    public static final String MUSIC_PKG = "ru.yandex.music";   // Яндекс.Музыка (приоритет)

    private Proto() {}

    public static String obj(String t) {
        try { return new JSONObject().put("t", t).toString(); }
        catch (Exception e) { return "{\"t\":\"" + t + "\"}"; }
    }

    public static JSONObject parse(String line) {
        try { return new JSONObject(line); } catch (Exception e) { return null; }
    }
}
