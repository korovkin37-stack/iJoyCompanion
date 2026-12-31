package com.vinnineo.ijoycompanion;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** v0.5: BT-подключение → по режиму устройства: наше ГУ (линк+музыка) или другая машина (только музыка).
 *  v0.9 (В5): ACL_DISCONNECTED нашего ГУ → сервис acl_gone (флаг «ушло», без повторных попыток). */
public class BtConnectReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        String act = intent.getAction();
        boolean connected = BluetoothDevice.ACTION_ACL_CONNECTED.equals(act);
        boolean disconnected = BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(act);
        if (!connected && !disconnected) return;
        BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (dev == null) return;
        String mode = CompanionService.deviceModes(ctx).get(dev.getAddress());
        if (mode == null) return;   // устройство не выбрано — игнор
        Intent s = new Intent(ctx, CompanionService.class);
        s.putExtra("mac", dev.getAddress());
        if (disconnected) {
            if (!"FULL".equals(mode)) return;
            s.setAction(CompanionService.ACT_ACL_GONE);
        } else if ("FULL".equals(mode)) {
            s.setAction(CompanionService.ACT_BT_CONNECTED);
        } else if ("MUSIC".equals(mode)) {
            s.setAction(CompanionService.ACT_MUSIC_ONLY);
        } else return;
        android.util.Log.i("iJoyCompBT", (connected ? "ACL_CONNECTED" : "ACL_DISCONNECTED") + " · " + mode);
        try {
            ctx.startForegroundService(s);
        } catch (RuntimeException foregroundError) {
            try { ctx.startService(s); }
            catch (RuntimeException error) {
                CompanionService.log("Bluetooth: Android не запустил сервис · " + foregroundError.getClass().getSimpleName());
                android.util.Log.w("iJoyCompBT", "Не запустился CompanionService", foregroundError);
            }
        }
    }
}
