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
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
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

    Updater updater;
    Updater.Ready updateReady;
    long askAgainAt;           // SystemClock.elapsedRealtime(); 0 = ask as soon as idle
    int installSession = -1;   // -1 none, 0 starting, >0 Android's session id
    AlertDialog updateQuestion;
    boolean installWhenReady;  // staff asked for it (the page's staff screen): no waiting for a quiet spell

    final Runnable openMenuFromCorner = this::showMenu;
    final Runnable retryLoad = () -> { if (web != null) web.loadUrl(url()); };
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("holomego", MODE_PRIVATE);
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
        if (!hasMic()) requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, REQ_MIC);
        web.loadUrl(url());
        startUpdater();
        handleInstallStatus(getIntent());
    }

    void createWebView() {
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        web.addJavascriptInterface(new StaffBridge(), "HoloMeGOApp");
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
                return !("http".equals(scheme) || "https".equals(scheme)); // stay in the kiosk
            }

            @Override
            public void onPageStarted(WebView view, String u, Bitmap favicon) {
                main.removeCallbacks(retryLoad);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    main.removeCallbacks(retryLoad);
                    main.postDelayed(retryLoad, RETRY_MS);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                root.removeView(web);
                web.destroy();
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
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingRequest == request) pendingRequest = null;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
    }

    // The page asks for the microphone; only the microphone is granted, and only from our own server.
    void handlePagePermission(PermissionRequest request) {
        boolean ours = request.getOrigin() != null && url().startsWith(request.getOrigin().toString().replaceAll("/+$", ""));
        boolean wantsMic = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) wantsMic = true;
        }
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
        if (requestCode != REQ_MIC || pendingRequest == null) return;
        if (hasMic()) pendingRequest.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
        else pendingRequest.deny();
        pendingRequest = null;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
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
        if (web != null) web.onResume();
        if (updateReady != null) askWhenIdle();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (web != null) web.onPause();
        super.onPause();
    }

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

        TextView info = new TextView(this);
        info.setText("HoloMe GO " + versionName() + "\nShowing " + url() + "\nMicrophone: " + (hasMic() ? "allowed" : "not allowed")
                + "\nReopens by itself after an update: " + (canReopenItself() ? "yes" : "no, allow it below"));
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

        // Android's own switch for "Display over other apps"; once it's on, updates reopen the app.
        Button reopenButton = null;
        if (!canReopenItself()) {
            reopenButton = new Button(this);
            reopenButton.setText("Allow reopening after updates");
            box.addView(reopenButton);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        int current = 0;
        for (int i = 0; i < DEMOS.length; i++) if (DEMOS[i].equals(demo())) current = i;
        final int[] chosen = { current };

        final AlertDialog menu = new AlertDialog.Builder(this)
                .setTitle("HoloMe GO")
                .setSingleChoiceItems(DEMO_NAMES, current, (d, which) -> chosen[0] = which)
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

        @JavascriptInterface
        public void checkAndInstall() {
            main.post(() -> {
                if (!fromOurServer()) {
                    Log.w(TAG, "update: ignored a request from a page that isn't ours");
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
                Log.i(TAG, line);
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
            Log.i(TAG, "update: nobody answered, asking again later");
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
                    Log.i(TAG, "update: Later; the corner menu can still install it");
                    askWhenIdle();
                })
                .show();
        main.postDelayed(unanswered, UPDATE_UNANSWERED_MS);
    }

    void startInstall(final Updater.Ready ready) {
        if (installSession != -1) return;
        installSession = 0; // starting
        Log.i(TAG, "update: installing " + ready.versionName + " (" + ready.versionCode + ")"
                + (getPackageManager().canRequestPackageInstalls() ? "" : "; Android will first ask to allow installs from this app"));
        new Thread(() -> {
            try {
                updater.install(ready, id -> installSession = id);
            } catch (Exception e) {
                main.post(() -> {
                    installSession = -1;
                    tellPage("failed", "Couldn't start the update: " + e.getMessage());
                    Log.w(TAG, "update: couldn't start the install", e);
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
                Log.w(TAG, "update: ignored an install prompt that wasn't ours");
                return;
            }
            confirm.setFlags(confirm.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            Log.i(TAG, "update: Android is asking to confirm");
            try {
                startActivity(confirm);
            } catch (Exception e) {
                installSession = -1;
                Log.w(TAG, "update: couldn't show Android's update prompt", e);
            }
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            Log.i(TAG, "update: installed");
        } else {
            if (status == PackageInstaller.STATUS_FAILURE_ABORTED) askAgainAt = SystemClock.elapsedRealtime() + UPDATE_LATER_MS;
            Log.w(TAG, "update: not installed (status " + status + (message == null ? "" : ": " + message) + ")");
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
