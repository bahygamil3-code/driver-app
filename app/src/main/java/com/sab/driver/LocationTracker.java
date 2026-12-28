package com.sab.driver;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * بيبعت موقع الطيار من التطبيق نفسه (مش من صفحة الويب)، فبيفضل شغال والشاشة مقفولة أو وخرائط جوجل مفتوحة.
 * النقط اللي ما اتبعتتش بسبب النت بتتحفظ وتتبعت بترتيبها لما يرجع.
 */
class LocationTracker implements LocationListener {
    static volatile long lastWeb = 0;            // آخر مرة الصفحة بعتت الموقع بنفسها
    private static final long MOVE_MS = 8000;    // وهو ماشي: كل 8 ثواني
    private static final long STILL_MS = 30000;  // وهو واقف: كل 30 ثانية (توفير بطارية)
    private static final int MAX_QUEUE = 900;    // حوالي ساعتين من غير نت
    private static final String KEY_QUEUE = "gps_queue";

    private final Context ctx;
    private final String endpoint;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private final AtomicBoolean sending = new AtomicBoolean(false);
    private final ArrayDeque<JSONObject> queue = new ArrayDeque<>();
    private final SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
    private HandlerThread thread;
    private LocationManager lm;
    private Location anchor, lastFix;
    private long anchorAt = 0, lastQueued = 0;
    volatile Boolean serverTrack = null;         // قرار السيرفر من آخر رد

    LocationTracker(Context c, String endpoint) {
        this.ctx = c; this.endpoint = endpoint;
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            JSONArray a = new JSONArray(prefs().getString(KEY_QUEUE, "[]"));
            for (int i = 0; i < a.length(); i++) queue.add(a.getJSONObject(i));
        } catch (Throwable ignored) {}
    }

    private SharedPreferences prefs() { return ctx.getSharedPreferences("driver_prefs", Context.MODE_PRIVATE); }

    static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    synchronized boolean isOn() { return thread != null; }

    synchronized void start() {
        if (thread != null || !hasPermission(ctx)) return;
        lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        thread = new HandlerThread("driver-gps");
        thread.start();
        Looper l = thread.getLooper();
        int ok = 0;
        // GPS للدقة، والشبكة/المدمج احتياطي جوه المباني
        for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, "fused"}) {
            try {
                if (!lm.getAllProviders().contains(p)) continue;
                lm.requestLocationUpdates(p, LocationManager.GPS_PROVIDER.equals(p) ? 4000L : 10000L, 0f, this, l);
                ok++;
            } catch (Throwable ignored) {}
        }
        if (ok == 0) stop();
    }

    synchronized void stop() {
        try { if (lm != null) lm.removeUpdates(this); } catch (Throwable ignored) {}
        if (thread != null) thread.quitSafely();
        thread = null; lastFix = null; anchor = null;
    }

    void shutdown() { stop(); save(); net.shutdown(); }

    // ===================== النقط =====================
    @Override
    public void onLocationChanged(Location f) {
        if (f == null) return;
        long now = System.currentTimeMillis();
        // إشارة الشبكة أقل دقة: ما ناخدهاش لو عندنا موقع أدق من أقل من 25 ثانية
        if (lastFix != null && now - lastFix.getTime() < 25000 && f.getAccuracy() > Math.max(40f, lastFix.getAccuracy() * 1.5f)) return;
        if (Math.abs(now - f.getTime()) > 60000 && f.getTime() < now - 60000) return;   // نقطة قديمة من الكاش
        lastFix = f;

        if (anchor == null || f.distanceTo(anchor) > Math.max(25f, f.getAccuracy())) { anchor = f; anchorAt = now; }
        boolean still = now - anchorAt > 180000;
        if (now - lastQueued < (still ? STILL_MS : MOVE_MS)) return;
        if (now - lastWeb < 20000) return;       // الصفحة مفتوحة وبتبعت بنفسها
        lastQueued = now;
        try {
            JSONObject o = new JSONObject();
            o.put("lat", f.getLatitude()); o.put("lng", f.getLongitude());
            o.put("accuracy_m", Math.max(1, Math.round(f.hasAccuracy() ? f.getAccuracy() : 50f)));
            if (f.hasSpeed()) o.put("speed_kmh", Math.round(f.getSpeed() * 36f) / 10.0);
            o.put("recorded_at", iso.format(new Date(now)));
            int b = battery(); if (b >= 0) o.put("battery_pct", b);
            if (f.isFromMockProvider()) o.put("is_mock", true);
            synchronized (queue) { queue.add(o); while (queue.size() > MAX_QUEUE) queue.poll(); }
        } catch (Throwable ignored) {}
        flush();
    }

    // لازم يتكتبوا: على أندرويد القديم النظام بينده عليهم والتطبيق بيقفل لو مش موجودين
    @Override public void onStatusChanged(String p, int s, Bundle b) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}

    private int battery() {
        try {
            Intent i = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            return l < 0 ? -1 : Math.round(l * 100f / s);
        } catch (Throwable e) { return -1; }
    }

    // ===================== الإرسال =====================
    void flush() {
        if (!sending.compareAndSet(false, true)) return;
        try {
            net.execute(() -> {
                try { while (sendBatch()) { /* لحد ما الطابور يخلص */ } }
                catch (Throwable ignored) { save(); }
                finally { sending.set(false); }
            });
        } catch (Throwable e) { sending.set(false); }
    }

    /** بيبعت لحد 50 نقطة. true لو لسه فيه نقط تتبعت. */
    private boolean sendBatch() throws Exception {
        String token = prefs().getString("device_token", "");
        JSONArray pts = new JSONArray();
        synchronized (queue) { for (JSONObject o : queue) { if (pts.length() >= 50) break; pts.put(o); } }
        if (pts.length() == 0 || token == null || token.isEmpty()) return false;
        JSONObject body = new JSONObject();
        body.put("points", pts); body.put("app", BuildConfig.VERSION_NAME); body.put("sdk", Build.VERSION.SDK_INT);
        HttpURLConnection c = (HttpURLConnection) new URL(endpoint).openConnection();
        try {
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setConnectTimeout(12000); c.setReadTimeout(20000);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("X-Driver-Token", token);
            try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes("UTF-8")); }
            int code = c.getResponseCode();
            if (code != 200) { save(); return false; }      // هنجرب تاني مع النقطة الجاية
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String line; while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject r = new JSONObject(sb.toString());
            if (!r.optBoolean("ok", false)) { save(); return false; }
            if (r.has("track")) serverTrack = r.optBoolean("track");
            boolean more;
            synchronized (queue) {
                for (int i = 0; i < pts.length(); i++) queue.remove((JSONObject) pts.get(i));
                more = !queue.isEmpty();
            }
            if (!more) save();
            return more;
        } finally { c.disconnect(); }
    }

    private void save() {
        try {
            JSONArray a = new JSONArray();
            synchronized (queue) { for (JSONObject o : queue) a.put(o); }
            prefs().edit().putString(KEY_QUEUE, a.toString()).apply();
        } catch (Throwable ignored) {}
    }
}
