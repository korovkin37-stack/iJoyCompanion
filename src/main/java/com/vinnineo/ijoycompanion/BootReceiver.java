package com.vinnineo.ijoycompanion;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Автостарт сервиса после загрузки телефона. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Intent s = new Intent(ctx, CompanionService.class);
        try {
            ctx.startForegroundService(s);
        } catch (RuntimeException foregroundError) {
            try { ctx.startService(s); }
            catch (RuntimeException error) {
                android.util.Log.w("iJoyCompBT", "Android не запустил сервис после загрузки", foregroundError);
            }
        }
    }
}
