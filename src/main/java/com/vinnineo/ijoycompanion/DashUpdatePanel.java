package com.vinnineo.ijoycompanion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/** Раздел обновления: выбор файла и подключение к ГУ не зависят друг от друга. */
final class DashUpdatePanel {
    static final int REQ_DASH_UPDATE = 72;
    private static final String EXCHANGE_MIME = "application/vnd.ijoydash.apk";
    private static final String APK_MIME = "application/vnd.android.package-archive";

    private final Activity activity;
    private final TextView link, file, status;
    private final Button pick, send;
    private final ProgressBar progress;
    private PendingApk selected;
    private Uri readingUri;
    private String readingType;
    private boolean readingExternal;
    private boolean preparingSend;
    private String fileError = "";

    private static final class PendingApk {
        final File file;
        final String displayName;
        final int vc;
        final String vn;

        PendingApk(File file, String displayName, int vc, String vn) {
            this.file = file;
            this.displayName = displayName;
            this.vc = vc;
            this.vn = vn;
        }

        String label() {
            String version = vn.isEmpty() ? "v" + vc : vn;
            return displayName + "\n" + version + " · " + (file.length() / 1024) + " КБ";
        }
    }

    DashUpdatePanel(Activity activity) {
        this.activity = activity;
        link = activity.findViewById(R.id.dash_link);
        file = activity.findViewById(R.id.dash_file);
        pick = activity.findViewById(R.id.b_dash_pick);
        send = activity.findViewById(R.id.b_dash_send);
        status = activity.findViewById(R.id.dash_status);
        progress = activity.findViewById(R.id.dash_progress);
        activity.findViewById(R.id.b_dash_check).setOnClickListener(v -> checkLink());
        pick.setOnClickListener(v -> pickFile());
        send.setOnClickListener(v -> sendOrCancel());
        refresh();
    }

    boolean handleIntent(Intent intent) {
        if (intent == null) return false;
        Uri uri;
        try {
            if (Intent.ACTION_VIEW.equals(intent.getAction())) {
                uri = intent.getData();
            } else if (Intent.ACTION_SEND.equals(intent.getAction())) {
                Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                uri = stream instanceof Uri ? (Uri) stream : null;
            } else return false;
            if (uri == null && intent.getClipData() != null && intent.getClipData().getItemCount() == 1) {
                uri = intent.getClipData().getItemAt(0).getUri();
            }
        } catch (RuntimeException e) {
            uri = null;
        }
        loadFile(uri, intent.getType(), true);
        return true;
    }

    private void checkLink() {
        try {
            activity.startForegroundService(new Intent(activity, CompanionService.class)
                    .setAction(CompanionService.ACT_CHECK_LINK));
        } catch (RuntimeException e) {
            Toast.makeText(activity, "Android не запустил проверку связи", Toast.LENGTH_LONG).show();
        }
    }

    private void pickFile() {
        try {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE);
            activity.startActivityForResult(picker, REQ_DASH_UPDATE);
        } catch (RuntimeException e) {
            Toast.makeText(activity, "Не открылся выбор файла", Toast.LENGTH_SHORT).show();
        }
    }

    void loadPickedFile(Uri uri, String type) { loadFile(uri, type, false); }

    private void loadFile(Uri uri, String type, boolean external) {
        if (readingUri != null || preparingSend || CompanionService.isDashBusy()) {
            Toast.makeText(activity, "Сначала дождитесь текущей операции", Toast.LENGTH_SHORT).show();
            return;
        }
        if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            fileError = "Нет доступа к файлу. Откройте его через «Поделиться» или выберите здесь.";
            refresh();
            return;
        }
        readingUri = uri;
        readingType = type;
        readingExternal = external;
        fileError = "";
        refresh();
        new Thread(() -> {
            File tmp = null;
            try {
                String name = displayName(uri);
                String suffix = name.toLowerCase(Locale.ROOT);
                String mime = type != null ? type : activity.getContentResolver().getType(uri);
                boolean knownFile = suffix.endsWith(".ijapk") || suffix.endsWith(".apk")
                        || EXCHANGE_MIME.equals(mime) || APK_MIME.equals(mime);
                boolean opaqueAttachment = external && ("application/octet-stream".equals(mime)
                        || "application/zip".equals(mime));
                if (!knownFile && !opaqueAttachment) {
                    throw new IOException("Выберите файл iJoyDash .ijapk или .apk");
                }
                tmp = File.createTempFile("dash-out-", ".apk", activity.getCacheDir());
                copyFromProvider(uri, tmp);
                PackageInfo archive = activity.getPackageManager().getPackageArchiveInfo(tmp.getAbsolutePath(), 0);
                if (archive == null || !CompanionService.DASH_PACKAGE.equals(archive.packageName)) {
                    throw new IOException("Выбранный файл — не APK iJoyDash");
                }
                if (archive.versionCode <= 0 || (Build.VERSION.SDK_INT >= 28 && archive.getLongVersionCode() != archive.versionCode)) {
                    throw new IOException("Неподдерживаемая версия APK iJoyDash");
                }
                PendingApk next = new PendingApk(tmp, name, archive.versionCode, archive.versionName != null ? archive.versionName : "");
                activity.runOnUiThread(() -> applyFile(next, ""));
            } catch (Exception e) {
                if (tmp != null) tmp.delete();
                String error = e instanceof IOException && e.getMessage() != null ? e.getMessage() : "Не удалось прочитать файл";
                activity.runOnUiThread(() -> applyFile(null, error));
            }
        }, "dash-file").start();
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = activity.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getColumnCount() > 0) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (RuntimeException ignored) {}
        String path = uri.getLastPathSegment();
        return path != null ? path : "iJoyDash";
    }

    private void copyFromProvider(Uri uri, File tmp) throws IOException {
        try (InputStream input = activity.getContentResolver().openInputStream(uri);
             FileOutputStream output = new FileOutputStream(tmp)) {
            if (input == null) throw new IOException("Не удалось открыть файл APK");
            byte[] buf = new byte[8192];
            long size = 0;
            int n;
            while ((n = input.read(buf)) != -1) {
                size += n;
                if (size > CompanionService.DASH_MAX_SIZE) throw new IOException("APK больше 32 МиБ");
                output.write(buf, 0, n);
            }
        }
    }

    private void applyFile(PendingApk next, String error) {
        readingUri = null;
        if (activity.isFinishing() || activity.isDestroyed() || activity.isChangingConfigurations()) {
            if (next != null) next.file.delete();
            return;
        }
        if (next != null) {
            if (selected != null) selected.file.delete();
            selected = next;
            if (!CompanionService.isDashBusy()) CompanionService.dashStatus = null;
        }
        fileError = error;
        refresh();
    }

    private void sendOrCancel() {
        if (CompanionService.canCancelDashUpdate()) {
            CompanionService.cancelDashUpdate();
            refresh();
            return;
        }
        PendingApk apk = selected;
        JSONObject target = CompanionService.lastHello;
        if (apk == null || CompanionService.isDashBusy() || !CompanionService.isLinkUp()
                || !CompanionService.hasCap(target, "dash_update") || apk.vc <= target.optInt("vc", 0)) return;
        new AlertDialog.Builder(activity)
                .setTitle("Обновить дашборд на ГУ?")
                .setMessage(apk.label() + "\nСейчас на ГУ: " + target.optString("ver", "—"))
                .setPositiveButton("ПЕРЕДАТЬ", (d, w) -> prepareTransfer(apk, target))
                .setNegativeButton("ОТМЕНА", null)
                .show();
    }

    private void prepareTransfer(PendingApk apk, JSONObject target) {
        if (selected != apk || preparingSend || readingUri != null || CompanionService.isDashBusy()) return;
        preparingSend = true;
        fileError = "";
        refresh();
        new Thread(() -> {
            File tmp = null;
            try {
                tmp = File.createTempFile("dash-send-", ".apk", activity.getCacheDir());
                Files.copy(apk.file.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
                File transfer = tmp;
                activity.runOnUiThread(() -> startTransfer(apk, transfer, target));
            } catch (IOException | RuntimeException e) {
                if (tmp != null) tmp.delete();
                activity.runOnUiThread(() -> {
                    preparingSend = false;
                    fileError = "Не удалось подготовить копию для передачи";
                    if (!activity.isDestroyed()) refresh();
                });
            }
        }, "dash-copy").start();
    }

    private void startTransfer(PendingApk apk, File transfer, JSONObject target) {
        preparingSend = false;
        if (activity.isFinishing() || activity.isDestroyed() || activity.isChangingConfigurations()) {
            transfer.delete();
            return;
        }
        if (!CompanionService.startDashUpdate(transfer, apk.vc, apk.vn, target)) {
            transfer.delete();
            fileError = "Передача не началась. Проверьте связь с ГУ и повторите.";
        }
        refresh();
    }

    void refresh() {
        boolean up = CompanionService.isLinkUp();
        JSONObject hello = up ? CompanionService.lastHello : null;
        boolean supports = CompanionService.hasCap(hello, "dash_update");
        boolean busy = CompanionService.isDashBusy();
        int percent = CompanionService.dashProgress();
        progress.setVisibility(busy && percent >= 0 ? View.VISIBLE : View.GONE);
        if (percent >= 0) progress.setProgress(percent);
        boolean cancellable = CompanionService.canCancelDashUpdate();
        boolean newer = selected != null && (hello == null || selected.vc > hello.optInt("vc", 0));
        String checkStatus = CompanionService.linkCheckStatus();
        String peer = hello != null ? "ГУ: " + hello.optString("ver", "—") + (supports ? "" : " · обновление недоступно")
                : CompanionService.linkState() == CompanionService.LinkState.ONLINE_LEGACY
                ? "ГУ на связи · поддержка обновления не подтверждена"
                : up ? "Bluetooth подключён · ждём сведения о ГУ" : "Нет связи с ГУ";
        link.setText(checkStatus.isEmpty() ? peer : peer + "\n" + checkStatus);
        file.setText(selected != null ? selected.label() : "Выберите .ijapk или .apk");
        pick.setEnabled(readingUri == null && !preparingSend && !busy);
        boolean ready = readingUri == null && !preparingSend && supports && newer;
        send.setEnabled(busy ? cancellable : ready);
        send.setText(busy ? cancellable ? "Отменить передачу" : "Ожидаем ГУ" : "Передать на ГУ");
        String transfer = CompanionService.dashStatus;
        if (readingUri != null) status.setText("Проверяю файл…");
        else if (preparingSend) status.setText("Готовлю передачу…");
        else if (!fileError.isEmpty()) status.setText(fileError);
        else if (busy) status.setText(transfer != null ? transfer : "Подготовка…");
        else if (transfer != null && !transfer.isEmpty()) status.setText(transfer);
        else if (selected != null && !newer) status.setText("Версия файла не новее установленной");
        else if (ready) status.setText("Файл готов к передаче");
        else if (selected != null && !up) status.setText("Файл сохранён. Проверьте связь с ГУ.");
        else status.setText("");
        status.setVisibility(status.length() == 0 ? View.GONE : View.VISIBLE);
    }

    void save(Bundle state) {
        if (selected != null) {
            state.putString("dashFile", selected.file.getName());
            state.putString("dashName", selected.displayName);
            state.putInt("dashVc", selected.vc);
            state.putString("dashVn", selected.vn);
        }
        state.putParcelable("dashUri", readingUri);
        state.putString("dashType", readingType);
        state.putBoolean("dashExternal", readingExternal);
    }

    void restore(Bundle state) {
        String name = state.getString("dashFile", "");
        if (name.startsWith("dash-out-") && name.equals(new File(name).getName())) {
            File saved = new File(activity.getCacheDir(), name);
            if (saved.isFile()) selected = new PendingApk(saved, state.getString("dashName", "iJoyDash"),
                    state.getInt("dashVc"), state.getString("dashVn", ""));
        }
        Uri pending = state.getParcelable("dashUri");
        if (pending != null) loadFile(pending, state.getString("dashType"), state.getBoolean("dashExternal"));
        else refresh();
    }

    void destroy() {
        if (selected != null && !activity.isChangingConfigurations()) selected.file.delete();
    }

}
