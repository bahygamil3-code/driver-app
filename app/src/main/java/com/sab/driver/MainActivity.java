package com.sab.driver;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebSettings;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

/**
 * يلفّ صفحة الطيار (PWA) جوه WebView، ويشغّل خدمة في المقدمة (Foreground Service)
 * عشان الصوت والاهتزاز والـ GPS يفضلوا شغالين حتى لو التطبيق في الخلفية أو الموبايل مقفول.
 */
public class MainActivity extends AppCompatActivity {

    private WebView web;
    // ===== شاشة «مفيش اتصال» + إعادة المحاولة لوحدها =====
    private android.widget.FrameLayout root;
    private android.view.View offline;
    private android.widget.TextView offlineMsg;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean loadFailed = false;     // التحميل الحالي فشل؟
    private int retries = 0;
    private android.net.ConnectivityManager.NetworkCallback netCb;
    private final Runnable retryTask = this::retryNow;
    // علم بيقول هل التطبيق قدّام المستخدم دلوقتي — الخدمة بتستخدمه عشان تطلّع تنبيه ناتيف بس وهو في الخلفية
    public static volatile boolean isForeground = false;
    private static final String PREFS = "driver_prefs";
    private static final String KEY_URL = "driver_url";
    static final String KEY_TOKEN = "device_token";
    static final String KEY_DRIVER_ID = "driver_id";
    private static final int REQ_PERMS = 101;

    /** جسر JavaScript: صفحة الكابتن بتنده DriverBridge.saveAuth(driverId, token) */
    public class DriverBridge {
        @android.webkit.JavascriptInterface
        public void saveAuth(String driverId, String token) {
            if (token == null || token.isEmpty()) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_TOKEN, token)
                .putString(KEY_DRIVER_ID, driverId == null ? "" : driverId)
                .apply();
        }
        /** الصفحة بعتت الموقع بنفسها، فالتطبيق ما يكررش */
        @android.webkit.JavascriptInterface
        public void webGps() { LocationTracker.lastWeb = System.currentTimeMillis(); }
        /** يفتح الاتجاهات في خرائط جوجل، والتتبع بيفضل شغال */
        @android.webkit.JavascriptInterface
        public void openNav(String lat, String lng) {
            final double a, b;
            try { a = Double.parseDouble(lat); b = Double.parseDouble(lng); } catch (Exception e) { return; }
            ui.post(() -> {
                if (!openExternal(Uri.parse("google.navigation:q=" + a + "," + b)) && !openExternal(Uri.parse("geo:" + a + "," + b + "?q=" + a + "," + b)))
                    openExternal(Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + a + "," + b));
            });
        }
    }
    // الرابط الافتراضي لصفحة الطيار (الطيار مش محتاج يكتب حاجة)
    private static final String DEFAULT_URL = "https://appsgates.com/Delivery/index.php?route=driver";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // خلي الشاشة ما تطفيش والتطبيق شغّال
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        root = new android.widget.FrameLayout(this);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        root.addView(buildOfflineView(), new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setGeolocationEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false); // يسمح للصوت يشتغل بدون لمس
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);

        // جسر JS: صفحة الكابتن بتسلّم التوكن الدائم للتطبيق عشان الخدمة تفحص السيرفر بدون جلسة
        web.addJavascriptInterface(new DriverBridge(), "DriverBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) { loadFailed = false; }
            @Override public void onReceivedError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceError er) {
                if (rq.isForMainFrame()) showOffline(String.valueOf(er.getDescription()));
            }
            @Override public void onReceivedHttpError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceResponse rs) {
                if (rq.isForMainFrame() && rs.getStatusCode() >= 500) showOffline("HTTP " + rs.getStatusCode());
            }
            @Override public void onPageFinished(WebView v, String url) {
                if (!loadFailed) { retries = 0; ui.removeCallbacks(retryTask); offline.setVisibility(android.view.View.GONE); }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, String url) {
                Uri u = Uri.parse(url); String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
                if (sc.equals("http") || sc.equals("https")) {
                    // صفحات البرنامج جوه التطبيق، وأي موقع تاني (واتساب، خرائط) يفتح بره
                    String home = Uri.parse(baseUrl()).getHost();
                    if (home != null && home.equalsIgnoreCase(u.getHost())) return false;
                    openExternal(u); return true;
                }
                if (sc.equals("tel") || sc.equals("geo") || sc.equals("whatsapp") || sc.equals("google.navigation") || sc.equals("sms") || sc.equals("mailto")) { openExternal(u); return true; }
                return !sc.equals("about") && !sc.equals("data") && !sc.equals("blob");
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            // امنح صفحة الطيار إذن الموقع تلقائيًا
            @Override public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                cb.invoke(origin, true, false);
            }
            // امنح الكاميرا/المايك لو احتاجهم (إثبات التسليم مستقبلاً)
            @Override public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });

        requestRuntimePermissions();
        requestBatteryExemption();
        startKeepAlive();
        watchNetwork();
        loadDriverUrl();
    }

    // ===================== انقطاع الاتصال =====================
    private android.view.View buildOfflineView() {
        float d = getResources().getDisplayMetrics().density;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setGravity(android.view.Gravity.CENTER);
        box.setBackgroundColor(0xFF0F172A);
        box.setPadding((int) (24 * d), (int) (24 * d), (int) (24 * d), (int) (24 * d));
        box.setClickable(true);
        android.widget.TextView title = new android.widget.TextView(this);
        title.setText("📡 مفيش اتصال بالبرنامج");
        title.setTextColor(0xFFFFFFFF); title.setTextSize(22); title.setGravity(android.view.Gravity.CENTER);
        offlineMsg = new android.widget.TextView(this);
        offlineMsg.setTextColor(0xFFCBD5E1); offlineMsg.setTextSize(16); offlineMsg.setGravity(android.view.Gravity.CENTER);
        offlineMsg.setPadding(0, (int) (14 * d), 0, (int) (22 * d));
        android.widget.Button b = new android.widget.Button(this);
        b.setText("حاول دلوقتي"); b.setTextSize(18);
        b.setOnClickListener(v -> { retries = 0; retryNow(); });
        box.addView(title); box.addView(offlineMsg); box.addView(b);
        box.setVisibility(android.view.View.GONE);
        offline = box;
        return box;
    }

    private void showOffline(final String why) {
        loadFailed = true;
        final int[] steps = {5, 10, 20, 30};
        final int sec = steps[Math.min(retries, steps.length - 1)];
        retries++;
        offlineMsg.setText("بنحاول تاني لوحدنا كل شوية…\n\n" + why);
        offline.setVisibility(android.view.View.VISIBLE);
        ui.removeCallbacks(retryTask);
        ui.postDelayed(retryTask, sec * 1000L);
        // نفرّق: النت نفسه مقطوع، ولا النت شغال والسيرفر بس هو اللي مش بيرد
        new Thread(() -> {
            boolean net = false;
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL("https://www.gstatic.com/generate_204").openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(6000);
                net = c.getResponseCode() == 204;
            } catch (Throwable ignored) {
            } finally { if (c != null) c.disconnect(); }
            final String m = net
                ? "النت شغال، بس السيرفر مش بيرد على الشبكة دي.\nجرّب واي فاي أو شريحة تانية، وبلّغ الإدارة."
                : "النت مقطوع أو ضعيف على الموبايل.\nاتأكد إن الباقة شغالة أو جرّب واي فاي.";
            ui.post(() -> { if (loadFailed) offlineMsg.setText(m + "\n\nبنحاول تاني لوحدنا…\n" + why); });
        }, "net-check").start();
    }

    private void retryNow() {
        ui.removeCallbacks(retryTask);
        if (!loadFailed) return;
        String u = web.getUrl();
        if (u != null && u.startsWith("http")) web.reload(); else loadDriverUrl();
    }

    // النت رجع؟ حمّل على طول من غير ما نستنى الدور
    private void watchNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            netCb = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(@NonNull android.net.Network n) { ui.postDelayed(MainActivity.this::retryNow, 1500); }
            };
            cm.registerDefaultNetworkCallback(netCb);
        } catch (Throwable ignored) { netCb = null; }
    }

    // اطلب إعفاء التطبيق من تحسين البطارية عشان النظام ما يوقّفش الخدمة وهو مقفول
    private void requestBatteryExemption() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent i = new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            }
        } catch (Throwable ignored) {}
    }

    private String baseUrl() {
        String url = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_URL, "");
        return url == null || url.isEmpty() ? DEFAULT_URL : url;   // يفتح على طول من غير ما يسأل
    }

    private void loadDriverUrl() { web.loadUrl(baseUrl()); }

    private boolean openExternal(Uri u) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true; }
        catch (Throwable e) { return false; }
    }

    // ===================== التأكد إن التتبع هيشتغل في الخلفية =====================
    private boolean asked = false;
    private AlertDialog askDlg;

    private void checkTracking() {
        if (askDlg != null && askDlg.isShowing()) return;
        android.location.LocationManager lm = (android.location.LocationManager) getSystemService(LOCATION_SERVICE);
        boolean on = false;
        try { on = lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER); } catch (Throwable ignored) {}
        if (!on) { ask("الـ GPS مقفول", "افتح الموقع من إعدادات الموبايل عشان الإدارة تشوفك لما توصل.", new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)); return; }
        boolean fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean bg = Build.VERSION.SDK_INT < 29 || ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if ((!fine || !bg) && !asked) {
            asked = true;
            ask("إذن الموقع ناقص", "افتح الأذونات ← الموقع، واختار «السماح طول الوقت» ومعاها «الموقع الدقيق».\n\nالموقع بيتبعت وقت الشغل بس: وانت معاك أوردر أو شيفت مفتوح، أو في خلال 3 ساعات من آخر أوردر أو آخر مرة فتحت التطبيق.",
                new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        }
    }

    private void ask(String title, String msg, final Intent go) {
        askDlg = new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("افتح الإعدادات", (d, w) -> { try { startActivity(go); } catch (Throwable ignored) {} })
            .setNegativeButton("بعدين", null).show();
    }

    // أول تشغيل: اطلب رابط صفحة الطيار (يتسجّل ومايتسألش تاني)
    private void askForUrl() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("https://your-domain.com/?route=driver");
        input.setText("https://");
        new AlertDialog.Builder(this)
            .setTitle("رابط صفحة الطيار")
            .setMessage("اكتب رابط صفحة الطيار بتاعة النظام")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("حفظ ودخول", (d, w) -> {
                String url = input.getText().toString().trim();
                if (url.length() < 10) { askForUrl(); return; }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, url).apply();
                web.loadUrl(url);
            })
            .show();
    }

    private void requestRuntimePermissions() {
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty())
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int req, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        startKeepAlive();   // الإذن اتاخد: شغّل التتبع على طول
        // اطلب إذن الموقع في الخلفية بعد الموافقة على الموقع العادي (أندرويد 10+)
        if (Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_PERMS + 1);
            Toast.makeText(this, "اختر «السماح طول الوقت» للموقع عشان التتبع يفضل شغّال", Toast.LENGTH_LONG).show();
        }
    }

    private void startKeepAlive() {
        Intent i = new Intent(this, KeepAliveService.class);
        try { if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i); } catch (Throwable ignored) {}
    }

    // مهم: ما نوقّفش مؤقتات الصفحة لما التطبيق يروح للخلفية — عشان الصوت والبولينج يفضلوا شغالين
    @Override protected void onPause() {
        super.onPause();
        isForeground = false;
        markOpen();
        // احفظ الكوكيز (جلسة الدخول) عشان الخدمة تقدر تفحص السيرفر وهو في الخلفية
        try { android.webkit.CookieManager.getInstance().flush(); } catch (Throwable ignored) {}
        // لا نستدعي web.onPause() عمدًا — عشان البولينج والصوت يفضلوا شغالين
    }

    private final Runnable checkTask = () -> { if (isForeground && !isFinishing()) checkTracking(); };
    private void markOpen() { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putLong(KeepAliveService.KEY_LAST_OPEN, System.currentTimeMillis()).apply(); }

    @Override protected void onResume() {
        super.onResume();
        isForeground = true;
        markOpen();
        startKeepAlive();
        ui.postDelayed(checkTask, 4000);
        web.resumeTimers();
        retryNow();
        // الكابتن فتح التطبيق — وقّف أي رنين تنبيه شغّال
        KeepAliveService.requestStopAlarm(this);
    }

    @Override public void onBackPressed() {
        if (web.canGoBack()) web.goBack(); else moveTaskToBack(true); // ما يقفلش — يروح للخلفية
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        try { if (netCb != null) ((android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb); } catch (Throwable ignored) {}
        try { if (askDlg != null) askDlg.dismiss(); } catch (Throwable ignored) {}
        // الخدمة بتفضل شغالة: قفل الشاشة أو التطبيق ما يوقفش التتبع وقت الشغل
        super.onDestroy();
    }
}
