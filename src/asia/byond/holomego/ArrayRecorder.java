package asia.byond.holomego;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import java.util.Locale;

/**
 * Records the robot's microphone array itself when the maker's speech service isn't holding it
 * (user, 8 Dec 2026: "Yes, build 1.8").
 *
 * On the robot the array is a USB sound card ("AIUI-USB-MC", 8 channels at 16 kHz). An ordinary
 * one-channel recording of it (what the WebView makes) is almost silent (-82 dBFS): the sound is on
 * other channels. This opens all of its channels, picks the ones that carry sound when listening
 * starts (within 25 dB of the loudest, and above -75 dBFS: that leaves out dead channels, and the
 * speaker's echo-reference channel while the guide is quiet), averages them into one 16 kHz channel
 * and evens out the level (at most 8x louder). Each channel's level goes to the log, so the layout of
 * the array can be learnt from the robot.
 */
final class ArrayRecorder {
    static final int RATE = 16000;
    static final int PICK_FRAMES = RATE * 4 / 10; // the first 0.4 s decide which channels to use
    static final float MAX_GAIN = 8f;
    static final float LIMIT = 24000f; // about -3 dBFS

    interface Out { void pcm(byte[] mono); }

    final AudioDeviceInfo device;
    final int channels;
    volatile boolean running;
    Thread thread;

    // Levels since the last report, per channel.
    final double[] sum;
    final int[] peak;
    long frames;
    double outSum;
    int outPeak;
    long outFrames;
    boolean[] chosen;
    float gain = 1f;

    /** The robot's microphone array among Android's inputs, or null on any other device. */
    static AudioDeviceInfo find(Context app) {
        AudioManager am = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        AudioDeviceInfo best = null;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int type = d.getType();
            if (type != AudioDeviceInfo.TYPE_USB_DEVICE && type != AudioDeviceInfo.TYPE_USB_HEADSET) continue;
            if (String.valueOf(d.getProductName()).toUpperCase(Locale.US).contains("AIUI")) return d;
            if (maxChannels(d) > 2) best = d;
        }
        return best;
    }

    static int maxChannels(AudioDeviceInfo d) {
        int most = 0;
        for (int c : d.getChannelCounts()) most = Math.max(most, c);
        return most;
    }

    ArrayRecorder(AudioDeviceInfo device) {
        this(device, Math.max(1, Math.min(maxChannels(device), 16)));
    }

    /** Only the mixing (channel choice, averaging, level), for audio that comes from elsewhere (SavedAudioTap). */
    ArrayRecorder(int channels) {
        this(null, channels);
    }

    private ArrayRecorder(AudioDeviceInfo device, int channels) {
        this.device = device;
        this.channels = channels;
        sum = new double[channels];
        peak = new int[channels];
    }

    String describe() {
        return device == null ? channels + " channels" : "#" + device.getId() + " \"" + device.getProductName() + "\", " + channels + " channels";
    }

    /** Opens the array and starts sending; false (and why, in the log) when Android won't open it. */
    synchronized boolean start(final Out out) {
        if (running) return true;
        final AudioRecord r;
        try {
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelIndexMask((1 << channels) - 1).build();
            r = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(fmt)
                    .setBufferSizeInBytes(RATE * channels * 2 / 2).build();
        } catch (Throwable e) {
            MicProbe.out("robot microphone: Android won't open the mic array (" + e + "); the maker's speech service probably has it");
            return false;
        }
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            MicProbe.out("robot microphone: Android won't open the mic array (state " + r.getState() + ")");
            return false;
        }
        r.setPreferredDevice(device);
        try {
            r.startRecording();
        } catch (Throwable e) {
            r.release();
            MicProbe.out("robot microphone: the mic array opened but won't record (" + e + ")");
            return false;
        }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            r.release();
            MicProbe.out("robot microphone: the mic array opened but won't record");
            return false;
        }
        begin();
        running = true;
        thread = new Thread(() -> loop(r, out), "HoloMeGO-array");
        thread.start();
        AudioDeviceInfo routed = r.getRoutedDevice();
        MicProbe.out("robot microphone: recording the mic array " + describe() + (routed == null ? "" : " (routed to #" + routed.getId() + ")"));
        return true;
    }

    synchronized void stop() {
        running = false;
    }

    void loop(AudioRecord r, Out out) {
        short[] buf = new short[RATE / 20 * channels]; // 50 ms
        try {
            while (running) {
                int n = r.read(buf, 0, buf.length);
                if (n <= 0) {
                    if (n < 0) {
                        MicProbe.out("robot microphone: reading the mic array failed (" + n + ")");
                        break;
                    }
                    continue;
                }
                feed(buf, n, out);
            }
        } catch (Throwable e) {
            MicProbe.out("robot microphone: the mic array recording stopped: " + e);
        } finally {
            try { r.stop(); } catch (Throwable ignored) { }
            r.release();
            running = false;
            MicProbe.out("robot microphone: stopped recording the mic array");
        }
    }

    // What the mixing remembers while one listen lasts.
    double[] pick;
    long pickFrames;
    float env = 1f;
    float floor = 1e9f;   // the quietest recent level (before the gain): background noise
    volatile long quietSince; // SystemClock.elapsedRealtime() since nothing louder than the background; 0 = sound now

    /** Before the first block of a new listen: choose the channels again, from the start. */
    synchronized void begin() {
        chosen = null;
        gain = 1f;
        pick = new double[channels];
        pickFrames = 0;
        env = 1f;
        floor = 1e9f;
        quietSince = 0;
    }

    /** How long there has been nothing louder than the background noise (nobody talking, the guide quiet). */
    long quietForMs() {
        long since = quietSince;
        return since == 0 ? 0 : android.os.SystemClock.elapsedRealtime() - since;
    }

    /** One block of interleaved 16-bit frames (n samples, all channels): levels, channel choice, one channel out. */
    void feed(short[] buf, int n, Out out) {
        int f = n / channels;
        if (f <= 0) return;
        synchronized (this) {
            for (int i = 0; i < f * channels; i++) {
                int c = i % channels, v = buf[i];
                sum[c] += (double) v * v;
                if (Math.abs(v) > peak[c]) peak[c] = Math.abs(v);
            }
            frames += f;
        }
        if (chosen == null) {
            for (int i = 0; i < f * channels; i++) pick[i % channels] += (double) buf[i] * buf[i];
            pickFrames += f;
            if (pickFrames < PICK_FRAMES) return;
            chosen = choose(pick, pickFrames);
        }
        byte[] mono = new byte[f * 2];
        int used = 0;
        for (boolean b : chosen) if (b) used++;
        double blockSum = 0, rawSum = 0;
        int blockPeak = 0;
        float g = gain;
        for (int i = 0; i < f; i++) {
            float s = 0;
            for (int c = 0; c < channels; c++) if (chosen[c]) s += buf[i * channels + c];
            s /= Math.max(1, used);
            rawSum += (double) s * s;
            env = Math.max(Math.abs(s), env * 0.99995f);
            // Loud sound turns the level down at once (no clipping when someone starts talking after a quiet spell).
            if (Math.abs(s) * g > LIMIT) g = LIMIT / Math.abs(s);
            int o = (int) Math.max(-32768, Math.min(32767, s * g));
            mono[2 * i] = (byte) o;
            mono[2 * i + 1] = (byte) (o >> 8);
            blockSum += (double) o * o;
            blockPeak = Math.max(blockPeak, Math.abs(o));
        }
        synchronized (this) {
            outSum += blockSum;
            outPeak = Math.max(outPeak, blockPeak);
            outFrames += f;
        }
        // Quiet = within 8 dB of the background noise, which follows the quietest blocks (and creeps up slowly).
        float raw = (float) Math.sqrt(rawSum / f);
        floor = raw < floor ? raw : floor * 1.01f;
        if (raw <= Math.max(floor * 2.5f, 3f)) {
            if (quietSince == 0) quietSince = android.os.SystemClock.elapsedRealtime();
        } else {
            quietSince = 0;
        }
        // Even out the level: aim for peaks near -10 dBFS, at most MAX_GAIN louder; down at once, up slowly.
        float want = Math.max(1f, Math.min(MAX_GAIN, 10000f / Math.max(env, 1f)));
        gain = want < g ? want : g + (want - g) * 0.05f;
        out.pcm(mono);
    }

    boolean[] choose(double[] pick, long pickFrames) {
        double[] rms = new double[channels];
        double loudest = 0;
        for (int c = 0; c < channels; c++) {
            rms[c] = Math.sqrt(pick[c] / Math.max(1, pickFrames));
            loudest = Math.max(loudest, rms[c]);
        }
        boolean[] use = new boolean[channels];
        double floor = Math.max(loudest / 18, 32768 * Math.pow(10, -75 / 20.0)); // 25 dB under the loudest, and -75 dBFS
        StringBuilder s = new StringBuilder();
        int count = 0;
        for (int c = 0; c < channels; c++) {
            use[c] = rms[c] >= floor;
            if (use[c]) count++;
            s.append(String.format(Locale.US, " %d:%s%.0f", c, use[c] ? "*" : "", MicProbe.db(rms[c])));
        }
        if (count == 0) {
            int best = 0;
            for (int c = 1; c < channels; c++) if (rms[c] > rms[best]) best = c;
            use[best] = true;
        }
        MicProbe.out("robot microphone: channel levels when listening started (dBFS, * = used):" + s);
        return use;
    }

    /** Each channel's level since the last call, and what went out. */
    synchronized String takeReport() {
        if (frames == 0) return null;
        StringBuilder s = new StringBuilder("mic array channels (dBFS, * = used):");
        for (int c = 0; c < channels; c++) {
            s.append(String.format(Locale.US, " %d:%s%.0f", c, chosen != null && chosen[c] ? "*" : "",
                    MicProbe.db(Math.sqrt(sum[c] / frames))));
            sum[c] = 0;
            peak[c] = 0;
        }
        if (outFrames > 0) {
            s.append(String.format(Locale.US, "; sent %s, gain %.1fx", MicProbe.level(Math.sqrt(outSum / outFrames), outPeak), gain));
        }
        frames = 0;
        outSum = 0;
        outPeak = 0;
        outFrames = 0;
        return s.toString();
    }
}
