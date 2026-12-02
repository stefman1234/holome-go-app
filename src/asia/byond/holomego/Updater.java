package asia.byond.holomego;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.function.IntConsumer;

/**
 * Self-update from the app's GitHub releases. Every push to the repository's main branch builds
 * a signed APK and publishes it with a version.json (versionCode, versionName, apk URL, SHA-256).
 * The app reads it a minute after it starts and then every ten minutes, downloads a newer APK in
 * the background and checks its SHA-256. MainActivity then asks staff "Install now / Later" once
 * nobody is using the kiosk. From Android 12 the install itself needs no further tap; on older
 * Android (or if Android insists) Android shows its own "Update" prompt.
 */
final class Updater {
    static final String REPO = "stefman1234/holome-go-app";
    static final String MANIFEST_URL = "https://github.com/" + REPO + "/releases/latest/download/version.json";
    static final String ACTION_INSTALL_STATUS = "asia.byond.holomego.INSTALL_STATUS";
    static final String EXTRA_OUR_SESSION = "asia.byond.holomego.SESSION";

    /** A downloaded, checked update waiting to be installed. */
    static final class Ready {
        final File apk;
        final int versionCode;
        final String versionName;

        Ready(File apk, int versionCode, String versionName) {
            this.apk = apk;
            this.versionCode = versionCode;
            this.versionName = versionName;
        }
    }

    interface Listener {
        void log(String line);

        /** Called on a background thread; post to the main thread. */
        void onReady(Ready ready);

        /** Called on a background thread after a check started by hand finds nothing new. */
        void onNothingNew(String message);
    }

    final MainActivity app;
    final Listener listener;
    volatile boolean checking;
    String lastLine;   // checks run every minute: a line the same as the last one isn't logged again

    Updater(MainActivity app, Listener listener) {
        this.app = app;
        this.listener = listener;
    }

    void check(final boolean byHand) {
        if (checking) return;
        checking = true;
        new Thread(() -> {
            try {
                JSONObject manifest = new JSONObject(new String(fetch(MANIFEST_URL, 64 * 1024), "UTF-8"));
                int code = manifest.getInt("versionCode");
                String name = manifest.getString("versionName");
                int current = app.versionCode();
                if (code <= current) {
                    if (byHand) listener.onNothingNew("HoloMe GO " + app.versionName() + " is the latest version.");
                    else logOnce("update: none (installed " + current + ", latest " + code + ")");
                    return;
                }
                File apk = new File(app.getCacheDir(), "update-" + code + ".apk");
                String want = manifest.getString("sha256").toLowerCase(Locale.US);
                if (!apk.exists() || !want.equals(sha256(apk))) {
                    logOnce("update: downloading " + name + " (" + code + ")");
                    download(manifest.getString("apk"), apk);
                    String got = sha256(apk);
                    if (!want.equals(got)) {
                        apk.delete();
                        logOnce("update: " + name + " failed its checksum, not installing it");
                        return;
                    }
                }
                for (File old : app.getCacheDir().listFiles()) {
                    if (old.getName().startsWith("update-") && !old.equals(apk)) old.delete();
                }
                logOnce("update: " + name + " is downloaded and checked");
                listener.onReady(new Ready(apk, code, name));
            } catch (Exception e) {
                logOnce("update check failed: " + e);
                if (byHand) listener.onNothingNew("Couldn't check for updates: " + e.getMessage());
            } finally {
                checking = false;
            }
        }).start();
    }

    void logOnce(String line) {
        if (line.equals(lastLine)) return;
        lastLine = line;
        listener.log(line);
    }

    /**
     * Hands the APK to Android's installer; MainActivity gets the result as an ACTION_INSTALL_STATUS
     * intent. onSession hears the session id before Android can answer, so the answer can be matched.
     * From Android 12, with UPDATE_PACKAGES_WITHOUT_USER_ACTION, an app updating itself needs no
     * tap; otherwise (or if the tablet's Android says no) Android shows its "Update" prompt.
     */
    int install(Ready ready, IntConsumer onSession) throws Exception {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        onSession.accept(id);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(ready.apk);
                 OutputStream out = session.openWrite("base.apk", 0, ready.apk.length())) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                session.fsync(out);
            }
            Intent status = new Intent(app, MainActivity.class)
                    .setAction(ACTION_INSTALL_STATUS)
                    .putExtra(EXTRA_OUR_SESSION, id);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getActivity(app, id, status, flags).getIntentSender());
        } catch (Exception e) {
            try {
                installer.abandonSession(id);
            } catch (Exception ignored) {
            }
            throw e;
        }
        return id;
    }

    static byte[] fetch(String url, int limit) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                if (out.size() > limit) throw new IllegalStateException("answer too large");
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    static void download(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            long total = 0;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                total += n;
                if (total > 50L * 1024 * 1024) throw new IllegalStateException("download too large");
            }
        } finally {
            c.disconnect();
        }
    }

    /** GitHub answers release downloads with a redirect to its file host (both https). */
    static HttpURLConnection open(String url) throws Exception {
        for (int hops = 0; hops < 5; hops++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10_000);
            c.setReadTimeout(30_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("User-Agent", "HoloMeGO-updater");
            int status = c.getResponseCode();
            if (status >= 300 && status < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                if (next == null || !next.startsWith("https://")) throw new IllegalStateException("bad redirect");
                url = next;
                continue;
            }
            if (status != 200) {
                c.disconnect();
                throw new IllegalStateException("HTTP " + status + " for " + url);
            }
            return c;
        }
        throw new IllegalStateException("too many redirects");
    }

    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) digest.update(buffer, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.US, "%02x", b));
        return hex.toString();
    }
}
