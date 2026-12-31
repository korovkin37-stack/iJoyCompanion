package com.vinnineo.ijoycompanion;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothSocket;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Одна очередь отправки на RFCOMM-соединение; запись и чтение идут в отдельных потоках. */
public class BtLink {
    public interface Listener {
        void onConnected();
        void onDisconnected(String reason);
        void onMessage(JSONObject msg);
    }

    static final class Connection {
        private static final class Write {
            final String line;
            final Runnable flushed;

            Write(String line, Runnable flushed) {
                this.line = line;
                this.flushed = flushed;
            }
        }

        final String mac;
        final BluetoothSocket socket;
        private final LinkedBlockingQueue<Write> writes = new LinkedBlockingQueue<>(256);
        final Thread writer;
        volatile boolean ready;
        volatile boolean closed;
        volatile long lastRx;

        Connection(String mac, BluetoothSocket socket) {
            this.mac = mac;
            this.socket = socket;
            writer = new Thread(() -> {
                try {
                    BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                    while (!closed) {
                        Write write = writes.take();
                        out.write(write.line);
                        out.write("\n");
                        out.flush();
                        if (write.flushed != null) write.flushed.run();
                    }
                } catch (IOException | InterruptedException e) {
                    close();
                }
            }, "bt-writer");
        }

        void close() {
            closed = true;
            writer.interrupt();
            try { socket.close(); } catch (IOException ignored) {}
        }

        /** Только для фонового отправителя APK: подождать место в очереди, если читатель медленный. */
        boolean sendUpdate(JSONObject msg, long timeoutMs) throws InterruptedException {
            return sendUpdate(msg, timeoutMs, null);
        }

        boolean sendUpdate(JSONObject msg, long timeoutMs, Runnable flushed) throws InterruptedException {
            return !closed && writes.offer(new Write(msg.toString(), flushed), timeoutMs, TimeUnit.MILLISECONDS);
        }

        boolean send(String line) {
            return !closed && writes.offer(new Write(line, null));
        }
    }

    private final Listener listener;
    private volatile Connection current;

    public BtLink(Listener listener) { this.listener = listener; }

    Connection connection() {
        Connection c = current;
        return c != null && c.ready && !c.closed ? c : null;
    }

    public boolean isConnected() { return connection() != null; }

    /** Блокирующий connect — один фоновый поток из CompanionService. */
    public void connect(String mac, java.util.function.BooleanSupplier wanted) {
        Connection c = null;
        String reason = "поток закрыт";
        try {
            if (!wanted.getAsBoolean()) return;
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled() || mac == null) {
                reason = "BT выключен или адрес не задан";
                return;
            }
            c = new Connection(mac, adapter.getRemoteDevice(mac).createRfcommSocketToServiceRecord(Proto.SPP_UUID));
            current = c;
            if (!wanted.getAsBoolean()) return;
            adapter.cancelDiscovery();
            c.socket.connect();
            if (c.closed) return;
            BufferedReader in = new BufferedReader(new InputStreamReader(c.socket.getInputStream(), StandardCharsets.UTF_8));
            c.lastRx = SystemClock.elapsedRealtime();
            c.ready = true;
            c.writer.start();
            listener.onConnected();
            String line;
            while (!c.closed && (line = in.readLine()) != null) {
                JSONObject msg = Proto.parse(line);
                if (msg != null && !c.closed) {
                    c.lastRx = SystemClock.elapsedRealtime();
                    listener.onMessage(msg);
                }
            }
        } catch (Exception e) {
            reason = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            if (c != null) c.close();
            current = null;
            listener.onDisconnected(reason);
        }
    }

    /** Неблокирующая отправка для UI и обычного трафика. */
    public boolean send(String line) {
        Connection c = connection();
        return c != null && line != null && c.send(line);
    }

    public boolean send(JSONObject msg) { return send(msg.toString()); }

    boolean send(Connection expected, String line) {
        return expected != null && connection() == expected && expected.send(line);
    }

    public boolean silenceExpired() {
        Connection c = connection();
        return c != null && SystemClock.elapsedRealtime() - c.lastRx > 80000L;
    }

    public void close() {
        Connection c = current;
        if (c != null) c.close();
    }
}
