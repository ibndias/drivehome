package com.drivehome.launcher;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.text.format.DateFormat;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * The alert at the start of each prayer, also while another app (Maps) is in front.
 *
 * Only the next prayer is ever scheduled; when it fires, the following one is. Rescheduled when the
 * position, method, Asr rule or alert setting changes, when the home screen resumes, and on clock /
 * time-zone changes and boot. The alarm is RTC, not RTC_WAKEUP: a parked car's unit is never woken
 * (amplifier, battery); an alert that arrives late because the unit was asleep is dropped.
 */
public final class PrayerAlarm extends BroadcastReceiver {
    private static final String TAG = "DriveHomePrayer";
    static final String ACTION_ALERT = "com.drivehome.launcher.PRAYER_ALERT";
    static final String ACTION_STOP = "com.drivehome.launcher.PRAYER_STOP";
    static final String EXTRA_INDEX = "index";
    static final String EXTRA_AT = "at";
    static final String EXTRA_TEST = "test";

    static final int NOTIFICATION_ID = 0x5a1a;
    private static final String CHANNEL = "prayer";
    /** Drop an alert this late (unit was asleep, or the clock jumped). */
    private static final long STALE_MS = 3 * 60000L;
    /** The alert disappears by itself after this long. */
    private static final long NOTIFICATION_TIMEOUT_MS = 15 * 60000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        try {
            if (ACTION_STOP.equals(action)) {
                PrayerSound.stop(context);
                notifications(context).cancel(NOTIFICATION_ID);
                return;
            }
            Prayers prayers = new Prayers(HomeActivity.prefs(context));
            if (ACTION_ALERT.equals(action)) {
                refreshPosition(context, prayers);
                alert(context, prayers, intent.getIntExtra(EXTRA_INDEX, -1), intent.getLongExtra(EXTRA_AT, 0L));
            }
            // Alert, TIME_SET, TIMEZONE_CHANGED, BOOT_COMPLETED: (re)arm the next one.
            schedule(context, prayers);
        } catch (RuntimeException e) {
            Log.w(TAG, "receive " + action, e);
        }
    }

    private static void alert(Context c, Prayers prayers, int index, long at) {
        long now = System.currentTimeMillis();
        if (index < 0 || index >= PrayerTimes.COUNT || now - at > STALE_MS || at - now > 60000L) return;
        if (!enabled(c, prayers)) return;
        String mode = prayers.alertMode(PrayerSound.file(c).isFile());
        if (Prayers.ALERT_SILENT.equals(mode)) {
            NotificationManager nm = notifications(c);
            nm.cancel(NOTIFICATION_ID); // pop up again even if the last alert is still there
            nm.notify(NOTIFICATION_ID, notification(c, index, at, false, false));
        } else {
            PrayerSound.play(c, index, at, false);
        }
    }

    private static boolean enabled(Context c, Prayers prayers) {
        return prayers.hasPosition() && !prayers.hidden()
                && !Prayers.ALERT_OFF.equals(prayers.alertMode(true));
    }

    /** Arms (or cancels) the alarm for the next prayer. Cheap: one day's calculation + one binder call. */
    static void schedule(Context c, Prayers prayers) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long now = System.currentTimeMillis();
            long[] next = enabled(c, prayers) ? prayers.nextStart(now + 1000L) : null;
            if (next == null) {
                am.cancel(alarmIntent(c, -1, 0L));
                return;
            }
            am.setExactAndAllowWhileIdle(AlarmManager.RTC, next[1], alarmIntent(c, (int) next[0], next[1]));
        } catch (RuntimeException e) {
            Log.w(TAG, "schedule", e);
        }
    }

    private static PendingIntent alarmIntent(Context c, int index, long at) {
        Intent i = new Intent(c, PrayerAlarm.class)
                .setAction(ACTION_ALERT)
                .putExtra(EXTRA_INDEX, index)
                .putExtra(EXTRA_AT, at);
        return PendingIntent.getBroadcast(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Maps keeps the GPS on while driving: use its latest fix so a long trip doesn't skew the times. */
    private static void refreshPosition(Context c, Prayers prayers) {
        try {
            if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            Location l = lm == null ? null : lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (l != null && System.currentTimeMillis() - l.getTime() < 30 * 60000L) prayers.onLocation(l);
        } catch (RuntimeException ignored) {
            // no GPS provider
        }
    }

    // ------------------------------------------------------------------------------------------ notification

    static NotificationManager notifications(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            // High importance = heads-up over Maps. No channel sound: PrayerSound plays it, so it
            // can be the user's adhan, follow the media volume and pause the music.
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Prayer times", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("Alert at the start of each prayer");
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return nm;
    }

    /**
     * The alert. playing = it carries Stop (sound on). Tapping it, Stop and swiping it away all
     * silence the sound; none of them leaves the app in front (Maps stays).
     */
    static Notification notification(Context c, int index, long at, boolean test, boolean playing) {
        notifications(c); // channel
        Locale loc = Locale.getDefault();
        String title;
        String text;
        if (test) {
            title = "Prayer alert test";
            text = "This plays at the start of each prayer";
        } else {
            String name = Prayers.names(loc)[index];
            String time = new SimpleDateFormat(DateFormat.is24HourFormat(c) ? "HH:mm" : "h:mm", loc).format(new Date(at));
            title = name + "  " + time;
            text = Prayers.alertText(name, loc);
        }
        PendingIntent stop = PendingIntent.getBroadcast(c, 1,
                new Intent(c, PrayerAlarm.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_prayer)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setOnlyAlertOnce(true) // the "sound ended" update must not pop up again
                .setShowWhen(!test)
                .setWhen(test ? System.currentTimeMillis() : at)
                .setContentIntent(stop)
                .setDeleteIntent(stop)
                .setAutoCancel(true);
        if (playing) {
            b.addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        } else {
            b.setTimeoutAfter(NOTIFICATION_TIMEOUT_MS);
        }
        return b.build();
    }
}
