package com.vinnineo.ijoycompanion;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Set;

/** Экран настройки компаньона: выбор ГУ, доступ к уведомлениям, запуск музыки. */
public class MainActivity extends Activity {
    private static final int REQ_CDM = 1001;
    private static final int HOME = 0, CLIMATE = 1, JOURNAL = 2, SETTINGS = 3;
    private static final int[][] DISCLOSURES = {
            {R.id.b_wheel_section, R.id.wheel_content},
            {R.id.b_comfort_section, R.id.comfort_content},
            {R.id.b_dash_section, R.id.dash_content},
            {R.id.b_diagnostics_section, R.id.diagnostics_content}
    };
    private SharedPreferences prefs;
    private TextView status, deviceSummary, hdrConnection;
    private Button pick, connect, notif, apps, music;

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == 42) CompanionService.refreshPhoneGps();
    }

    /** v0.23: собственная версия компаньона (versionName из манифеста). */
    private String ownVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Throwable t) { return "?"; }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        ((TextView) findViewById(R.id.companion_version)).setText("iJoy Companion " + ownVersion());
        // v0.26: runtime-разрешение геолокации — без него телефон-GPS не работает (канал молчит)
        String entryAction = getIntent().getAction();
        if (!Intent.ACTION_VIEW.equals(entryAction) && !Intent.ACTION_SEND.equals(entryAction)
                && checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION,
                    android.Manifest.permission.ACCESS_COARSE_LOCATION}, 42);
        }
        prefs = getSharedPreferences("companion", 0);
        status = findViewById(R.id.status);
        deviceSummary = findViewById(R.id.device_summary);
        hdrConnection = findViewById(R.id.hdr_connection);
        pick = findViewById(R.id.b_pick);
        notif = findViewById(R.id.b_notif);
        music = findViewById(R.id.b_music);
        connect = findViewById(R.id.b_connect);
        pick.setOnClickListener(v -> pickDevices());
        notif.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
            catch (Throwable ignored) {}
        });
        music.setOnClickListener(v -> pickMusic());   // v0.4: выбор приложения музыки
        Button play = findViewById(R.id.b_play);
        play.setOnClickListener(v -> {                 // v0.6: ручной запуск музыки (v0.30: launchAndPlay вместо launch+play)
            MusicLauncher.launchAndPlay(this);
            android.widget.Toast.makeText(this, "Музыка запускается…", android.widget.Toast.LENGTH_SHORT).show();
        });
        connect.setOnClickListener(v -> connectNow());
        apps = findViewById(R.id.b_apps);
        Button test = findViewById(R.id.b_test);
        Button log = findViewById(R.id.b_log);
        apps.setOnClickListener(v -> pickApps());
        log.setOnClickListener(v -> startActivity(new Intent(this, LogActivity.class)));
        test.setOnClickListener(v -> {
            boolean ok = CompanionService.sendTest();
            android.widget.Toast.makeText(this,
                    ok ? "Тест отправлен на ГУ" : "Нет связи с ГУ — подключись", android.widget.Toast.LENGTH_SHORT).show();
        });
        wireCfg();   // v0.7: настройки ГУ по линку
        wireClimate();   // v0.11: вкладка КЛИМАТ
        wireJournal();   // v0.14: вкладка ЖУРНАЛ
        wireMaintenance();
        wireTabs();
        Button cfgGet = findViewById(R.id.b_cfg_get);
        cfgGet.setOnClickListener(v -> {
            boolean ok = CompanionService.requestCfg();
            android.widget.Toast.makeText(this, ok ? "Запрос отправлен" : "Нет связи с ГУ",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        refresh();
        if (b != null) {
            journalSelectedId = b.getString("journalTrip");
            dashPanel.restore(b);
            for (int[] section : DISCLOSURES) {
                setExpanded(section[0], section[1], b.getBoolean("expanded_" + section[1]));
            }
            showTab(Math.max(HOME, Math.min(SETTINGS, b.getInt("activeTab"))));
        } else if (!openDashIntent(getIntent())) {
            maybeExemptBattery();   // v0.2: просим не убивать в фоне (иначе обложки/уведомления прерываются)
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openDashIntent(intent);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("activeTab", activeTab);
        state.putString("journalTrip", journalSelectedId);
        for (int[] section : DISCLOSURES) {
            state.putBoolean("expanded_" + section[1], findViewById(section[1]).getVisibility() == View.VISIBLE);
        }
        dashPanel.save(state);
    }

    @Override protected void onDestroy() {
        if (dashPanel != null) dashPanel.destroy();
        super.onDestroy();
    }

    private final View[] pages = new View[4];
    private final View[] tabs = new View[4];
    private final TextView[] tabLabs = new TextView[4];
    private TextView dbgStatus;
    private int activeTab = HOME;

    private void wireTabs() {
        int[] pageIds = {R.id.page_status, R.id.page_climate, R.id.page_journal, R.id.page_settings};
        int[] labIds = {R.id.tab_lab_0, R.id.tab_lab_1, R.id.tab_lab_2, R.id.tab_lab_3};
        int[] tabIds = {R.id.tab_0, R.id.tab_1, R.id.tab_2, R.id.tab_3};
        for (int i = 0; i < pages.length; i++) {
            final int idx = i;
            pages[i] = findViewById(pageIds[i]);
            tabs[i] = findViewById(tabIds[i]);
            tabLabs[i] = findViewById(labIds[i]);
            tabs[i].setContentDescription(tabLabs[i].getText());
            tabs[i].setOnClickListener(v -> showTab(idx));
        }
        showTab(HOME);
    }

    private static final int REQ_THEME = 71;

    private void wireMaintenance() {
        dbgStatus = findViewById(R.id.dbg_status);
        dashPanel = new DashUpdatePanel(this);
        findViewById(R.id.b_theme).setOnClickListener(v -> pickTheme());
        for (int[] section : DISCLOSURES) wireDisclosure(section[0], section[1]);
    }

    private void wireDisclosure(int buttonId, int contentId) {
        setExpanded(buttonId, contentId, false);
        findViewById(buttonId).setOnClickListener(v ->
                setExpanded(buttonId, contentId, findViewById(contentId).getVisibility() != View.VISIBLE));
    }

    private void setExpanded(int buttonId, int contentId, boolean expanded) {
        findViewById(contentId).setVisibility(expanded ? View.VISIBLE : View.GONE);
        Button button = findViewById(buttonId);
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                expanded ? R.drawable.ic_collapse : R.drawable.ic_expand, 0);
        button.setCompoundDrawablePadding(dp(6));
        button.setContentDescription(button.getText() + (expanded ? ", раскрыто" : ", свёрнуто"));
    }

    private void pickTheme() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_THEME);
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "Не открылся выбор файла", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private DashUpdatePanel dashPanel;
    static final String ACTION_SHOW_UPDATE = "com.vinnineo.ijoycompanion.SHOW_UPDATE";

    private boolean huHasCap(String cap) {
        return CompanionService.isLinkUp() && CompanionService.hasCap(CompanionService.lastHello, cap);
    }

    private boolean openDashIntent(Intent intent) {
        if (intent == null || (!ACTION_SHOW_UPDATE.equals(intent.getAction()) && !dashPanel.handleIntent(intent))) {
            return false;
        }
        showTab(SETTINGS);
        setExpanded(R.id.b_dash_section, R.id.dash_content, true);
        View heading = findViewById(R.id.b_dash_section);
        heading.post(() -> heading.requestRectangleOnScreen(
                new android.graphics.Rect(0, 0, heading.getWidth(),
                        heading.getHeight() + findViewById(R.id.dash_content).getHeight()), true));
        return true;
    }

    private void refreshDashHint() {
        if (dashPanel != null) dashPanel.refresh();
        if (dbgStatus != null) {
            dbgStatus.setText("Сервис: " + (CompanionService.isAlive() ? "запущен" : "не запущен")
                    + "\nСвязь с ГУ: " + (CompanionService.isLinkUp() ? "есть" : "нет")
                    + "\nДоступ к уведомлениям: " + (isNotifEnabled() ? "есть" : "нет"));
        }
    }

    private void showTab(int idx) {
        activeTab = idx;
        for (int i = 0; i < pages.length; i++) {
            boolean selected = i == idx;
            pages[i].setVisibility(selected ? View.VISIBLE : View.GONE);
            tabs[i].setSelected(selected);
            tabLabs[i].setTextColor(getColor(selected ? R.color.text : R.color.dim));
        }
        hdrConnection.setVisibility(idx == HOME ? View.GONE : View.VISIBLE);
        if (idx == CLIMATE) refreshClim();
        if (idx == JOURNAL) {
            CompanionService.requestTrip(journalSelectedId, false);
            refreshJournal();
        }
    }

    // ================= v0.11: вкладка КЛИМАТ =================

    private TextView climHint, climStates, climTemp, climFan;
    private Button bTempM, bTempP, bFanM, bFanP, bDir;
    private Switch bAc, bAuto, bRecirc, bFront, bHeat, bPower;
    private boolean applyingSwitchState;

    private void wireClimate() {
        climHint = findViewById(R.id.clim_hint);
        climStates = findViewById(R.id.clim_states);
        climTemp = findViewById(R.id.clim_temp);
        climFan = findViewById(R.id.clim_fan);
        bTempM = findViewById(R.id.b_temp_minus);
        bTempP = findViewById(R.id.b_temp_plus);
        bFanM = findViewById(R.id.b_fan_minus);
        bFanP = findViewById(R.id.b_fan_plus);
        bAc = findViewById(R.id.b_clim_ac);
        bAuto = findViewById(R.id.b_clim_auto);
        bRecirc = findViewById(R.id.b_clim_recirc);
        bFront = findViewById(R.id.b_clim_front);
        bHeat = findViewById(R.id.b_clim_heat);
        bDir = findViewById(R.id.b_clim_dir);
        bPower = findViewById(R.id.b_clim_power);
        bTempM.setOnClickListener(v -> climCmd("temp-"));
        bTempP.setOnClickListener(v -> climCmd("temp+"));
        bFanM.setOnClickListener(v -> climCmd("fan-"));
        bFanP.setOnClickListener(v -> climCmd("fan+"));
        bindSwitch(bAc, checked -> climCmd("ac"));
        bindSwitch(bAuto, checked -> climCmd("auto"));
        bindSwitch(bRecirc, checked -> climCmd("recirc"));
        bindSwitch(bFront, checked -> climCmd("front"));
        bindSwitch(bHeat, checked -> climCmd("heat"));
        bindSwitch(bPower, checked -> climCmd("power"));
        bDir.setOnClickListener(v -> climCmd("dir"));
        refreshClim();
    }

    private void bindSwitch(Switch toggle, java.util.function.Consumer<Boolean> action) {
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (applyingSwitchState || !button.isEnabled()) return;
            // Даже при перетаскивании ползунка показываем последнее состояние, присланное ГУ.
            setConfirmedChecked(toggle, !checked);
            action.accept(checked);
        });
    }

    private void setConfirmedChecked(Switch toggle, boolean checked) {
        applyingSwitchState = true;
        try {
            toggle.setChecked(checked);
        } finally {
            applyingSwitchState = false;
        }
    }

    private void renderSwitch(Switch toggle, org.json.JSONObject state, String key, boolean enabled) {
        toggle.setEnabled(enabled);
        setConfirmedChecked(toggle, state != null && state.optBoolean(key));
    }

    private void climCmd(String op) {
        if (!CompanionService.sendClim(op)) {
            android.widget.Toast.makeText(this, "Нет связи с ГУ — подключись", android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshClim() {
        boolean up = CompanionService.isLinkUp();
        org.json.JSONObject c = up ? CompanionService.lastClim : null;
        boolean ctrl = c != null && c.optBoolean("ctrl");
        for (Button b : new Button[]{bTempM, bTempP, bFanM, bFanP, bDir}) b.setEnabled(ctrl);
        renderSwitch(bAc, c, "ac", ctrl);
        renderSwitch(bAuto, c, "auto", ctrl);
        renderSwitch(bRecirc, c, "recirc", ctrl);
        renderSwitch(bFront, c, "front", ctrl);
        renderSwitch(bHeat, c, "heat", ctrl);
        renderSwitch(bPower, c, "power", ctrl);
        if (c == null) {
            climHint.setText(up
                    ? (huHasCap("clim") ? "Ожидаем показания от ГУ." : "ГУ пока не прислало показания климата.")
                    : "Подключитесь к ГУ для управления климатом.");
            climHint.setVisibility(View.VISIBLE);
            climStates.setVisibility(View.GONE);
            climTemp.setText("—");
            climFan.setText("—");
            bDir.setText("Направление");
            return;
        }
        climHint.setText("Только показания. Управление климатом выключено в настройках ГУ.");
        climHint.setVisibility(ctrl ? View.GONE : View.VISIBLE);
        double temp = c.optDouble("temp", -1);
        climTemp.setText(temp >= 0 ? String.format(java.util.Locale.US, "%.1f°", temp).replace('.', ',') : "—");
        int fan = c.optInt("fan", -1);
        climFan.setText(fan >= 0 ? String.valueOf(fan) : "—");
        String[] dirNames = {"В лицо", "В лицо и ноги", "В ноги", "В ноги и на стекло", "На стекло"};
        int dir = c.optInt("dir", -1);
        bDir.setText(withSubtitle("Направление", dir >= 0 && dir < dirNames.length ? dirNames[dir] : "—", R.color.dim));
        climStates.setText(c.optBoolean("ptc") ? "Электронагреватель (PTC) включён" : "Электронагреватель (PTC) выключен");
        climStates.setVisibility(c.has("ptc") ? View.VISIBLE : View.GONE);
    }

    // ================= v0.14: ЖУРНАЛ ПОЕЗДОК (зеркало ГУ) =================

    private android.widget.LinearLayout journalList, journalDetail;
    private TextView journalHint, journalTitle;
    private Button bJournalBack, bJournalRefresh;
    private String journalSelectedId;

    private void wireJournal() {
        journalList = findViewById(R.id.journal_list);
        journalDetail = findViewById(R.id.journal_detail);
        journalHint = findViewById(R.id.journal_hint);
        journalTitle = findViewById(R.id.journal_title);
        bJournalBack = findViewById(R.id.b_journal_back);
        bJournalRefresh = findViewById(R.id.b_journal_refresh);
        bJournalRefresh.setOnClickListener(v -> {
            if (journalSelectedId != null) {
                CompanionService.requestTrip(journalSelectedId, true);
                refreshJournal();
            } else if (CompanionService.requestTrips()) {
                journalHint.setText("Обновляем список поездок…");
            } else {
                noLink();
            }
        });
        bJournalBack.setOnClickListener(v -> closeJournalDetail());
    }

    @Override public void onBackPressed() {
        if (activeTab == JOURNAL && journalSelectedId != null) { closeJournalDetail(); return; }
        super.onBackPressed();
    }

    private void closeJournalDetail() {
        journalSelectedId = null;
        refreshJournal();
        findViewById(R.id.page_journal).scrollTo(0, 0);
    }

    private void onTripsUpdate(String id) {
        if (id == null) {
            refreshConnection();
            refreshCfg();
            refreshClim();
            if (activeTab == JOURNAL) {
                CompanionService.requestTrip(journalSelectedId, false);
                refreshJournal();
            }
        } else if (activeTab == JOURNAL && id.equals(journalSelectedId)) {
            refreshJournal();
        }
    }

    private void refreshJournal() {
        org.json.JSONArray list = CompanionService.journalIndex(this);
        if (journalSelectedId != null && list != null && tripSummary(list, journalSelectedId, null) == null) {
            journalSelectedId = null;
            findViewById(R.id.page_journal).scrollTo(0, 0);
        }
        boolean linked = CompanionService.isLinkUp();
        boolean detail = journalSelectedId != null;
        journalTitle.setText(detail ? "Поездка" : "Поездки");
        bJournalBack.setVisibility(detail ? View.VISIBLE : View.GONE);
        journalList.setVisibility(detail ? View.GONE : View.VISIBLE);
        journalDetail.setVisibility(detail ? View.VISIBLE : View.GONE);
        if (detail) {
            org.json.JSONObject cached = JournalSync.cachedTrip(this, journalSelectedId);
            boolean complete = JournalSync.isComplete(cached);
            String failure = CompanionService.journalFailure(journalSelectedId);
            bJournalRefresh.setVisibility(linked && !complete && failure != null ? View.VISIBLE : View.GONE);
            bJournalRefresh.setEnabled(true);
            journalHint.setText(complete ? "" : !linked ? "График ещё не сохранён. Подключитесь к ГУ."
                    : failure != null ? failure : "Получаем детали поездки…");
            journalHint.setVisibility(complete ? View.GONE : View.VISIBLE);
            renderTripDetail(complete ? cached : tripSummary(list, journalSelectedId, cached), complete);
            return;
        }
        journalHint.setVisibility(View.VISIBLE);
        bJournalRefresh.setVisibility(View.VISIBLE);
        bJournalRefresh.setEnabled(linked);
        journalList.removeAllViews();
        String indexStatus = linked ? CompanionService.journalIndexStatus() : null;
        if (list == null || list.length() == 0) {
            if (indexStatus != null) journalHint.setText(indexStatus);
            else if (!linked) journalHint.setText("Поездки появятся после подключения к ГУ.");
            else journalHint.setText(list == null ? "Ожидаем журнал от ГУ." : "Поездок пока нет.");
            return;
        }
        if (linked) {
            journalHint.setText(indexStatus == null ? "Последние поездки" : indexStatus);
        } else {
            long sync = JournalSync.syncTime(this);
            journalHint.setText(sync > 0 ? "Сохранённые поездки · " + dateLabel("dd.MM, HH:mm", sync)
                    : "Сохранённые поездки · без связи с ГУ");
        }
        for (int i = list.length() - 1; i >= 0; i--) {
            final org.json.JSONObject t = list.optJSONObject(i);
            if (t == null || t.optString("id").isEmpty()) continue;
            LinearLayout row = new LinearLayout(this);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setBackgroundResource(R.drawable.card);
            row.setForeground(getDrawable(R.drawable.row_ripple));
            row.setFocusable(true);
            int pad = dp(12);
            row.setPadding(pad, pad, pad, pad);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            TextView caption = new TextView(this);
            String date = dateLabel("d MMMM, HH:mm", t.optLong("startMs"));
            String summary = dur(t.optLong("durMs")) + " · до " + speed(t.optDouble("maxKmh"), false);
            caption.setText(withSubtitle(date, summary, R.color.dim));
            caption.setTextColor(getColor(R.color.text));
            caption.setTextSize(16);
            row.addView(caption, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView distance = new TextView(this);
            String km = km(t.optDouble("distM")) + " км";
            distance.setText(km);
            distance.setTextColor(getColor(R.color.cyan));
            distance.setTextSize(20);
            distance.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
            distance.setPaddingRelative(dp(8), 0, 0, 0);
            row.addView(distance);
            row.setContentDescription(date + ", " + km + ", " + summary);
            row.setOnClickListener(v -> {
                journalSelectedId = t.optString("id");
                CompanionService.requestTrip(journalSelectedId, false);
                refreshJournal();
                findViewById(R.id.page_journal).scrollTo(0, 0);
            });
            journalList.addView(row, lp);
        }
    }

    private static org.json.JSONObject tripSummary(org.json.JSONArray list, String id, org.json.JSONObject fallback) {
        if (list != null) {
            for (int i = list.length() - 1; i >= 0; i--) {
                org.json.JSONObject row = list.optJSONObject(i);
                if (row != null && id.equals(row.optString("id"))) return row;
            }
        }
        return fallback;
    }

    private void renderTripDetail(org.json.JSONObject t, boolean complete) {
        journalDetail.removeAllViews();
        if (t == null || t.optBoolean("missing")) return;
        TextView head = new TextView(this);
        head.setText(dateLabel("d MMMM yyyy, HH:mm", t.optLong("startMs")) + " — " + dateLabel("HH:mm", t.optLong("endMs")));
        head.setTextColor(getColor(R.color.dim));
        head.setTextSize(16);
        journalDetail.addView(head);
        addStatRow("Пробег", km(t.optDouble("distM")) + " км", "Длительность", dur(t.optLong("durMs")));
        addStatRow("Макс. скорость", speed(t.optDouble("maxKmh"), false),
                "Средняя скорость", speed(t.optDouble("avgKmh"), true));
        addStatRow("В движении", dur(t.optLong("movingMs")), "Средняя в движении", speed(t.optDouble("avgMoving"), true));
        if (t.has("soc0") && t.has("soc1")) {
            double wh = t.optDouble("soc0") - t.optDouble("soc1");
            addStatRow("Расход (оценка)", String.format(RU, "%.0f", wh / 1000f) + " кВт·ч",
                    "Замеров", String.valueOf(t.optInt("samples")));
        }
        if (!complete) return;
        org.json.JSONArray at = t.optJSONArray("tArr"), av = t.optJSONArray("vArr"), af = t.optJSONArray("flowArr");
        int samples = at.length();
        TextView chartHeading = new TextView(this);
        chartHeading.setText(samples > 1 ? "Скорость по ходу поездки" : "Для графика скорости недостаточно данных.");
        chartHeading.setTextColor(getColor(samples > 1 ? R.color.text : R.color.dim));
        chartHeading.setTextSize(16);
        chartHeading.setPadding(0, dp(12), 0, dp(6));
        journalDetail.addView(chartHeading);
        if (samples < 2) return;
        JournalChartView chart = new JournalChartView(this);
        chart.setBackgroundResource(R.drawable.card);
        long[] tt = new long[samples];
        float[] vv = new float[samples];
        int[] ff = af != null ? new int[samples] : null;
        float max = 0;
        for (int i = 0; i < samples; i++) {
            tt[i] = at.optLong(i);
            vv[i] = (float) av.optDouble(i, 0);
            if (!Float.isFinite(vv[i])) vv[i] = 0;
            max = Math.max(max, vv[i]);
            if (ff != null) ff[i] = af.optInt(i, 0);
        }
        chart.setData(tt, vv, ff, max);
        journalDetail.addView(chart, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)));
    }

    private void addStatRow(String k1, String v1, String k2, String v2) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setBackgroundResource(R.drawable.card);
        int pad = dp(10);
        row.setPadding(pad, pad, pad, pad);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        row.setLayoutParams(lp);
        row.addView(statCell(k1, v1), new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(statCell(k2, v2), new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        journalDetail.addView(row);
    }

    private android.widget.LinearLayout statCell(String k, String v) {
        android.widget.LinearLayout c = new android.widget.LinearLayout(this);
        c.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView tv = new TextView(this);
        tv.setText(v); tv.setTextColor(getColor(R.color.text)); tv.setTextSize(20);
        tv.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        c.addView(tv);
        TextView tk = new TextView(this);
        tk.setText(k); tk.setTextColor(getColor(R.color.dim)); tk.setTextSize(14);
        c.addView(tk);
        return c;
    }

    private static final java.util.Locale RU = java.util.Locale.forLanguageTag("ru-RU");

    private static String dateLabel(String pattern, long ms) {
        return ms > 0 ? new java.text.SimpleDateFormat(pattern, RU).format(new java.util.Date(ms)) : "—";
    }

    private static String speed(double kmh, boolean fractional) {
        return Double.isFinite(kmh) ? String.format(RU, fractional ? "%.1f км/ч" : "%.0f км/ч", kmh) : "—";
    }

    private static String km(double m) { return String.format(java.util.Locale.US, "%.1f", m / 1000f).replace('.', ','); }

    private static String dur(long ms) {
        long s = ms / 1000;
        if (s >= 3600) return String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    /** v0.5: выбор приложений-отправителей — иконки + поиск. Шлём только от отмеченных. */
    private void pickApps() {
        final android.content.pm.PackageManager pm = getPackageManager();
        final java.util.List<android.content.pm.ResolveInfo> all = queryLaunchable();
        java.util.Set<String> saved = prefs.getStringSet("notif_apps", new java.util.HashSet<String>());
        final java.util.HashMap<String, Boolean> checked = new java.util.HashMap<>();
        for (android.content.pm.ResolveInfo ri : all)
            checked.put(ri.activityInfo.packageName, saved.contains(ri.activityInfo.packageName));
        final java.util.List<android.content.pm.ResolveInfo> shown = new ArrayList<>(all);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);
        android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Поиск приложения");
        search.setSingleLine(true);
        android.widget.ListView lv = new android.widget.ListView(this);
        box.addView(search, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = pad / 2;
        box.addView(lv, lp);
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int p) { return shown.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public android.view.View getView(int p, android.view.View cv, android.view.ViewGroup parent) {
                android.view.View v = cv != null ? cv : getLayoutInflater().inflate(R.layout.item_app, parent, false);
                android.content.pm.ResolveInfo ri = shown.get(p);
                final String pkg = ri.activityInfo.packageName;
                ((android.widget.ImageView) v.findViewById(R.id.app_icon)).setImageDrawable(ri.loadIcon(pm));
                ((android.widget.TextView) v.findViewById(R.id.app_name)).setText(ri.loadLabel(pm));
                final android.widget.CheckBox check = v.findViewById(R.id.app_check);
                check.setChecked(Boolean.TRUE.equals(checked.get(pkg)));
                v.setOnClickListener(x -> {
                    boolean nv = !Boolean.TRUE.equals(checked.get(pkg));
                    checked.put(pkg, nv);
                    check.setChecked(nv);
                });
                return v;
            }
        };
        lv.setAdapter(adapter);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("От кого слать уведомления")
                .setView(box)
                .setPositiveButton("СОХРАНИТЬ", (d, w) -> {
                    java.util.Set<String> set = new java.util.HashSet<>();
                    for (java.util.Map.Entry<String, Boolean> e : checked.entrySet())
                        if (Boolean.TRUE.equals(e.getValue())) set.add(e.getKey());
                    prefs.edit().putStringSet("notif_apps", set).apply();
                    CompanionService.log("отправителей выбрано: " + set.size());
                    android.widget.Toast.makeText(this, "Сохранено: " + set.size() + " прил.",
                            android.widget.Toast.LENGTH_SHORT).show();
                    refresh();
                })
                .setNegativeButton("ОТМЕНА", null).create();
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = s.toString().toLowerCase();
                shown.clear();
                for (android.content.pm.ResolveInfo ri : all)
                    if (ri.loadLabel(pm).toString().toLowerCase().contains(q)) shown.add(ri);
                adapter.notifyDataSetChanged();
            }
        });
        dlg.show();
    }

    private void maybeExemptBattery() {
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        } catch (Throwable ignored) {}
    }

    @Override protected void onResume() {
        super.onResume();
        CompanionService.refreshPhoneGps();
        CompanionService.cfgListener = this::refreshCfg;
        CompanionService.climListener = this::refreshClim;   // v0.11: живое обновление климата
        CompanionService.tripsListener = this::onTripsUpdate;
        CompanionService.dashListener = () -> runOnUiThread(this::refreshDashHint);   // v0.30: живой статус передачи дашборда
        CompanionService.linkListener = this::refreshConnection;
        refresh();
        refreshCfg();
        refreshClim();
        if (activeTab == JOURNAL) {
            CompanionService.requestTrip(journalSelectedId, false);
            refreshJournal();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        CompanionService.cfgListener = null;
        CompanionService.climListener = null;
        CompanionService.tripsListener = null;
        CompanionService.dashListener = null;
        CompanionService.linkListener = null;
    }

    // ================= v0.7: настройки ГУ =================

    private Switch cfgWheel, cfgIntercept, cfgDisp, cfgClim, cfgGuard;
    private Button cfgPopup;
    private TextView cfgHint;

    private void wireCfg() {
        cfgHint = findViewById(R.id.cfg_hint);
        cfgWheel = findViewById(R.id.b_cfg_wheel);
        cfgIntercept = findViewById(R.id.b_cfg_intercept);
        cfgDisp = findViewById(R.id.b_cfg_disp);
        cfgClim = findViewById(R.id.b_cfg_clim);
        cfgGuard = findViewById(R.id.b_cfg_guard);
        cfgPopup = findViewById(R.id.b_cfg_popup);
        bindCfgSwitch(cfgWheel, "wheel");
        bindCfgSwitch(cfgIntercept, "intercept");
        bindCfgSwitch(cfgDisp, "disp");
        bindCfgSwitch(cfgClim, "clim");
        bindCfgSwitch(cfgGuard, "guard");
        cfgPopup.setOnClickListener(v -> pickPopupDuration());
        refreshCfg();
    }

    private void bindCfgSwitch(Switch toggle, String key) {
        bindSwitch(toggle, checked -> {
            if (!CompanionService.sendSetCfg(key, String.valueOf(checked))) noLink();
        });
    }

    private void pickPopupDuration() {
        org.json.JSONObject c = CompanionService.lastCfg;
        if (c == null || !CompanionService.isLinkUp()) { noLink(); return; }
        int[] seconds = {0, 10, 15, 20, 30};
        String[] options = new String[seconds.length];
        int selected = -1;
        int current = c.optInt("popup", 15);
        for (int i = 0; i < seconds.length; i++) {
            options[i] = seconds[i] == 0 ? "Не показывать" : seconds[i] + " с";
            if (seconds[i] == current) selected = i;
        }
        new AlertDialog.Builder(this).setTitle("Показ уведомлений на ГУ")
                .setSingleChoiceItems(options, selected, (dialog, position) -> {
                    if (!CompanionService.sendSetCfg("popup", String.valueOf(seconds[position]))) noLink();
                    dialog.dismiss();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void noLink() {
        android.widget.Toast.makeText(this, "Нет связи с ГУ — подключись", android.widget.Toast.LENGTH_SHORT).show();
    }

    /** v0.13: версия ГУ из рукопожатия, иначе из cfg, иначе «старая версия». */
    private String huVersionLabel() {
        org.json.JSONObject h = CompanionService.lastHello;
        if (h != null && !h.optString("ver").isEmpty()) return h.optString("ver");
        org.json.JSONObject c = CompanionService.lastCfg;
        if (c != null && !c.optString("ver").isEmpty()) return c.optString("ver");
        return "старая версия";
    }

    private void refreshCfg() {
        org.json.JSONObject c = CompanionService.isLinkUp() ? CompanionService.lastCfg : null;
        boolean has = c != null;
        cfgHint.setText(has ? "Bluetooth · " + huVersionLabel()
                : CompanionService.isLinkUp() ? "Настройки пока не получены от ГУ."
                : "Настройки доступны при подключении к ГУ.");
        renderSwitch(cfgWheel, c, "wheel", has && c.has("wheel"));
        renderSwitch(cfgIntercept, c, "intercept", has && c.has("intercept"));
        renderSwitch(cfgDisp, c, "disp", has && c.has("disp"));
        renderSwitch(cfgClim, c, "clim", has && c.has("clim"));
        renderSwitch(cfgGuard, c, "guard", has && c.has("guard"));
        boolean hasPopup = has && c.has("popup");
        if (hasPopup) {
            int sec = c.optInt("popup", 15);
            cfgPopup.setText(withSubtitle("Уведомления на ГУ",
                    sec > 0 ? sec + " с" : "Выключен", sec > 0 ? R.color.mint : R.color.dim));
        } else {
            cfgPopup.setText("Уведомления на ГУ");
        }
        cfgPopup.setEnabled(hasPopup);
    }

    private void refresh() {
        boolean notifOk = isNotifEnabled();
        int senders = prefs.getStringSet("notif_apps", new java.util.HashSet<String>()).size();
        String musicPkg = prefs.getString("music_pkg", Proto.MUSIC_PKG);
        notif.setText(withSubtitle("Доступ к уведомлениям", notifOk ? "Разрешён" : "Не разрешён",
                notifOk ? R.color.mint : R.color.amber));
        apps.setText(withSubtitle("Приложения-отправители", senders == 0 ? "Не выбраны" : "Выбрано: " + senders, R.color.dim));
        music.setText(withSubtitle("Приложение музыки", labelFor(musicPkg), R.color.dim));
        refreshConnection();
        refreshDashHint();
    }

    private void refreshConnection() {
        CompanionService.LinkState state = CompanionService.linkState();
        boolean up = state.online();
        String header = up ? "ГУ на связи" : "Нет связи";
        String title;
        switch (state) {
            case CONNECTING:
                header = "Подключение";
                title = "Подключаемся к ГУ…";
                break;
            case SOCKET_UP_WAIT_HELLO:
                header = "Ждём ответ";
                title = "Bluetooth подключён, ждём ответ ГУ…";
                break;
            case RETRY_WAIT:
                header = "Повтор связи";
                title = "Связь прервалась, подключимся снова…";
                break;
            case HU_GONE_WAIT_ACL:
                title = "ГУ отключилось. Ждём возвращения Bluetooth";
                break;
            case ONLINE_LEGACY:
                title = "На связи · версия ГУ не определена";
                break;
            case ONLINE:
                title = "Подключено к ГУ";
                break;
            default:
                title = "ГУ не подключено";
        }
        hdrConnection.setText(header);
        hdrConnection.setTextColor(getColor(up ? R.color.mint : R.color.amber));
        status.setText(title);
        status.setTextColor(getColor(up ? R.color.mint : R.color.text));
        String deviceName = CompanionService.connectedDeviceName();
        boolean hasDashboard = deviceName != null || up || CompanionService.deviceModes(this).containsValue("FULL");
        deviceSummary.setText(deviceName != null && !deviceName.isEmpty() ? deviceName + " · Bluetooth"
                : hasDashboard ? "Bluetooth" : "Сопрягите телефон с машиной по Bluetooth.");
        boolean canConnect = state == CompanionService.LinkState.DISCONNECTED
                || state == CompanionService.LinkState.HU_GONE_WAIT_ACL;
        connect.setVisibility(canConnect && hasDashboard ? View.VISIBLE : View.GONE);
        pick.setBackgroundResource(hasDashboard ? R.drawable.row_ripple : R.drawable.btn_primary);
        pick.setTextColor(getColor(hasDashboard ? R.color.cyan : R.color.cyan_ink));
        pick.setGravity(hasDashboard ? android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL
                : android.view.Gravity.CENTER);
        pick.setPaddingRelative(dp(hasDashboard ? 0 : 10), dp(7), dp(hasDashboard ? 12 : 10), dp(7));
    }

    private CharSequence withSubtitle(String title, String subtitle, int color) {
        if (subtitle.isEmpty()) return title;
        SpannableString text = new SpannableString(title + "\n" + subtitle);
        int start = title.length() + 1;
        text.setSpan(new RelativeSizeSpan(.875f), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(getColor(color)), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    private String labelFor(String pkg) {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Throwable t) { return pkg; }
    }

    /** Список запускаемых приложений (без дублей по пакету), сорт по имени. */
    private java.util.List<android.content.pm.ResolveInfo> queryLaunchable() {
        android.content.pm.PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        java.util.List<android.content.pm.ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        java.util.LinkedHashMap<String, android.content.pm.ResolveInfo> byPkg = new java.util.LinkedHashMap<>();
        for (android.content.pm.ResolveInfo ri : ris) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || byPkg.containsKey(pkg)) continue;
            byPkg.put(pkg, ri);
        }
        java.util.List<android.content.pm.ResolveInfo> out = new ArrayList<>(byPkg.values());
        java.util.Collections.sort(out, (a, b) -> {
            String la = a.loadLabel(pm).toString(), lb = b.loadLabel(pm).toString();
            return la.compareToIgnoreCase(lb);
        });
        return out;
    }

    /** v0.5: выбор приложения музыки — иконки + поиск, одиночный выбор. */
    private void pickMusic() {
        final android.content.pm.PackageManager pm = getPackageManager();
        final java.util.List<android.content.pm.ResolveInfo> all = queryLaunchable();
        final String cur = prefs.getString("music_pkg", Proto.MUSIC_PKG);
        final java.util.List<android.content.pm.ResolveInfo> shown = new ArrayList<>(all);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad, pad, 0);
        android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Поиск приложения");
        search.setSingleLine(true);
        android.widget.ListView lv = new android.widget.ListView(this);
        box.addView(search, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.topMargin = pad / 2;
        box.addView(lv, lp);
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int p) { return shown.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public android.view.View getView(int p, android.view.View cv, android.view.ViewGroup parent) {
                android.view.View v = cv != null ? cv : getLayoutInflater().inflate(R.layout.item_app, parent, false);
                android.content.pm.ResolveInfo ri = shown.get(p);
                ((android.widget.ImageView) v.findViewById(R.id.app_icon)).setImageDrawable(ri.loadIcon(pm));
                ((android.widget.TextView) v.findViewById(R.id.app_name)).setText(ri.loadLabel(pm));
                ((android.widget.CheckBox) v.findViewById(R.id.app_check))
                        .setChecked(ri.activityInfo.packageName.equals(cur));
                return v;
            }
        };
        lv.setAdapter(adapter);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("Какое приложение музыки запускать")
                .setView(box).setNegativeButton("ОТМЕНА", null).create();
        lv.setOnItemClickListener((parent, v, pos, id) -> {
            String pkg = shown.get(pos).activityInfo.packageName;
            prefs.edit().putString("music_pkg", pkg).apply();
            CompanionService.log("приложение музыки: " + pkg);
            refresh();
            dlg.dismiss();
        });
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = s.toString().toLowerCase();
                shown.clear();
                for (android.content.pm.ResolveInfo ri : all)
                    if (ri.loadLabel(pm).toString().toLowerCase().contains(q)) shown.add(ri);
                adapter.notifyDataSetChanged();
            }
        });
        dlg.show();
    }

    private boolean isNotifEnabled() {
        String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(getPackageName());
    }

    private void connectNow() {
        startForegroundService(new Intent(this, CompanionService.class).setAction(CompanionService.ACT_CONNECT_NOW));
    }

    /** v0.5: выбор устройств с режимом на каждое: ВЫКЛ / только музыка / дашборд+музыка. */
    private void pickDevices() {
        BluetoothAdapter ad = BluetoothAdapter.getDefaultAdapter();
        if (ad == null) { android.widget.Toast.makeText(this, "Bluetooth недоступен", android.widget.Toast.LENGTH_SHORT).show(); return; }
        Set<BluetoothDevice> bonded = ad.getBondedDevices();
        final ArrayList<BluetoothDevice> list = new ArrayList<>();
        if (bonded != null) list.addAll(bonded);
        if (list.isEmpty()) {
            android.widget.Toast.makeText(this, "Нет сопряжённых устройств — сначала сопряги телефон с машиной",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        final java.util.HashMap<String, String> work = new java.util.HashMap<>(CompanionService.deviceModes(this));
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return list.size(); }
            @Override public Object getItem(int p) { return list.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public android.view.View getView(int p, android.view.View cv, android.view.ViewGroup parent) {
                android.view.View v = cv != null ? cv : getLayoutInflater().inflate(R.layout.item_device, parent, false);
                BluetoothDevice d = list.get(p);
                String addr = d.getAddress();
                ((android.widget.TextView) v.findViewById(R.id.dev_name)).setText(d.getName() != null ? d.getName() : addr);
                ((android.widget.TextView) v.findViewById(R.id.dev_addr)).setText(addr);
                android.widget.Button mode = v.findViewById(R.id.dev_mode);
                String m = work.get(addr);
                mode.setText("FULL".equals(m) ? "Дашборд и музыка" : "MUSIC".equals(m) ? "Только музыка" : "Выключено");
                mode.setTextColor(getColor("FULL".equals(m) ? R.color.cyan : "MUSIC".equals(m) ? R.color.amber : R.color.dim));
                mode.setOnClickListener(x -> {
                    String cur = work.get(addr);
                    String next = cur == null ? "MUSIC" : "MUSIC".equals(cur) ? "FULL" : null;
                    if (next == null) work.remove(addr); else work.put(addr, next);
                    notifyDataSetChanged();
                });
                return v;
            }
        };
        android.widget.ListView lv = new android.widget.ListView(this);
        lv.setAdapter(adapter);
        new AlertDialog.Builder(this)
                .setTitle("Устройства Bluetooth")
                .setView(lv)
                .setPositiveButton("СОХРАНИТЬ", (dlg, w) -> {
                    java.util.Set<String> set = new java.util.HashSet<>();
                    String firstFull = null, firstAny = null;
                    for (java.util.Map.Entry<String, String> e : work.entrySet()) {
                        set.add(e.getKey() + ":" + e.getValue());
                        if (firstAny == null) firstAny = e.getKey();
                        if ("FULL".equals(e.getValue()) && firstFull == null) firstFull = e.getKey();
                    }
                    prefs.edit().putStringSet("dev_modes", set).apply();
                    String assoc = firstFull != null ? firstFull : firstAny;
                    if (assoc != null) associateCdm(assoc);
                    connectNow();
                    CompanionService.log("устройств сохранено: " + work.size());
                    refresh();
                })
                .setNegativeButton("ОТМЕНА", null)
                .show();
    }

    /** CompanionDeviceManager: ассоциация даёт exemption на фоновый запуск музыки. */
    private void associateCdm(String mac) {
        try {
            CompanionDeviceManager cdm = (CompanionDeviceManager) getSystemService(COMPANION_DEVICE_SERVICE);
            AssociationRequest req = new AssociationRequest.Builder()
                    .addDeviceFilter(new BluetoothDeviceFilter.Builder().setAddress(mac).build())
                    .setSingleDevice(true)
                    .build();
            cdm.associate(req, new CompanionDeviceManager.Callback() {
                @Override public void onDeviceFound(IntentSender sender) {
                    try { startIntentSenderForResult(sender, REQ_CDM, null, 0, 0, 0); }
                    catch (Throwable ignored) {}
                }
                @Override public void onFailure(CharSequence err) {
                    CompanionService.log("Ассоциация устройства: " + err);
                    android.widget.Toast.makeText(MainActivity.this, "Android не смог настроить фоновый запуск музыки",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }, null);
        } catch (Throwable t) {
            CompanionService.log("Ассоциация устройства недоступна: " + t.getMessage());
            android.widget.Toast.makeText(this, "Android не смог настроить фоновый запуск музыки",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_CDM && res == RESULT_OK) {
            connectNow();
            refresh();
        }
        if (req == REQ_THEME && res == RESULT_OK && data != null && data.getData() != null) {
            handleThemeFile(data.getData());
        }
        if (req == DashUpdatePanel.REQ_DASH_UPDATE && res == RESULT_OK && data != null && data.getData() != null) {
            dashPanel.loadPickedFile(data.getData(), data.getType());
        }
    }

    private void handleThemeFile(android.net.Uri uri) {
        try (java.io.InputStream is = getContentResolver().openInputStream(uri)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            String s = new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
            org.json.JSONObject j = new org.json.JSONObject(s);
            String err = ThemeValidation.error(j);
            if (err != null) {
                android.widget.Toast.makeText(this, "Тема отклонена: " + err, android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            boolean ok = CompanionService.sendTheme(j);
            android.widget.Toast.makeText(this,
                    ok ? "Тема «" + j.optString("name") + "» отправлена на ГУ"
                       : "Нет связи с ГУ — подключись", android.widget.Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "Не прочитался файл темы (нужен JSON)", android.widget.Toast.LENGTH_LONG).show();
        }
    }
}
