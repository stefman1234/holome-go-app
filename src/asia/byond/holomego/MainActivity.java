package asia.byond.holomego;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import org.json.JSONObject;

/**
 * HoloMe GO as a standard Android app: the /holomego/&lt;demo&gt; kiosk page full screen, with the
 * microphone allowed and the guide's voice playing without a first tap.
 *
 * Hold the top-left corner for three seconds for the menu: which demo, the server address, reload,
 * check for updates and exit. A page that fails to load is retried every ten seconds, and a crashed
 * web engine is restarted, so the tablet recovers by itself at a stand.
 *
 * Updates (Updater.java): a newer release is downloaded and checked in the background; once nobody
 * is using the kiosk the app asks "Install now / Later".
 */
public class MainActivity extends Activity {
    static final String TAG = "HoloMeGO";
    static final String DEFAULT_SERVER = "https://omar.byond.asia";
    // "" is the menu of every experience (/holomego), where the app starts (user, 4 Dec 2026).
    static final String[] DEMOS = { "", "hotel", "events", "mall", "dining", "museum", "park", "transport", "byond" };
    static final String[] DEMO_NAMES = {
        "Choose an experience (menu)", "Hotel · Amy", "Events · Aina", "Retail & Mall · Helen", "Restaurant · Rashid",
        "Museum · Mariam", "Theme Park · Mia", "Transport · Alya", "BYOND · Fred",
    };
    static final int REQ_MIC = 1;
    static final long CORNER_HOLD_MS = 3000;
    static final long RETRY_MS = 10_000;
    // Self-update (Updater.java).
    static final long UPDATE_FIRST_CHECK_MS = 60_000;
    static final long UPDATE_EVERY_MS = 10 * 60_000;
    static final long UPDATE_IDLE_POLL_MS = 30_000;
    static final long QUIET_ON_START_MS = 60_000;      // on the start screen or the menu, no touch this long is idle
    static final long QUIET_ANYWHERE_MS = 5 * 60_000;  // anywhere else (not the staff screen)
    static final long UPDATE_LATER_MS = 2 * 3600_000;  // after Later, ask again this much later
    static final long UPDATE_UNANSWERED_MS = 2 * 60_000;    // an unanswered question closes itself
    static final long UPDATE_UNANSWERED_AGAIN_MS = 30 * 60_000;

    final Handler main = new Handler(Looper.getMainLooper());
    SharedPreferences prefs;
    FrameLayout root;
    WebView web;
    PermissionRequest pendingRequest;
    boolean resumed;
    long lastTouchAt = SystemClock.elapsedRealtime();
    Diag diag;
    /** Covers the WebView while the page isn't showing: what is happening, instead of a black screen. */
    TextView status;
    boolean pageShown;
    boolean loadFailed; // this load's page failed; Android's own error page mustn't hide the status
    boolean clockProblem;
    int lastProgress = -1;
    int pageLoads;

    /** Collects what the page is doing, for the diagnostics log (Diag.java). */
    static final String PAGE_STATE_JS = "(function(){try{var d=document,s=d.getElementById('go-stage'),b=d.body;"
            + "function box(e){var r=e.getBoundingClientRect();return [r.x|0,r.y|0,r.width|0,r.height|0]}"
            + "function st(e){var c=getComputedStyle(e);return c.display+'/'+c.visibility+'/'+c.opacity}"
            + "var vids=[].slice.call(d.querySelectorAll('video')).map(function(v){return {id:v.id,cls:String(v.className).slice(0,60),ready:v.readyState,net:v.networkState,"
            + "paused:v.paused,size:v.videoWidth+'x'+v.videoHeight,src:(v.currentSrc||'').slice(0,120),stream:!!v.srcObject,err:v.error&&v.error.code,box:box(v),style:st(v)}});"
            + "var broken=[].slice.call(d.images).filter(function(i){return i.complete&&!i.naturalWidth}).map(function(i){return i.src}).slice(0,10);"
            + "return JSON.stringify({href:location.href,ready:d.readyState,title:d.title,window:[innerWidth,innerHeight,devicePixelRatio],"
            + "screen:s&&s.dataset.screen,stageTransform:s&&s.style.transform,stageBox:s&&box(s),stageStyle:s&&st(s),bodyClass:b&&b.className,"
            + "bodyBg:b&&getComputedStyle(b).backgroundColor,elements:d.getElementsByTagName('*').length,"
            + "text:b?b.innerText.replace(/\\s+/g,' ').slice(0,400):'',videos:vids,brokenImages:broken,"
            + "pageErrors:window.__goDiagErrors||[],resources:performance.getEntriesByType('resource').length,"
            + "memory:performance.memory?Math.round(performance.memory.usedJSHeapSize/1048576)+' MB':null,ua:navigator.userAgent});"
            + "}catch(e){return JSON.stringify({stateError:String(e)})}})()";

    /** Puts failed images/scripts/styles and unhandled promise rejections into the console (and so the log). */
    static final String ERROR_CATCHER_JS = "(function(){if(window.__goDiagErrors)return;var list=window.__goDiagErrors=[];"
            + "function note(m){if(list.length<50)list.push(m);console.warn('[diag] '+m)}"
            + "window.addEventListener('error',function(e){var t=e.target;if(t&&t!==window&&(t.src||t.href))note('resource failed: <'+t.tagName.toLowerCase()+'> '+(t.currentSrc||t.src||t.href))},true);"
            + "window.addEventListener('unhandledrejection',function(e){var r=e.reason;note('unhandled rejection: '+(r&&(r.stack||r.message)||r))});"
            + "document.addEventListener('securitypolicyviolation',function(e){note('CSP blocked '+e.blockedURI+' ('+e.violatedDirective+')')});})()";

    Updater updater;
    Updater.Ready updateReady;
    long askAgainAt;           // SystemClock.elapsedRealtime(); 0 = ask as soon as idle
    int installSession = -1;   // -1 none, 0 starting, >0 Android's session id
    AlertDialog updateQuestion;
    boolean installWhenReady;  // staff asked for it (the page's staff screen): no waiting for a quiet spell

    final Runnable openMenuFromCorner = this::showMenu;
    final Runnable retryLoad = () -> { if (web != null) web.loadUrl(url()); };
    final Runnable slowLoad = () -> { if (!pageShown) showStatus("Loading " + url() + " …"); };
    final Runnable verySlowLoad = () -> {
        if (!pageShown) showStatus("Still waiting for " + Uri.parse(url()).getHost() + " (" + url() + ").\n\nCheck the Wi-Fi."
                + "\nDevice clock: " + new java.util.Date());
    };
    final Runnable askWhenIdle = this::askWhenIdle;
    final Runnable checkForUpdate = new Runnable() {
        @Override
        public void run() {
            updater.check(false);
            main.postDelayed(this, UPDATE_EVERY_MS);
        }
    };

    String server() { return prefs.getString("server", DEFAULT_SERVER); }
    String demo() { return prefs.getString("demo", ""); }
    String url() {
        String base = server().replaceAll("/+$", "") + "/holomego";
        return demo().isEmpty() ? base : base + "/" + demo();
    }

    boolean hasMic() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
    /** After an update Android stops the app; from Android 10 it may only reopen itself with "Display over other apps". */
    boolean canReopenItself() { return Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(this); }

    // ---------- the robot maker's speech service (RobotMic.java, SavedAudioTap.java) ----------

    AlertDialog filesAccessQuestion;
    long filesAccessAskedAt;   // SystemClock.elapsedRealtime() of the last question; 0 = not asked yet
    Boolean filesAccessWas;

    /** On the robot: the maker's speech service is installed. */
    boolean hasMakerSpeech() {
        RobotMic m = RobotMic.instance;
        return m != null && m.makerPackage() != null;
    }

    /** On the robot, "All files access" is off, so the app can't read the maker's saved microphone audio. */
    boolean needsFilesAccess() {
        RobotMic m = RobotMic.instance;
        return Build.VERSION.SDK_INT >= 30 && m != null && m.saved != null && !SavedAudioTap.allowed();
    }

    /**
     * Asks staff to switch on "All files access" (user, 9 Dec 2026: "can we add a prompt that opens the android
     * menu to allow the all file access"): a few seconds after each start until it's on, and when someone taps
     * the microphone without it (at most every 10 minutes).
     */
    void askForFilesAccess(String why) {
        if (!needsFilesAccess() || isFinishing()) return;
        if (filesAccessQuestion != null && filesAccessQuestion.isShowing()) return;
        long now = SystemClock.elapsedRealtime();
        if (filesAccessAskedAt != 0 && now - filesAccessAskedAt < 10 * 60_000) return;
        filesAccessAskedAt = now;
        Diag.log("files access: asking staff to switch it on (" + why + ")");
        filesAccessQuestion = new AlertDialog.Builder(this)
                .setTitle("Let HoloMe GO hear the robot's microphone")
                .setMessage("For tap-to-talk, HoloMe GO reads the robot's microphone through the robot's own speech service. "
                        + "Android needs to allow this once:\n\n1. Tap Open settings.\n2. Switch on HoloMe GO (\"Allow access to manage all files\").\n3. Go back to HoloMe GO.")
                .setPositiveButton("Open settings", (d, w) -> openFilesAccessSettings())
                .setNegativeButton("Not now", (d, w) -> Diag.log("files access: staff said not now"))
                .show();
    }

    void openFilesAccessSettings() {
        Diag.log("files access: opening Android's setting");
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
            Toast.makeText(this, "Switch on HoloMe GO, then go back.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                Toast.makeText(this, "Find HoloMe GO, switch it on, then go back.", Toast.LENGTH_LONG).show();
            } catch (Exception e2) {
                Toast.makeText(this, "Open Settings > Apps > Special app access > All files access > HoloMe GO.", Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * Opens Android's App info for the maker's speech service, where staff tap Force stop (user, 9 Dec 2026). While
     * it runs it holds the robot's microphone; once it's stopped the app records the mic array itself. A restart of
     * the robot starts it again.
     */
    void openMakerSpeechSettings(String from) {
        RobotMic m = RobotMic.instance;
        String pkg = m == null ? null : m.makerPackage();
        if (pkg == null) {
            Toast.makeText(this, "The robot's speech service isn't on this device.", Toast.LENGTH_LONG).show();
            return;
        }
        Diag.log("maker's speech service: staff opened its App info to force-stop it (" + from + ", " + pkg + ")");
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg)));
            Toast.makeText(this, "Tap Force stop, then OK, then go back to HoloMe GO.", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "Open Settings > Apps, find " + pkg + " and tap Force stop.", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("holomego", MODE_PRIVATE);
        startDiag();
        Diag.log("onCreate" + (savedInstanceState != null ? " (restored)" : "") + ", intent " + getIntent());
        // Once: the hotel was the default before the menu was, and "Save and reload" stored it even
        // when only the server changed, so a saved hotel starts on the menu from now on.
        if (!prefs.getBoolean("startsOnMenu", false)) {
            SharedPreferences.Editor once = prefs.edit().putBoolean("startsOnMenu", true);
            if ("hotel".equals(prefs.getString("demo", ""))) once.remove("demo");
            once.apply();
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        createWebView();
        createStatus();
        Diag.log("loading " + url() + "; microphone " + (hasMic() ? "allowed" : "not allowed yet"));
        root.post(() -> Diag.log("hardware accelerated: window " + root.isHardwareAccelerated() + ", WebView " + web.isHardwareAccelerated()
                + "; layer type " + web.getLayerType()));
        if (!hasMic()) requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_MIC);
        web.loadUrl(url());
        startUpdater();
        handleInstallStatus(getIntent());
    }

    void createWebView() {
        // Lets a computer on USB/adb inspect the page (chrome://inspect) when something goes wrong on site.
        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        web.addJavascriptInterface(new StaffBridge(), "HoloMeGOApp");
        web.addJavascriptInterface(new RobotMicBridge(), "HoloMeGORobotMic");
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        CookieManager.getInstance().setAcceptCookie(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                boolean leave = !("http".equals(scheme) || "https".equals(scheme)); // stay in the kiosk
                Diag.log((leave ? "blocked a link to " : "navigating to ") + request.getUrl() + (request.isForMainFrame() ? "" : " (subframe)"));
                return leave;
            }

            @Override
            public void onPageStarted(WebView view, String u, Bitmap favicon) {
                main.removeCallbacks(retryLoad);
                pageShown = false;
                loadFailed = false;
                main.removeCallbacks(slowLoad);
                main.removeCallbacks(verySlowLoad);
                main.postDelayed(slowLoad, 5000);
                main.postDelayed(verySlowLoad, 25000);
                pageLoads++;
                Diag.log("page started (" + pageLoads + "): " + u);
                if (RobotMic.instance != null) RobotMic.instance.stopListening("the page changed");
                view.evaluateJavascript(ERROR_CATCHER_JS, null);
            }

            @Override
            public void onPageCommitVisible(WebView view, String u) {
                Diag.log("page visible: " + u + (loadFailed ? " (an error page; the status stays)" : ""));
                if (loadFailed) return;
                pageShown = true;
                hideStatus();
                view.evaluateJavascript(ERROR_CATCHER_JS, null);
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                Diag.log("page finished: " + u + " (title \"" + view.getTitle() + "\")");
                main.postDelayed(() -> { if (diag != null) diag.logPageState("3 s after the page finished"); }, 3000);
                main.postDelayed(() -> { if (diag != null) diag.logPageState("15 s after the page finished"); }, 15000);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                Diag.log("load error " + error.getErrorCode() + " \"" + error.getDescription() + "\" for "
                        + (request.isForMainFrame() ? "THE PAGE " : "") + request.getUrl());
                if (request.isForMainFrame()) {
                    pageShown = false;
                    loadFailed = true;
                    showStatus("Couldn't open " + request.getUrl() + "\n\n" + error.getDescription() + " (" + error.getErrorCode() + ")"
                            + "\n\nTrying again in " + RETRY_MS / 1000 + " seconds.");
                    main.removeCallbacks(retryLoad);
                    main.postDelayed(retryLoad, RETRY_MS);
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
                Diag.log("HTTP " + response.getStatusCode() + " " + response.getReasonPhrase() + " for "
                        + (request.isForMainFrame() ? "THE PAGE " : "") + request.getUrl());
                if (request.isForMainFrame() && response.getStatusCode() >= 500) {
                    main.removeCallbacks(retryLoad);
                    main.postDelayed(retryLoad, RETRY_MS);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // Refused, as before, but said on screen and in the log (a wrong clock on the device is the usual cause).
                int why = error.getPrimaryError();
                boolean dates = why == SslError.SSL_EXPIRED || why == SslError.SSL_NOTYETVALID || why == SslError.SSL_DATE_INVALID;
                Diag.log("TLS error " + why + (dates ? " (certificate dates: THE DEVICE CLOCK IS PROBABLY WRONG)" : "") + " for "
                        + error.getUrl() + ": certificate " + error.getCertificate() + "; device clock " + new java.util.Date());
                handler.cancel();
                if (!pageShown) {
                    loadFailed = true;
                    clockProblem = dates;
                    showStatus((dates
                            ? "The date and time on this device are wrong, so secure websites refuse to open.\n\nDevice clock: " + new java.util.Date()
                                + "\n\nTap here to set the date and time (or switch on automatic date and time), then the page opens by itself."
                            : "Couldn't open a secure connection to " + Uri.parse(error.getUrl()).getHost() + " (certificate problem " + why + ").")
                            + "\n\nTrying again in " + RETRY_MS / 1000 + " seconds.");
                    main.removeCallbacks(retryLoad);
                    main.postDelayed(retryLoad, RETRY_MS);
                }
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Diag.log("the web engine's renderer " + (detail.didCrash() ? "crashed" : "was killed (low memory?)")
                        + ", priority " + detail.rendererPriorityAtExit() + "; starting a new WebView");
                root.removeView(web);
                web.destroy();
                pageShown = false;
                showStatus("The web engine stopped; starting it again…");
                createWebView();
                web.loadUrl(url());
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                main.post(() -> handlePagePermission(request));
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                if (diag != null) diag.add("console", m.messageLevel() + " " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int progress) {
                if (progress == lastProgress) return;
                if (progress == 100 || progress / 25 != lastProgress / 25) Diag.log("page progress " + progress + "%");
                lastProgress = progress;
            }

            /** A video with no picture yet showed Android's grey "play" placeholder; nothing at all is shown now. */
            @Override
            public Bitmap getDefaultVideoPoster() {
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingRequest == request) pendingRequest = null;
            }
        });
        // Underneath the status text.
        root.addView(web, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    // ---------- status text over the page while it isn't showing ----------

    void createStatus() {
        int pad = (int) (32 * getResources().getDisplayMetrics().density);
        status = new TextView(this);
        status.setBackgroundColor(Color.BLACK);
        status.setTextColor(Color.rgb(230, 225, 215));
        status.setTextSize(18);
        status.setLineSpacing(0, 1.2f);
        status.setGravity(Gravity.CENTER);
        status.setPadding(pad, pad, pad, pad);
        status.setVisibility(View.GONE);
        status.setOnClickListener(v -> {
            if (!clockProblem) return;
            try {
                startActivity(new Intent(Settings.ACTION_DATE_SETTINGS));
            } catch (Exception e) {
                Toast.makeText(this, "Open Settings > System > Date & time.", Toast.LENGTH_LONG).show();
            }
        });
        root.addView(status, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    void showStatus(String text) {
        if (status == null) return;
        String footer = "\n\n\nHoloMe GO " + versionName() + " · diagnostics ID " + (diag == null ? "?" : diag.deviceId());
        status.setText(text + footer);
        status.setVisibility(View.VISIBLE);
        Diag.log("status shown: " + text.replace('\n', ' '));
    }

    void hideStatus() {
        main.removeCallbacks(slowLoad);
        main.removeCallbacks(verySlowLoad);
        clockProblem = false;
        if (status != null && status.getVisibility() == View.VISIBLE) {
            status.setVisibility(View.GONE);
            Diag.log("status hidden: the page is showing");
        }
    }

    // The page asks for the microphone; only the microphone is granted, and only from our own server.
    void handlePagePermission(PermissionRequest request) {
        boolean ours = request.getOrigin() != null && url().startsWith(request.getOrigin().toString().replaceAll("/+$", ""));
        boolean wantsMic = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) wantsMic = true;
        }
        Diag.log("page asks for " + java.util.Arrays.toString(request.getResources()) + " from " + request.getOrigin()
                + (ours ? "" : " (not our server)") + "; microphone permission " + (hasMic() ? "granted" : "not granted"));
        if (!ours || !wantsMic) {
            request.deny();
            return;
        }
        if (hasMic()) {
            request.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
        } else {
            pendingRequest = request;
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_MIC);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        Diag.log("microphone permission: " + (hasMic() ? "allowed" : "refused"));
        if (hasMic()) MicProbe.permissionGranted(this);
        if (requestCode != REQ_MIC || pendingRequest == null) return;
        if (hasMic()) pendingRequest.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
        else pendingRequest.deny();
        pendingRequest = null;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        Diag.log("window focus " + hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @SuppressWarnings("deprecation")
    void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        Diag.log("onResume");
        if (web != null) web.onResume();
        if (updateReady != null) askWhenIdle();
        if (RobotMic.instance != null && RobotMic.instance.saved != null) {
            boolean on = SavedAudioTap.allowed();
            if (filesAccessWas == null || filesAccessWas != on) Diag.log("files access (for the robot's microphone): " + (on ? "on" : "off"));
            filesAccessWas = on;
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        Diag.log("onPause");
        if (web != null) web.onPause();
        super.onPause();
    }

    @Override
    protected void onStop() {
        Diag.log("onStop");
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        Diag.log("onDestroy (finishing " + isFinishing() + ")");
        super.onDestroy();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        Diag.log("onTrimMemory " + level);
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        Diag.log("onLowMemory");
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        Diag.log("configuration changed: " + config);
    }

    // ---------- diagnostics (Diag.java) ----------

    void startDiag() {
        diag = Diag.start(this, new Diag.Host() {
            @Override
            public String server() { return MainActivity.this.server().replaceAll("/+$", ""); }

            @Override
            public Activity activity() { return isFinishing() || isDestroyed() ? null : MainActivity.this; }

            @Override
            public void pageState(Diag.ValueCallback cb) {
                main.post(() -> {
                    if (web == null) { cb.onValue(null); return; }
                    web.evaluateJavascript(PAGE_STATE_JS, value -> cb.onValue(value + " | view " + web.getWidth() + "x" + web.getHeight()
                            + " shown " + web.isShown() + " progress " + web.getProgress() + " url " + web.getUrl()));
                });
            }
        });
        main.postDelayed(pageStateEveryMinute, 60_000);
        MicProbe.start(this, 8_000);
        RobotMic.needsFilesAccess = () -> main.post(() -> askForFilesAccess("tap to talk"));
        main.postDelayed(() -> askForFilesAccess("start"), 20_000);
    }

    final Runnable pageStateEveryMinute = new Runnable() {
        @Override
        public void run() {
            if (diag != null && resumed) diag.logPageState("every minute");
            main.postDelayed(this, 60_000);
        }
    };

    @Override
    public void onBackPressed() {
        // A kiosk: Back does nothing. The corner menu has Exit.
    }

    // ---------- hidden menu: hold the top-left corner ----------

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        lastTouchAt = SystemClock.elapsedRealtime();
        float corner = 90 * getResources().getDisplayMetrics().density;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                main.removeCallbacks(openMenuFromCorner);
                if (ev.getX() < corner && ev.getY() < corner) main.postDelayed(openMenuFromCorner, CORNER_HOLD_MS);
                break;
            case MotionEvent.ACTION_MOVE:
                if (ev.getX() > corner * 1.5f || ev.getY() > corner * 1.5f) main.removeCallbacks(openMenuFromCorner);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                main.removeCallbacks(openMenuFromCorner);
                break;
            default:
                break;
        }
        return super.dispatchTouchEvent(ev); // the page still gets every touch
    }

    void showMenu() {
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        // The experiences are in the scrolling part too: as the dialog's own list they pushed its buttons
        // (Save and reload, Exit, Cancel) off a 1080 x 1920 screen.
        int current = 0;
        for (int i = 0; i < DEMOS.length; i++) if (DEMOS[i].equals(demo())) current = i;
        final int[] chosen = { current };
        RadioGroup demos = new RadioGroup(this);
        for (int i = 0; i < DEMOS.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(View.generateViewId());
            r.setText(DEMO_NAMES[i]);
            final int which = i;
            r.setOnCheckedChangeListener((b, on) -> { if (on) chosen[0] = which; });
            demos.addView(r);
            if (i == current) r.setChecked(true);
        }
        box.addView(demos);

        TextView info = new TextView(this);
        info.setPadding(0, pad, 0, 0);
        info.setText("HoloMe GO " + versionName() + "\nShowing " + url() + "\nMicrophone: " + (hasMic() ? "allowed" : "not allowed")
                + "\nReopens by itself after an update: " + (canReopenItself() ? "yes" : "no, allow it below")
                + (RobotMic.instance != null && RobotMic.instance.saved != null
                        ? "\nRobot microphone, All files access: " + (SavedAudioTap.allowed() ? "on" : "off, allow it below") : "")
                + "\nDiagnostics ID: " + (diag == null ? "?" : diag.deviceId()) + " (omar.byond.asia/holomegoapk/diag)");
        box.addView(info);

        TextView serverLabel = new TextView(this);
        serverLabel.setText("Server address");
        serverLabel.setPadding(0, pad, 0, 0);
        box.addView(serverLabel);
        final EditText serverField = new EditText(this);
        serverField.setSingleLine(true);
        serverField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverField.setText(server());
        box.addView(serverField);

        final Button updateButton = new Button(this);
        updateButton.setText(updateReady != null ? "Install update " + updateReady.versionName : "Check for updates");
        box.addView(updateButton);

        final Button shotButton = new Button(this);
        shotButton.setText("Send a screenshot and the log now");
        box.addView(shotButton);

        // Android's own switch for "Display over other apps"; once it's on, updates reopen the app.
        Button reopenButton = null;
        if (!canReopenItself()) {
            reopenButton = new Button(this);
            reopenButton.setText("Allow reopening after updates");
            box.addView(reopenButton);
        }

        Button filesButton = null;
        if (needsFilesAccess()) {
            filesButton = new Button(this);
            filesButton.setText("Let HoloMe GO hear the robot's microphone");
            box.addView(filesButton);
        }
        Button makerButton = null;
        if (hasMakerSpeech()) {
            makerButton = new Button(this);
            makerButton.setText("Force-stop the robot's speech service");
            box.addView(makerButton);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        final AlertDialog menu = new AlertDialog.Builder(this)
                .setTitle("HoloMe GO")
                .setView(scroll)
                .setPositiveButton("Save and reload", (d, w) -> {
                    String server = serverField.getText().toString().trim();
                    if (!server.isEmpty() && !server.contains("://")) server = "https://" + server;
                    prefs.edit()
                            .putString("server", server.isEmpty() ? DEFAULT_SERVER : server)
                            .putString("demo", DEMOS[chosen[0]])
                            .apply();
                    web.loadUrl(url());
                })
                .setNeutralButton("Exit", (d, w) -> finishAndRemoveTask())
                .setNegativeButton("Cancel", null)
                .show();
        if (reopenButton != null) reopenButton.setOnClickListener(v -> {
            menu.dismiss();
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                Toast.makeText(this, "Switch on HoloMe GO, then go back.", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "Open Settings > Apps > HoloMe GO > Display over other apps.", Toast.LENGTH_LONG).show();
            }
        });
        if (filesButton != null) filesButton.setOnClickListener(v -> { menu.dismiss(); openFilesAccessSettings(); });
        if (makerButton != null) makerButton.setOnClickListener(v -> { menu.dismiss(); openMakerSpeechSettings("corner menu"); });
        shotButton.setOnClickListener(v -> {
            menu.dismiss();
            // After the menu has gone, so the picture shows the page.
            main.postDelayed(() -> { if (diag != null) { diag.screenshot("staff, corner menu"); diag.net.post(diag.uploadTask); } }, 800);
            Toast.makeText(this, "Sending… (ID " + (diag == null ? "?" : diag.deviceId()) + ")", Toast.LENGTH_LONG).show();
        });
        updateButton.setOnClickListener(v -> {
            menu.dismiss();
            if (updateReady != null) startInstall(updateReady);
            else {
                Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show();
                updater.check(true);
            }
        });
    }

    // ---------- self-update (see Updater.java) ----------

    /**
     * The kiosk page's staff screen (behind its PIN) checks for an update and installs it at once
     * (user, 4 Dec 2026). Only the page from this app's own server may call it.
     */
    final class StaffBridge {
        @JavascriptInterface
        public String version() { return versionName(); }

        /**
         * Robot settings on the kiosk page (behind the staff PIN) have "Exit HoloMe GO" (user, 9 Dec 2026:
         * staff were struggling to leave the app, e.g. to reach Android's Wi-Fi settings). Same as the
         * corner menu's Exit. Only the page from this app's own server may call it.
         */
        @JavascriptInterface
        public void exitApp() {
            main.post(() -> {
                if (!fromOurServer()) {
                    Diag.log("exit: ignored a request from a page that isn't ours");
                    return;
                }
                Diag.log("exit: staff closed the app from Robot settings");
                finishAndRemoveTask();
            });
        }

        /** Robot settings (1.10): the robot maker's speech service is on this device. */
        @JavascriptInterface
        public boolean hasMakerSpeech() { return MainActivity.this.hasMakerSpeech(); }

        /** Robot settings (1.10): opens Android's App info for it, where staff tap Force stop. */
        @JavascriptInterface
        public void openMakerSpeech() {
            main.post(() -> {
                if (!fromOurServer()) { Diag.log("maker's speech service: ignored a page that isn't ours"); return; }
                openMakerSpeechSettings("Robot settings");
            });
        }

        /** Robot settings (1.10): false while "All files access" (for the robot's microphone) is still off. */
        @JavascriptInterface
        public boolean filesAccess() { return !needsFilesAccess(); }

        /** Robot settings (1.10): opens Android's "All files access" switch for HoloMe GO. */
        @JavascriptInterface
        public void openFilesAccess() {
            main.post(() -> {
                if (!fromOurServer()) { Diag.log("files access: ignored a page that isn't ours"); return; }
                openFilesAccessSettings();
            });
        }

        @JavascriptInterface
        public void checkAndInstall() {
            main.post(() -> {
                if (!fromOurServer()) {
                    Diag.log("update: ignored a request from a page that isn't ours");
                    return;
                }
                if (installSession != -1) { tellPage("installing", "The update is already installing…"); return; }
                if (updateQuestion != null) { updateQuestion.dismiss(); updateQuestion = null; }
                if (updateReady != null) {
                    tellPage("installing", "Installing HoloMe GO " + updateReady.versionName + "…");
                    startInstall(updateReady);
                    return;
                }
                installWhenReady = true;
                tellPage("checking", "Checking for updates…");
                updater.check(true);
            });
        }
    }

    // ---------- the robot's microphone for the page's tap-to-talk (RobotMic.java) ----------

    final ByteArrayOutputStream robotMicBuffer = new ByteArrayOutputStream();
    boolean robotMicFlushing;

    /** While the page listens, its audio goes to it ten times a second (base64 16-bit 16 kHz mono). */
    final Runnable robotMicFlush = new Runnable() {
        @Override
        public void run() {
            byte[] pcm;
            synchronized (robotMicBuffer) {
                pcm = robotMicBuffer.toByteArray();
                robotMicBuffer.reset();
            }
            RobotMic mic = RobotMic.instance;
            if (mic == null || mic.sink == null || web == null) {
                robotMicFlushing = false;
                return;
            }
            if (pcm.length > 0) {
                web.evaluateJavascript("window.__holomegoRobotMic&&window.__holomegoRobotMic('"
                        + Base64.encodeToString(pcm, Base64.NO_WRAP) + "')", null);
            }
            main.postDelayed(this, 100);
        }
    };

    /**
     * robot-mic.js on the page (omar) uses this when the WebView can't open a microphone, as on the robot:
     * start() while the guest's turn is being recorded, stop() after. Only our server's page may start it.
     */
    final class RobotMicBridge {
        @JavascriptInterface
        public boolean available() {
            RobotMic m = RobotMic.instance;
            return m != null && m.available;
        }

        /** On the robot (app 1.8): use start() rather than the WebView's microphone, whose recording there is silent. */
        @JavascriptInterface
        public boolean preferred() {
            RobotMic m = RobotMic.instance;
            return m != null && m.preferred();
        }

        @JavascriptInterface
        public String status() {
            RobotMic m = RobotMic.instance;
            return m == null ? "{\"available\":false}" : m.status();
        }

        @JavascriptInterface
        public void start() {
            main.post(() -> {
                RobotMic m = RobotMic.instance;
                if (m == null) return;
                if (!fromOurServer()) {
                    Diag.log("robot microphone: ignored a page that isn't ours");
                    return;
                }
                synchronized (robotMicBuffer) { robotMicBuffer.reset(); }
                m.listen(pcm -> {
                    synchronized (robotMicBuffer) {
                        // At most two seconds waiting; the page takes it every 100 ms.
                        if (robotMicBuffer.size() < 64_000) robotMicBuffer.write(pcm, 0, pcm.length);
                    }
                }, "tap to talk");
                if (!robotMicFlushing) {
                    robotMicFlushing = true;
                    main.postDelayed(robotMicFlush, 100);
                }
            });
        }

        @JavascriptInterface
        public void stop() {
            main.post(() -> {
                RobotMic m = RobotMic.instance;
                if (m != null) m.stopListening("the page");
            });
        }
    }

    boolean fromOurServer() {
        String page = web == null ? null : web.getUrl();
        if (page == null) return false;
        Uri at = Uri.parse(page), ours = Uri.parse(server());
        return at.getScheme() != null && at.getScheme().equals(ours.getScheme())
                && at.getHost() != null && at.getHost().equalsIgnoreCase(ours.getHost()) && at.getPort() == ours.getPort();
    }

    /** The staff screen shows how the update is going: a go:app-update event with { state, text }. */
    void tellPage(String state, String text) {
        if (web == null || !fromOurServer()) return;
        String detail = "{\"state\":" + JSONObject.quote(state) + ",\"text\":" + JSONObject.quote(text) + "}";
        web.evaluateJavascript("window.dispatchEvent(new CustomEvent('go:app-update',{detail:" + detail + "}))", null);
    }

    void startUpdater() {
        updater = new Updater(this, new Updater.Listener() {
            @Override
            public void log(String line) {
                Diag.log(line);
            }

            @Override
            public void onReady(Updater.Ready ready) {
                main.post(() -> {
                    boolean fresh = updateReady == null || updateReady.versionCode != ready.versionCode;
                    updateReady = ready;
                    if (fresh) askAgainAt = 0;
                    if (installWhenReady) {
                        installWhenReady = false;
                        tellPage("installing", "Installing HoloMe GO " + ready.versionName + "…");
                        startInstall(ready);
                        return;
                    }
                    askWhenIdle();
                });
            }

            @Override
            public void onNothingNew(String message) {
                main.post(() -> {
                    installWhenReady = false;
                    tellPage(message.startsWith("Couldn't") ? "failed" : "latest", message);
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }
        });
        main.postDelayed(checkForUpdate, UPDATE_FIRST_CHECK_MS);
    }

    /** Asks only while nobody is using the kiosk: its start screen, or no touch for a long while. */
    void askWhenIdle() {
        main.removeCallbacks(askWhenIdle);
        if (updateReady == null || installSession != -1 || updateQuestion != null) return;
        long now = SystemClock.elapsedRealtime();
        if (!resumed || web == null || now < askAgainAt) {
            main.postDelayed(askWhenIdle, Math.max(UPDATE_IDLE_POLL_MS, askAgainAt - now));
            return;
        }
        web.evaluateJavascript("(function(){var s=document.querySelector('[data-screen]');return s?s.dataset.screen:''})()", value -> {
            String screen = value == null ? "" : value.replace("\"", "");
            long quiet = SystemClock.elapsedRealtime() - lastTouchAt;
            // The menu of every demo (where End and a quiet spell lead) rests like a demo's start screen.
            boolean resting = "start".equals(screen) || "menu".equals(screen);
            boolean idle = (resting && quiet > QUIET_ON_START_MS) || (!"staff".equals(screen) && quiet > QUIET_ANYWHERE_MS);
            if (idle && resumed && updateReady != null && installSession == -1 && updateQuestion == null) askToInstall(updateReady);
            else main.postDelayed(askWhenIdle, UPDATE_IDLE_POLL_MS);
        });
    }

    void askToInstall(final Updater.Ready ready) {
        final Runnable unanswered = () -> {
            if (updateQuestion == null) return;
            updateQuestion.dismiss();
            updateQuestion = null;
            askAgainAt = SystemClock.elapsedRealtime() + UPDATE_UNANSWERED_AGAIN_MS;
            Diag.log("update: nobody answered, asking again later");
            askWhenIdle();
        };
        updateQuestion = new AlertDialog.Builder(this)
                .setTitle("Update available")
                .setMessage("HoloMe GO " + ready.versionName + " is downloaded and checked (you have "
                        + versionName() + ").\n\nInstall it now? " + (canReopenItself()
                        ? "The app closes and reopens in a few seconds."
                        : "The app closes; open HoloMe GO again when it has finished. (Staff can let it reopen by itself: hold the top-left corner, Allow reopening after updates.)"))
                .setCancelable(false)
                .setPositiveButton("Install now", (d, w) -> {
                    main.removeCallbacks(unanswered);
                    updateQuestion = null;
                    startInstall(ready);
                })
                .setNegativeButton("Later", (d, w) -> {
                    main.removeCallbacks(unanswered);
                    updateQuestion = null;
                    askAgainAt = SystemClock.elapsedRealtime() + UPDATE_LATER_MS;
                    Diag.log("update: Later; the corner menu can still install it");
                    askWhenIdle();
                })
                .show();
        main.postDelayed(unanswered, UPDATE_UNANSWERED_MS);
    }

    void startInstall(final Updater.Ready ready) {
        if (installSession != -1) return;
        installSession = 0; // starting
        Diag.log("update: installing " + ready.versionName + " (" + ready.versionCode + ")"
                + (getPackageManager().canRequestPackageInstalls() ? "" : "; Android will first ask to allow installs from this app"));
        new Thread(() -> {
            try {
                updater.install(ready, id -> installSession = id);
            } catch (Exception e) {
                main.post(() -> {
                    installSession = -1;
                    tellPage("failed", "Couldn't start the update: " + e.getMessage());
                    Diag.warn("update: couldn't start the install", e);
                    Toast.makeText(this, "Couldn't start the update: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleInstallStatus(intent);
    }

    /** Android's answers to the install started by startInstall (the PendingIntent in Updater). */
    void handleInstallStatus(Intent intent) {
        if (intent == null || !Updater.ACTION_INSTALL_STATUS.equals(intent.getAction())) return;
        setIntent(new Intent(this, MainActivity.class));
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int session = intent.getIntExtra(Updater.EXTRA_OUR_SESSION, -2);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Only for our own session, and only into the system's installer screen.
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null || installSession <= 0 || session != installSession
                    || !(isSystemActivity(confirm) || "android.content.pm.action.CONFIRM_INSTALL".equals(confirm.getAction()))) {
                Diag.log("update: ignored an install prompt that wasn't ours");
                return;
            }
            confirm.setFlags(confirm.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            Diag.log("update: Android is asking to confirm");
            try {
                startActivity(confirm);
            } catch (Exception e) {
                installSession = -1;
                Diag.warn("update: couldn't show Android's update prompt", e);
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            Diag.log("update: installed");
        } else {
            if (status == PackageInstaller.STATUS_FAILURE_ABORTED) askAgainAt = SystemClock.elapsedRealtime() + UPDATE_LATER_MS;
            Diag.log("update: not installed (status " + status + (message == null ? "" : ": " + message) + ")");
            Toast.makeText(this, "Update not installed" + (message == null ? "" : ": " + message), Toast.LENGTH_LONG).show();
            tellPage("failed", "Update not installed" + (message == null ? "" : ": " + message));
        }
        installSession = -1;
        askWhenIdle();
    }

    boolean isSystemActivity(Intent intent) {
        ResolveInfo info = getPackageManager().resolveActivity(intent, 0);
        ActivityInfo activity = info == null ? null : info.activityInfo;
        return activity != null && (activity.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
    }

    @SuppressWarnings("deprecation")
    int versionCode() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) info.getLongVersionCode() : info.versionCode; // the app runs on Android 8 (26)
        } catch (PackageManager.NameNotFoundException e) {
            return -1;
        }
    }

    String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }
}
