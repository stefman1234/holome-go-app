package asia.byond.holomego;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * After an update replaces the app, Android stops it. This opens it again, so the tablet goes
 * back to the HoloMe GO page by itself. (The install result usually reopens it first; this is
 * the fallback, and Android may refuse it while another app is in front.)
 */
public class UpdatedReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) return;
        try {
            context.startActivity(new Intent(context, MainActivity.class)
                    .setAction(Intent.ACTION_MY_PACKAGE_REPLACED)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {
        }
    }
}
