package com.vinnineo.ijoycompanion;

import android.content.Context;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.SystemClock;

/** v0.25: GPS телефона — второй канал для даша (корреляция с GPS ГУ). */
public class PhoneGps {
    public interface Listener { void onPhoneGps(Location l, int satsUsed, int satsTotal, long ageSec); }

    private final Context ctx;
    private LocationManager lm;
    private Location last;
    private long lastElapsed;
    private int satsUsed, satsTotal;
    private Listener listener;
    private boolean gpsRegistered, networkRegistered;
    private LocationListener ll;   // v0.30: храните для stop()
    private GnssStatus.Callback gnssCb;   // v0.30: храните для stop()

    public PhoneGps(Context ctx) { this.ctx = ctx.getApplicationContext(); }
    public void setListener(Listener l) { listener = l; }

    public void start() {
        lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        if (ll == null) ll = new LocationListener() {
            @Override public void onLocationChanged(Location l) {
                if (l != null) { last = l; lastElapsed = l.getElapsedRealtimeNanos() / 1000000L; fire(); }
            }
            @Override public void onStatusChanged(String p, int s, Bundle e) {}
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
        };
        if (!networkRegistered) networkRegistered = register(LocationManager.NETWORK_PROVIDER, 5000);
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        if (!gpsRegistered) gpsRegistered = register(LocationManager.GPS_PROVIDER, 1000);
        if (gpsRegistered && gnssCb == null) {
            GnssStatus.Callback callback = new GnssStatus.Callback() {
                @Override public void onSatelliteStatusChanged(GnssStatus s) {
                    satsTotal = s.getSatelliteCount(); satsUsed = 0;
                    for (int i = 0; i < satsTotal; i++) if (s.usedInFix(i)) satsUsed++;
                }
            };
            try {
                if (lm.registerGnssStatusCallback(callback)) gnssCb = callback;
            } catch (SecurityException | IllegalArgumentException ignored) {}
        }
    }

    private boolean register(String provider, long interval) {
        try {
            lm.requestLocationUpdates(provider, interval, 0, ll);
            return true;
        } catch (SecurityException | IllegalArgumentException ignored) {
            return false;
        }
    }

    /** v0.30: снять обновления + GnssStatus (иначе накопление при каждом рестарте сервиса в том же процессе). */
    public void stop() {
        if (lm != null) {
            if (ll != null) try { lm.removeUpdates(ll); } catch (Throwable ignored) {}
            if (gnssCb != null) try { lm.unregisterGnssStatusCallback(gnssCb); } catch (Throwable ignored) {}
        }
        gpsRegistered = false;
        networkRegistered = false;
        ll = null;
        gnssCb = null;
    }

    private void fire() {
        if (listener != null && last != null)
            listener.onPhoneGps(last, satsUsed, satsTotal, (SystemClock.elapsedRealtime() - lastElapsed) / 1000);
    }
}
