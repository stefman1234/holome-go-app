package asia.byond.holomego;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;
import android.webkit.WebView;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Remote diagnostics (user, 8 Dec 2026: "when it's opened on the robot it's just a black screen").
 *
 * Everything the app sees is written to a log: its own steps, every page load and error from the
 * WebView, the page's console (uncaught errors included), the app's own logcat (Chromium's lines
 * come from this process too) and a crash, if there is one. The log goes to the app's server
 * (POST /holomegoapk/diag) every few seconds and survives a crash or a lost connection.
 *
 * Screenshots: the server's answer can ask for one; the app then copies its own window (what is
 * actually on the screen, WebView included) and posts it as a JPEG to /holomegoapk/diag/screenshot.
 * It also takes one by itself 20 seconds after it starts.
 *
 * The device has a short id (the corner menu shows it) so the right tablet can be picked out at
 * omar.byond.asia/holomegoapk/diag.
 */
final class Diag {
    static final String TAG = "HoloMeGO";
    static final int MAX_LINES = 6000;          // kept in memory until sent
    static final int MAX_LINE = 4000;           // characters per line
    static final int BATCH = 1500;              // lines per upload
    static final long FAST_MS = 5_000;          // upload this often for the first few minutes
    static final long SLOW_MS = 20_000;         // then this often
    static final long FAST_FOR_MS = 5 * 60_000;
    static final long FIRST_SHOT_MS = 20_000;
    static final int SHOT_MAX_SIDE = 1280;

    interface Host {
        /** The server the page comes from, e.g. https://omar.byond.asia */
        String server();
        /** The activity whose window a screenshot copies; null when there is none on screen. */
        Activity activity();
        /** The page's state as JSON, collected on the main thread; called back with null if there is no page. */
        void pageState(ValueCallback cb);
    }

    interface ValueCallback { void onValue(String json); }

    static Diag instance;

    final Context app;
    final Host host;
    final String id;
    final long startedAt = SystemClock.elapsedRealtime();
    final ArrayDeque<String> lines = new ArrayDeque<>();
    final Handler main = new Handler(Looper.getMainLooper());
    final Handler net;
    final File crashFile;
    final SimpleDateFormat clock = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    final Runnable uploadTask = this::upload;
    long seq;
    int dropped;
    volatile boolean shotInFlight;
    String lastServerError;
    /** Set when the device clock is so far off that HTTPS fails: certificates are then checked at the server's time. */
    volatile long serverClockOffset;
    volatile boolean checkAtServerTime;

    static Diag start(Context context, Host host) {
        if (instance == null) instance = new Diag(context.getApplicationContext(), host);
        return instance;
    }

    /** Logs from anywhere; a no-op before start(). */
    static void log(String line) {
        Log.i(TAG, line);
        if (instance != null) instance.add("app", line);
    }

    static void warn(String line, Throwable error) {
        Log.w(TAG, line, error);
        if (instance != null) instance.add("app", line + (error == null ? "" : "\n" + stack(error)));
    }

    private Diag(Context app, Host host) {
        this.app = app;
        this.host = host;
        SharedPreferences prefs = app.getSharedPreferences("holomego", Context.MODE_PRIVATE);
        String saved = prefs.getString("diagId", null);
        if (saved == null) {
            saved = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            prefs.edit().putString("diagId", saved).apply();
        }
        id = saved;
        crashFile = new File(app.getFilesDir(), "diag-crash.txt");
        HandlerThread thread = new HandlerThread("HoloMeGO-diag");
        thread.start();
        net = new Handler(thread.getLooper());

        catchCrashes();
        add("app", "---- HoloMe GO " + versionName() + " started (pid " + Process.myPid() + ", diag id " + id + ") ----");
        add("app", "device " + deviceInfo().toString());
        readLastCrash();
        readLogcat();
        net.postDelayed(uploadTask, 1500);
        main.postDelayed(() -> screenshot("auto: 20 s after start"), FIRST_SHOT_MS);
    }

    String deviceId() { return id; }

    synchronized void add(String source, String text) {
        if (text == null) text = "null";
        if (text.length() > MAX_LINE) text = text.substring(0, MAX_LINE) + "… (" + text.length() + " chars)";
        lines.addLast(clock.format(new Date()) + " +" + (SystemClock.elapsedRealtime() - startedAt) / 1000.0 + "s [" + source + "] " + text);
        while (lines.size() > MAX_LINES) {
            lines.removeFirst();
            dropped++;
        }
    }

    // ---------- what the device is ----------

    JSONObject deviceInfo() {
        JSONObject o = new JSONObject();
        try {
            o.put("manufacturer", Build.MANUFACTURER).put("brand", Build.BRAND).put("model", Build.MODEL)
                    .put("device", Build.DEVICE).put("product", Build.PRODUCT).put("hardware", Build.HARDWARE)
                    .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
                    .put("fingerprint", Build.FINGERPRINT).put("abis", new JSONArray(Build.SUPPORTED_ABIS));
            PackageInfo webView = WebView.getCurrentWebViewPackage();
            o.put("webView", webView == null ? "none" : webView.packageName + " " + webView.versionName);
            DisplayMetrics dm = app.getResources().getDisplayMetrics();
            o.put("screen", dm.widthPixels + "x" + dm.heightPixels + " density " + dm.density + " (" + dm.densityDpi + " dpi)");
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mem);
            o.put("memory", "app class " + am.getMemoryClass() + " MB, large " + am.getLargeMemoryClass() + " MB, device "
                    + mem.totalMem / 1048576 + " MB total, " + mem.availMem / 1048576 + " MB free, low " + mem.lowMemory);
            o.put("glEs", Integer.toHexString(am.getDeviceConfigurationInfo().reqGlEsVersion));
            o.put("network", networkInfo());
            o.put("clock", new Date().toString());
            o.put("locale", Locale.getDefault().toString());
        } catch (Exception e) {
            try { o.put("error", e.toString()); } catch (Exception ignored) { }
        }
        return o;
    }

    String networkInfo() {
        try {
            ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm.getActiveNetwork();
            if (n == null) return "no active network";
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c == null ? "active network, no capabilities" : c.toString();
        } catch (Exception e) {
            return "unknown (" + e + ")";
        }
    }

    String versionName() {
        try {
            return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    // ---------- crashes ----------

    void catchCrashes() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringBuilder out = new StringBuilder();
                synchronized (this) {
                    for (String line : lines) out.append(line).append('\n');
                }
                out.append("CRASH in thread ").append(thread.getName()).append('\n').append(stack(error));
                try (FileOutputStream f = new FileOutputStream(crashFile)) {
                    f.write(out.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
                // Nothing more can be done while crashing.
            }
            if (previous != null) previous.uncaughtException(thread, error);
        });
    }

    void readLastCrash() {
        if (!crashFile.exists()) return;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(crashFile.toPath()), StandardCharsets.UTF_8);
            String[] last = text.split("\n");
            int from = Math.max(0, last.length - 400);
            add("app", "the last run crashed; its final lines follow");
            for (int i = from; i < last.length; i++) add("last-run", last[i]);
        } catch (Exception e) {
            add("app", "couldn't read the last crash: " + e);
        }
        //noinspection ResultOfMethodCallIgnored
        crashFile.delete();
    }

    static String stack(Throwable error) {
        StringWriter s = new StringWriter();
        error.printStackTrace(new PrintWriter(s));
        return s.toString();
    }

    // ---------- this process's logcat (Chromium, WebView, Android's messages about the app) ----------

    void readLogcat() {
        Thread t = new Thread(() -> {
            java.lang.Process p = null;
            try {
                p = new ProcessBuilder("logcat", "-v", "threadtime", "--pid=" + Process.myPid())
                        .redirectErrorStream(true).start();
                BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = in.readLine()) != null) {
                    // The app's own lines are in the log already.
                    if (line.contains(" " + TAG + " ") || line.contains(" " + TAG + ":")) continue;
                    add("logcat", line);
                }
                add("app", "logcat ended");
            } catch (Exception e) {
                add("app", "logcat unavailable: " + e);
            } finally {
                if (p != null) p.destroy();
            }
        }, "HoloMeGO-logcat");
        t.setDaemon(true);
        t.start();
    }

    // ---------- upload ----------

    void upload() {
        net.removeCallbacks(uploadTask);
        JSONArray batch = new JSONArray();
        int lost;
        synchronized (this) {
            for (String line : lines) {
                if (batch.length() >= BATCH) break;
                batch.put(line);
            }
            lost = dropped;
        }
        boolean fast = SystemClock.elapsedRealtime() - startedAt < FAST_FOR_MS;
        long next = fast ? FAST_MS : SLOW_MS;
        try {
            JSONObject body = new JSONObject()
                    .put("id", id)
                    .put("seq", ++seq)
                    .put("app", new JSONObject().put("versionName", versionName()).put("package", app.getPackageName()))
                    .put("device", new JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                            .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT))
                    .put("uptimeMs", SystemClock.elapsedRealtime() - startedAt)
                    .put("deviceTime", System.currentTimeMillis())
                    .put("dropped", lost)
                    .put("lines", batch);
            HttpURLConnection c = open(host.server() + "/holomegoapk/diag", "application/json");
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
            int status = c.getResponseCode();
            String reply = read(status < 400 ? c.getInputStream() : c.getErrorStream());
            long serverDate = c.getHeaderFieldDate("Date", 0);
            c.disconnect();
            if (status != 200) throw new Exception("HTTP " + status + " " + reply);
            synchronized (this) {
                for (int i = 0; i < batch.length() && !lines.isEmpty(); i++) lines.removeFirst();
                dropped -= lost;
            }
            if (lastServerError != null) {
                add("app", "diag upload works again (it failed with: " + lastServerError + ")");
                lastServerError = null;
            }
            if (serverDate > 0 && seq == 1) {
                long skew = System.currentTimeMillis() - serverDate;
                add("app", "device clock is " + (skew / 1000) + " s " + (skew >= 0 ? "ahead of" : "behind") + " the server's");
            }
            JSONObject answer = new JSONObject(reply);
            if (answer.optBoolean("screenshot")) main.post(() -> screenshot("asked for by the server"));
            if (answer.optBoolean("state")) main.post(() -> logPageState("asked for by the server"));
            if (batch.length() >= BATCH) next = 500; // more to send
        } catch (Exception e) {
            if (!checkAtServerTime && isClockProblem(e)) {
                checkAtServerTime = learnServerTime();
                if (checkAtServerTime) next = 500;
            }
            String message = e.toString();
            if (!message.equals(lastServerError)) {
                Log.w(TAG, "diag upload failed: " + message);
                add("app", "diag upload failed: " + message);
                lastServerError = message;
            }
            next = Math.max(next, 15_000);
        }
        net.postDelayed(uploadTask, next);
    }

    HttpURLConnection open(String url, String type) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(20_000);
        c.setDoOutput(true);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", type);
        c.setRequestProperty("X-HoloMeGO-Diag", id);
        if (checkAtServerTime && c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setSSLSocketFactory(socketsCheckedAt(System.currentTimeMillis() - serverClockOffset));
        }
        return c;
    }

    // ---------- a device clock that is far off ----------

    /** True when HTTPS itself failed (Android says only "Chain validation failed" when the clock is off). */
    static boolean isClockProblem(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof javax.net.ssl.SSLHandshakeException || t instanceof java.security.cert.CertificateException) return true;
        }
        return false;
    }

    /**
     * Reads the server's clock from a plain-HTTP answer (CloudFront's redirect carries a Date header).
     * True when the device's clock is more than ten minutes off it, so certificates should be checked at
     * the server's time from now on.
     */
    boolean learnServerTime() {
        try {
            Uri u = Uri.parse(host.server());
            HttpURLConnection c = (HttpURLConnection) new URL("http://" + u.getHost() + "/health").openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(10_000);
            c.getResponseCode();
            long date = c.getHeaderFieldDate("Date", 0);
            c.disconnect();
            if (date <= 0) return false;
            long offset = System.currentTimeMillis() - date;
            if (Math.abs(offset) < 10 * 60_000) {
                add("app", "HTTPS failed but the device clock is right (" + offset / 1000 + " s off the server's)");
                return false;
            }
            serverClockOffset = offset;
            add("app", "THE DEVICE CLOCK IS WRONG: it says " + new Date() + ", the server says " + new Date(date)
                    + ". HTTPS (the page included) fails until the date and time are set right in Android's Settings."
                    + " Diagnostics now check certificates at the server's time.");
            return true;
        } catch (Exception e) {
            add("app", "couldn't read the server's clock: " + e);
            return false;
        }
    }

    /** Ordinary certificate checks (Android's trusted CAs, the host name), but at the given time. */
    static javax.net.ssl.SSLSocketFactory socketsCheckedAt(final long at) {
        try {
            final KeyStore cas = KeyStore.getInstance("AndroidCAStore");
            cas.load(null);
            X509TrustManager trust = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws java.security.cert.CertificateException {
                    throw new java.security.cert.CertificateException("not used");
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws java.security.cert.CertificateException {
                    Exception last = null;
                    // The server may send its root too; try the chain without its tail until one validates.
                    for (int n = chain.length; n >= 1; n--) {
                        try {
                            PKIXParameters p = new PKIXParameters(cas);
                            p.setRevocationEnabled(false);
                            p.setDate(new Date(at));
                            CertPathValidator.getInstance("PKIX").validate(
                                    CertificateFactory.getInstance("X.509").generateCertPath(Arrays.asList(chain).subList(0, n)), p);
                            return;
                        } catch (Exception e) {
                            last = e;
                        }
                    }
                    throw new java.security.cert.CertificateException("not trusted at the server's time", last);
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[] { trust }, null);
            return tls.getSocketFactory();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static String read(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---------- the page's state ----------

    void logPageState(String why) {
        host.pageState(json -> add("page-state", why + ": " + json));
    }

    // ---------- screenshots ----------

    /** Copies the app's window (what is on the screen, WebView included) and posts it. Main thread. */
    void screenshot(final String why) {
        if (shotInFlight) return;
        Activity activity = host.activity();
        if (activity == null || activity.isFinishing()) {
            add("app", "screenshot (" + why + ") skipped: the app isn't on screen");
            return;
        }
        final Window window = activity.getWindow();
        final View decor = window.getDecorView();
        int w = decor.getWidth(), h = decor.getHeight();
        if (w <= 0 || h <= 0) {
            add("app", "screenshot (" + why + ") skipped: the window has no size yet");
            return;
        }
        shotInFlight = true;
        logPageState("at screenshot (" + why + ")");
        final Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(window, bitmap, result -> {
                if (result == PixelCopy.SUCCESS) {
                    int dark = darkPercent(bitmap);
                    add("app", "screenshot (" + why + "): the window is " + dark + "% dark pixels"
                            + (dark >= 97 ? " -- IT LOOKS BLACK; a second picture drawn by the views themselves follows" : ""));
                    send(bitmap, why, "window");
                    // When the screen is black, a software drawing of the views tells a page that isn't there
                    // from one the GPU doesn't show.
                    if (dark >= 97) main.postDelayed(() -> {
                        Bitmap drawn = Bitmap.createBitmap(bitmap.getWidth(), bitmap.getHeight(), Bitmap.Config.ARGB_8888);
                        shotInFlight = true;
                        drawInstead(decor, drawn, why + ", drawn by the views");
                    }, 1500);
                } else {
                    add("app", "screenshot: PixelCopy failed (" + result + "), drawing the views instead");
                    drawInstead(decor, bitmap, why);
                }
            }, main);
        } catch (Exception e) {
            add("app", "screenshot: PixelCopy unavailable (" + e + "), drawing the views instead");
            drawInstead(decor, bitmap, why);
        }
    }

    /** How much of the picture is near black, in percent (a sample of pixels). */
    static int darkPercent(Bitmap b) {
        int dark = 0, total = 0;
        for (int y = 0; y < b.getHeight(); y += 16) {
            for (int x = 0; x < b.getWidth(); x += 16) {
                int c = b.getPixel(x, y);
                if (Color.red(c) + Color.green(c) + Color.blue(c) < 40) dark++;
                total++;
            }
        }
        return total == 0 ? 0 : dark * 100 / total;
    }

    void drawInstead(View decor, Bitmap bitmap, String why) {
        try {
            bitmap.eraseColor(Color.MAGENTA); // anything magenta in the picture wasn't drawn by the app
            decor.draw(new Canvas(bitmap));
            send(bitmap, why, "views");
        } catch (Exception e) {
            shotInFlight = false;
            add("app", "screenshot failed: " + e);
        }
    }

    void send(final Bitmap full, final String why, final String kind) {
        net.post(() -> {
            try {
                Bitmap shot = full;
                int side = Math.max(full.getWidth(), full.getHeight());
                if (side > SHOT_MAX_SIDE) {
                    float k = SHOT_MAX_SIDE / (float) side;
                    shot = Bitmap.createScaledBitmap(full, Math.round(full.getWidth() * k), Math.round(full.getHeight() * k), true);
                }
                ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                shot.compress(Bitmap.CompressFormat.JPEG, 75, jpeg);
                String url = host.server() + "/holomegoapk/diag/screenshot?id=" + id + "&kind=" + kind
                        + "&why=" + java.net.URLEncoder.encode(why, "UTF-8");
                HttpURLConnection c = open(url, "image/jpeg");
                try (OutputStream out = c.getOutputStream()) { out.write(jpeg.toByteArray()); }
                int status = c.getResponseCode();
                String reply = read(status < 400 ? c.getInputStream() : c.getErrorStream());
                c.disconnect();
                add("app", "screenshot (" + why + ", " + kind + ", " + shot.getWidth() + "x" + shot.getHeight() + ", "
                        + jpeg.size() / 1024 + " KB): " + (status == 200 ? "sent" : "server said " + status + " " + reply));
            } catch (Exception e) {
                add("app", "screenshot couldn't be sent: " + e);
            } finally {
                shotInFlight = false;
            }
        });
    }
}
