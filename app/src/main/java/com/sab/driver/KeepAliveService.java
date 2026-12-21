package com.sab.driver;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * خدمة في المقدمة بإشعار ثابت + Wake Lock، وكمان بتفحص السيرفر دوريًا (Native Polling)
 * عشان تطلّع تنبيه ناتيف بأوردر جديد حتى لو التطبيق في الخلفية أو مقفول —
 * من غير ما تعتمد على صفحة الويب اللي بتقف لما التطبيق يروح للخلفية.
 */
public class KeepAliveService extends Service {

    private static final String CH_KEEP   = "driver_keepalive";    // الإشعار الثابت (هادئ)
    private static final String CH_ORDERS = "driver_orders_v2";    // تنبيه الأوردرات (عالي، الصوت/الاهتزاز من المنبّه المستمر)
    private static final String PREFS = "driver_prefs";
    private static final String KEY_URL = "driver_url";
    private static final String KEY_LAST_ID = "last_order_id";
    private static final String DEFAULT_URL = "https://appsgates.com/Delivery/index.php?route=driver";
    private static final long POLL_MS = 20000;  // كل 20 ثانية

    private static final String ACTION_STOP_ALARM = "com.sab.driver.STOP_ALARM";
    private static final long ALARM_MAX_MS = 120000; // أقصى مدة رنين مستمر (دقيقتين) لو محدش رد

    private PowerManager.WakeLock wakeLock;
    private volatile boolean running = true;
    private Thread poller;

    // تنبيه مستمر (صوت منبّه + اهتزاز) لحد ما الكابتن يفتح التطبيق أو يدوس إيقاف
    private MediaPlayer alarmPlayer;
    private Vibrator vibrator;
    private Handler alarmHandler;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannels();

        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));

        Notification n = new Notification.Builder(this, CH_KEEP)
            .setContentTitle("كابتن الدليفري شغّال")
            .setContentText("التتبع والتنبيهات شغّالة في الخلفية")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, n);
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "driver:keepalive");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();

        startPolling();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP_ALARM.equals(intent.getAction())) {
            stopAlarm();
        }
        return START_STICKY;
    }

    /** يوقف الرنين — بينده من زرار الإشعار أو لما الكابتن يفتح التطبيق. */
    public static void requestStopAlarm(Context ctx) {
        Intent i = new Intent(ctx, KeepAliveService.class);
        i.setAction(ACTION_STOP_ALARM);
        try { ctx.startService(i); } catch (Throwable ignored) {}
    }

    // ===================== الفحص الدوري الناتيف =====================
    private void startPolling() {
        if (poller != null) return;
        poller = new Thread(() -> {
            // أول دورة: نضبط آخر رقم معروف من غير تنبيه (عشان ما نزعّقش للأوردرات القديمة)
            boolean firstRun = getPrefs().getLong(KEY_LAST_ID, -1) < 0;
            while (running) {
                try {
                    // نفضّل firstRun صامت لحد أول فحص ناجح فيه جلسة فعلية (عشان ما نزعّقش للأوردرات القايمة)
                    boolean polled = pollOnce(firstRun);
                    if (polled) firstRun = false;
                } catch (Throwable ignored) {}
                try { Thread.sleep(POLL_MS); } catch (InterruptedException e) { break; }
            }
        }, "driver-poller");
        poller.setDaemon(true);
        poller.start();
    }

    /** يرجّع true لو تم فحص ناجح (رد 200) — بالتوكن الدائم أو بالجلسة. */
    private boolean pollOnce(boolean silentInit) throws Exception {
        String token = getPrefs().getString("device_token", "");
        String pollUrl = buildPollUrl(token);

        HttpURLConnection c = (HttpURLConnection) new URL(pollUrl).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(12000);
        c.setReadTimeout(12000);
        c.setRequestProperty("Accept", "application/json");
        if (token == null || token.isEmpty()) {
            // مفيش توكن لسه — جرّب بجلسة الـ WebView (كوكي)
            String cookie = CookieManager.getInstance().getCookie(pollUrl);
            if (cookie == null || cookie.isEmpty()) { c.disconnect(); return false; }
            c.setRequestProperty("Cookie", cookie);
        }
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); return false; }

        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
            String line; while ((line = br.readLine()) != null) sb.append(line);
        }
        c.disconnect();

        JSONObject root = new JSONObject(sb.toString());
        if (!root.optBoolean("ok", false)) return true;
        JSONArray orders = root.optJSONArray("orders");
        if (orders == null) return true;

        long lastSeen = getPrefs().getLong(KEY_LAST_ID, 0);
        long maxId = lastSeen;
        // الأوردرات مرتّبة تنازليًا (الأحدث الأول)
        for (int i = 0; i < orders.length(); i++) {
            JSONObject o = orders.optJSONObject(i);
            if (o == null) continue;
            long id = o.optLong("id", 0);
            if (id > maxId) maxId = id;
            if (!silentInit && id > lastSeen) {
                // أوردر جديد — طلّع تنبيه (بس لو التطبيق مش قدّام المستخدم)
                if (!MainActivity.isForeground) {
                    String num = o.optString("order_number", String.valueOf(id));
                    String branch = o.optString("branch_name", "");
                    String cust = o.optString("customer_name", "");
                    String body = "فرع " + branch + (cust.isEmpty() ? "" : " — " + cust);
                    showOrderNotification((int) id, "🛵 أوردر جديد #" + num, body);
                }
            }
        }
        if (maxId != lastSeen) {
            getPrefs().edit().putLong(KEY_LAST_ID, maxId).apply();
        }
        return true;
    }

    private String buildPollUrl(String token) {
        String base = getPrefs().getString(KEY_URL, "");
        if (base == null || base.isEmpty()) base = DEFAULT_URL;
        // شيل الكويري (?route=...) واستبدل آخر جزء (index.php) بـ api.php?endpoint=driver_poll
        int q = base.indexOf('?');
        if (q >= 0) base = base.substring(0, q);
        int slash = base.lastIndexOf('/');
        String dir = slash >= 0 ? base.substring(0, slash + 1) : base + "/";
        String url = dir + "api.php?endpoint=driver_poll";
        if (token != null && !token.isEmpty()) {
            try { url += "&token=" + java.net.URLEncoder.encode(token, "UTF-8"); } catch (Exception e) {}
        }
        return url;
    }

    private void showOrderNotification(int id, String title, String body) {
        int immut = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, id, open, PendingIntent.FLAG_UPDATE_CURRENT | immut);

        // زرار «تم / إيقاف الصوت» يوقّف الرنين
        Intent stop = new Intent(this, KeepAliveService.class).setAction(ACTION_STOP_ALARM);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | immut);

        Notification.Builder b = new Notification.Builder(this, CH_ORDERS)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_MAX)
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)   // يظهر بقوة حتى والشاشة مقفولة
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "تم / إيقاف الصوت", stopPi);

        if (Build.VERSION.SDK_INT < 26) {
            b.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM));
            b.setVibrate(new long[]{0, 700, 500, 700, 500});
        }
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(100000 + id, b.build());

        // ابدأ الرنين المستمر (صوت منبّه + اهتزاز) لحد ما يفتح التطبيق أو يدوس إيقاف
        startAlarm();
    }

    private void startAlarm() {
        stopAlarm(); // اقفل أي رنين قديم الأول
        // صوت متكرّر على ستريم المنبّه (بيرنّ حتى والموبايل على صامت/اهتزاز)
        try {
            Uri snd = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM);
            if (snd == null) snd = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            if (snd == null) snd = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            alarmPlayer = new MediaPlayer();
            alarmPlayer.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            alarmPlayer.setDataSource(this, snd);
            alarmPlayer.setLooping(true);
            alarmPlayer.prepare();
            alarmPlayer.start();
        } catch (Throwable ignored) {}
        // اهتزاز متكرّر (loop)
        try {
            vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            long[] pattern = {0, 700, 500};
            if (vibrator != null) {
                if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                else vibrator.vibrate(pattern, 0);
            }
        } catch (Throwable ignored) {}
        // أمان: اقفل تلقائي بعد مدة لو محدش رد
        if (alarmHandler == null) alarmHandler = new Handler(Looper.getMainLooper());
        alarmHandler.removeCallbacksAndMessages(null);
        alarmHandler.postDelayed(this::stopAlarm, ALARM_MAX_MS);
    }

    private void stopAlarm() {
        try { if (alarmPlayer != null) { alarmPlayer.stop(); alarmPlayer.release(); alarmPlayer = null; } } catch (Throwable ignored) {}
        try { if (vibrator != null) { vibrator.cancel(); } } catch (Throwable ignored) {}
        try { if (alarmHandler != null) alarmHandler.removeCallbacksAndMessages(null); } catch (Throwable ignored) {}
    }

    private SharedPreferences getPrefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NotificationManager.class);
            NotificationChannel keep = new NotificationChannel(CH_KEEP, "تشغيل الكابتن في الخلفية", NotificationManager.IMPORTANCE_LOW);
            keep.setShowBadge(false);
            nm.createNotificationChannel(keep);

            // channel عالي الأهمية (عشان يظهر heads-up) لكن صامت — الصوت والاهتزاز بيجوا من المنبّه المستمر
            NotificationChannel orders = new NotificationChannel(CH_ORDERS, "تنبيهات الأوردرات الجديدة", NotificationManager.IMPORTANCE_HIGH);
            orders.setDescription("تنبيه فوري عند إسناد أوردر جديد للكابتن");
            orders.enableVibration(false);
            orders.setSound(null, null);
            orders.enableLights(true);
            nm.createNotificationChannel(orders);
        }
    }

    // لما الكابتن يشيل التطبيق من المهام — جدوِل إعادة تشغيل الخدمة بعد ثانيتين (محاولة إحياء)
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            int immut = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            Intent restart = new Intent(getApplicationContext(), KeepAliveService.class);
            restart.setPackage(getPackageName());
            PendingIntent pi = PendingIntent.getService(this, 11, restart, PendingIntent.FLAG_ONE_SHOT | immut);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am != null) am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 2000, pi);
        } catch (Throwable ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        stopAlarm();
        if (poller != null) poller.interrupt();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
