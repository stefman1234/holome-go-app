package asia.byond.holomego;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

/**
 * Receives audio from the robot maker's speech service (user, 8 Dec 2026: "can we add more logging to
 * see if we can get to the microphone?").
 *
 * On the Amy robots the microphone array is a USB sound card that the maker's AiuiMixedService reads
 * directly, so Android (and the WebView) never sees it. That service has a hook: a client calls
 * IAlsaServerConnecter.bindAslaServer(package, serviceClass) on it, it binds to that client service and
 * then pushes every block of its cleaned 16 kHz audio through IAlsaRawDataSender.sendAlsaData(byte[]).
 * This is the client side of that, written against the two interfaces as they are in the maker's SDK
 * (descriptor "com.csjbot.asragent.IAlsaRawDataSender", one method, transaction 1, a byte array), so the
 * SDK itself isn't bundled. The maker's service still feeds its own recogniser too; this only listens.
 *
 * RobotMic receives what arrives here: it logs the levels and, while the page listens, passes the audio
 * to the page as its microphone. Nothing is recorded or uploaded.
 */
public final class MicTapService extends Service {
    static final String SENDER = "com.csjbot.asragent.IAlsaRawDataSender";
    static final int TRANSACTION_SEND = 1;

    interface Listener { void onAudio(int uid, byte[] data); }

    static volatile Listener listener;
    static volatile long boundAt;
    static volatile long chunksOutsideWindow;
    static volatile long bytesOutsideWindow;

    final Binder binder = new Binder() {
        {
            attachInterface(null, SENDER);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
            if (code == TRANSACTION_SEND) {
                data.enforceInterface(SENDER);
                byte[] audio = data.createByteArray();
                Listener l = listener;
                if (l != null) {
                    l.onAudio(Binder.getCallingUid(), audio);
                } else if (audio != null) {
                    chunksOutsideWindow++;
                    bytesOutsideWindow += audio.length;
                }
                if (reply != null) reply.writeNoException();
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        boundAt = SystemClock.elapsedRealtime();
        MicProbe.out("the maker's speech service bound to HoloMe GO's audio receiver (" + intent + ")");
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        MicProbe.out("the maker's speech service let go of HoloMe GO's audio receiver");
        return false;
    }
}
