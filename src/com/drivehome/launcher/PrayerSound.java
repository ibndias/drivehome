package com.drivehome.launcher;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Plays the prayer alert: the built-in chime (synthesised, no audio file in the APK) or the user's
 * own adhan, imported once into app storage. A foreground service, so a full adhan plays to the end
 * while another app is in front.
 *
 * Media volume (the knob) and audio focus: music pauses for the adhan (ducks under the chime) and
 * resumes after. No focus (a phone call) = no sound, the notification alone. Music started again,
 * Stop, or a tap on the alert or on the home screen's prayer strip ends it.
 */
public final class PrayerSound extends Service implements AudioManager.OnAudioFocusChangeListener {
    private static final String TAG = "DriveHomePrayer";
    private static final String ACTION_PLAY = "com.drivehome.launcher.PLAY_PRAYER_SOUND";
    private static final int RATE = 22050;
    /** A full adhan is 3–5 minutes; a longer file is cut here. */
    private static final long MAX_PLAY_MS = 8 * 60000L;
    private static final long MAX_FILE_BYTES = 40L << 20;

    /** True from the first sample to the end (read by the home screen: tap the strip = stop). */
    static volatile boolean playing;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable finish = this::finish;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private MediaPlayer player;
    private boolean prepared;
    private boolean paused;
    private AudioTrack track;
    /** Left on screen when the sound ends (null for a test). */
    private Notification after;

    /** The imported audio file (may not exist). */
    static File file(Context c) {
        return new File(c.getFilesDir(), "prayer_sound");
    }

    /** Plays the selected sound; index/at name the prayer (ignored for a test). */
    static void play(Context c, int index, long at, boolean test) {
        Intent i = new Intent(c, PrayerSound.class)
                .setAction(ACTION_PLAY)
                .putExtra(PrayerAlarm.EXTRA_INDEX, index)
                .putExtra(PrayerAlarm.EXTRA_AT, at)
                .putExtra(PrayerAlarm.EXTRA_TEST, test);
        try {
            c.startForegroundService(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "start", e);
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, PrayerSound.class));
        } catch (RuntimeException ignored) {
        }
        playing = false;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_PLAY.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int index = intent.getIntExtra(PrayerAlarm.EXTRA_INDEX, -1);
        long at = intent.getLongExtra(PrayerAlarm.EXTRA_AT, System.currentTimeMillis());
        boolean test = intent.getBooleanExtra(PrayerAlarm.EXTRA_TEST, false);
        try {
            // A new alert must pop up: an earlier one still on screen would turn this into a
            // silent update (setOnlyAlertOnce). No effect while our own sound is still playing.
            if (!playing) PrayerAlarm.notifications(this).cancel(PrayerAlarm.NOTIFICATION_ID);
            startForeground(PrayerAlarm.NOTIFICATION_ID, PrayerAlarm.notification(this, index, at, test, true));
            release(); // a sound already playing (test pressed again, or an alert during a test)
            after = test ? null : PrayerAlarm.notification(this, index, at, false, false);
            Prayers prayers = new Prayers(HomeActivity.prefs(this));
            boolean useFile = Prayers.ALERT_FILE.equals(prayers.alertMode(file(this).isFile()));
            if (!start(useFile)) finish();
        } catch (RuntimeException e) {
            Log.w(TAG, "play", e);
            finish();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        release();
        super.onDestroy();
    }

    private boolean start(boolean useFile) {
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(useFile ? AudioAttributes.CONTENT_TYPE_MUSIC : AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        focus = new AudioFocusRequest.Builder(useFile
                        ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT            // music pauses, resumes after
                        : AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)  // music just dips
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(this, handler)
                .build();
        if (audio == null || audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focus = null;
            Log.i(TAG, "no audio focus (call?): alert without sound");
            return false;
        }
        if (useFile && startFile(attrs)) return true;
        return startChime(attrs);
    }

    private boolean startFile(AudioAttributes attrs) {
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(attrs);
            mp.setDataSource(file(this).getPath());
            mp.setOnPreparedListener(m -> {
                if (m != player) return;
                prepared = true;
                if (!paused) m.start();
            });
            mp.setOnCompletionListener(m -> finish());
            mp.setOnErrorListener((m, what, extra) -> {
                Log.w(TAG, "player error " + what + "/" + extra);
                finish();
                return true;
            });
            mp.prepareAsync();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "audio file", e);
            mp.release();
            return false;
        }
        player = mp;
        playing = true;
        handler.postDelayed(finish, MAX_PLAY_MS);
        return true;
    }

    private boolean startChime(AudioAttributes attrs) {
        short[] pcm = chime();
        AudioTrack t = null;
        try {
            t = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.length * 2)
                    .build();
            if (t.write(pcm, 0, pcm.length) != pcm.length) throw new IllegalStateException("write");
            t.play();
        } catch (RuntimeException e) {
            Log.w(TAG, "chime", e);
            if (t != null) t.release();
            return false;
        }
        track = t;
        playing = true;
        handler.postDelayed(finish, pcm.length * 1000L / RATE + 250);
        return true;
    }

    @Override
    public void onAudioFocusChange(int change) {
        switch (change) {
            case AudioManager.AUDIOFOCUS_LOSS: // music started again: the user's choice wins
                finish();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT: // a call or a prompt that won't mix
                if (player == null) {
                    finish(); // the chime is 3 s: no point resuming it
                } else {
                    paused = true;
                    if (prepared && player.isPlaying()) player.pause();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                setVolume(0.25f);
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
                setVolume(1f);
                if (paused) {
                    paused = false;
                    if (player != null && prepared) player.start();
                }
                break;
            default:
                break;
        }
    }

    private void setVolume(float v) {
        try {
            if (player != null) player.setVolume(v, v);
            if (track != null) track.setVolume(v);
        } catch (RuntimeException ignored) {
        }
    }

    /** Sound over (or impossible): leave the plain alert on screen, or nothing after a test. */
    private void finish() {
        release();
        if (after != null) {
            stopForeground(STOP_FOREGROUND_DETACH);
            try {
                PrayerAlarm.notifications(this).notify(PrayerAlarm.NOTIFICATION_ID, after);
            } catch (RuntimeException e) {
                Log.w(TAG, "notify", e);
            }
            after = null;
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        stopSelf();
    }

    private void release() {
        handler.removeCallbacks(finish);
        playing = false;
        prepared = false;
        paused = false;
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
            player = null;
        }
        if (track != null) {
            try {
                track.release();
            } catch (RuntimeException ignored) {
            }
            track = null;
        }
        if (focus != null && audio != null) {
            audio.abandonAudioFocusRequest(focus);
            focus = null;
        }
    }

    // ------------------------------------------------------------------------------------------ sounds

    /**
     * A soft three-note chime (G5, E5, C5 with two overtones each), 3.4 s, 16-bit mono. Sine
     * oscillators by recurrence (no Math.sin per sample): a few ms of work.
     */
    static short[] chime() {
        final double[] notes = {783.99, 659.25, 523.25};
        final double[] starts = {0.0, 0.45, 0.9};
        final double[] partials = {1.0, 2.0, 3.0};
        final double[] amps = {1.0, 0.28, 0.1};
        final double[] decays = {0.8, 0.4, 0.22}; // seconds, per partial
        int n = (int) (RATE * 3.4);
        int attack = RATE / 200; // 5 ms, no click
        float[] mix = new float[n];
        for (int j = 0; j < notes.length; j++) {
            int s0 = (int) (starts[j] * RATE);
            for (int p = 0; p < partials.length; p++) {
                double w = 2 * Math.PI * notes[j] * partials[p] / RATE;
                double c = 2 * Math.cos(w);
                double y1 = 0;            // sin(0)
                double y2 = -Math.sin(w); // sin(-w)
                double env = amps[p];
                double k = Math.exp(-1.0 / (decays[p] * RATE));
                for (int i = s0; i < n && env > 1e-4; i++) {
                    int t = i - s0;
                    double a = t < attack ? (double) t / attack : 1.0;
                    mix[i] += (float) (y1 * env * a);
                    double y = c * y1 - y2;
                    y2 = y1;
                    y1 = y;
                    env *= k;
                }
            }
        }
        float peak = 1e-6f;
        for (float v : mix) peak = Math.max(peak, Math.abs(v));
        int fade = (int) (RATE * 0.4);
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            float g = 0.7f * 32767f / peak;
            if (i > n - fade) g *= (float) (n - i) / fade;
            pcm[i] = (short) Math.round(mix[i] * g);
        }
        return pcm;
    }

    /**
     * Copies the chosen audio into app storage (so it survives the USB stick or SD card being
     * removed, and needs no storage permission later). Returns its display name, or null if it
     * can't be read or played. Blocking: call off the main thread.
     */
    static String importFile(Context c, Uri uri) {
        File tmp = new File(c.getFilesDir(), "prayer_sound.tmp");
        try (InputStream in = c.getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(tmp)) {
            if (in == null) throw new IOException("no stream");
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                total += r;
                if (total > MAX_FILE_BYTES) throw new IOException("file too large");
                out.write(buf, 0, r);
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "import", e);
            tmp.delete();
            return null;
        }
        if (!playable(tmp)) {
            tmp.delete();
            return null;
        }
        File f = file(c);
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) {
                tmp.delete();
                return null;
            }
        }
        String name = displayName(c, uri);
        return name != null && !name.isEmpty() ? name : "Audio file";
    }

    private static boolean playable(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getPath());
            String ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return ms != null && Long.parseLong(ms) > 0;
        } catch (RuntimeException e) {
            return false;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
                // IOException is declared from API 33's stubs
            }
        }
    }

    private static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (RuntimeException ignored) {
            // provider without names
        }
        return uri.getLastPathSegment();
    }
}
