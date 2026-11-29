package com.drivehome.launcher;

import android.content.SharedPreferences;
import android.location.Location;

import java.util.Calendar;
import java.util.Locale;

/**
 * Prayer-time state for the home screen: the position (last GPS fix, saved so the times are right
 * from the first second after a restart and with no signal or network), the chosen method, and the
 * schedule that matters now (today's, or tomorrow's once Isha has passed).
 *
 * Computing a day costs microseconds, so nothing is cached beyond the position.
 */
final class Prayers {
    static final String AUTO = "auto";
    private static final String KEY_LAT = "prayer_lat";
    private static final String KEY_LNG = "prayer_lng";
    private static final String KEY_METHOD = "prayer_method";
    private static final String KEY_HANAFI = "prayer_hanafi";
    /** True = strip hidden (system menu); also turns the alerts off. */
    private static final String KEY_HIDDEN = "prayers_hidden";
    private static final String KEY_ALERT = "prayer_alert";
    /** Display name of the imported audio file (the copy lives in PrayerSound.file()). */
    private static final String KEY_SOUND_NAME = "prayer_sound_name";

    /** Alert at the start of each prayer: built-in chime, the user's audio file, no sound, none. */
    static final String ALERT_CHIME = "chime";
    static final String ALERT_FILE = "file";
    static final String ALERT_SILENT = "silent";
    static final String ALERT_OFF = "off";
    /** Save the new position (and recompute) after moving this far: ~3 km, a few seconds of time. */
    private static final double MOVE_DEG = 0.03;
    /** A prayer stays highlighted as "now" for this long after it begins. */
    static final long NOW_WINDOW_MS = 10 * 60000L;

    /** What the strip shows at one moment. */
    static final class Now {
        /** Epoch millis, indexed PrayerTimes.IMSAK..ISHA. */
        long[] times;
        boolean tomorrow;
        /** Index into PrayerTimes.PRAYERS of the highlighted prayer. */
        int highlight;
        /** True while the highlighted prayer has just begun (else it is the next one). */
        boolean current;
        /** Minutes until the highlighted prayer (0 when current). */
        int minutesLeft;
        /** Prayers before this index into PRAYERS are past. */
        int firstUpcoming;
    }

    private final SharedPreferences prefs;
    private double lat;
    private double lng;
    /** Time of the last fix seen in this process, or 0 (position came from the saved one). */
    private long lastFix;

    Prayers(SharedPreferences prefs) {
        this.prefs = prefs;
        lat = Double.longBitsToDouble(prefs.getLong(KEY_LAT, Double.doubleToLongBits(Double.NaN)));
        lng = Double.longBitsToDouble(prefs.getLong(KEY_LNG, Double.doubleToLongBits(Double.NaN)));
    }

    boolean hasPosition() {
        return !Double.isNaN(lat) && !Double.isNaN(lng);
    }

    double lat() {
        return lat;
    }

    double lng() {
        return lng;
    }

    long lastFix() {
        return lastFix;
    }

    /** Takes a fix; true if the position moved enough to change the times (then it is also saved). */
    boolean onLocation(Location l) {
        if (l == null) return false;
        double la = l.getLatitude();
        double ln = l.getLongitude();
        if (Double.isNaN(la) || Double.isNaN(ln) || Math.abs(la) > 90 || Math.abs(ln) > 180) return false;
        if (la == 0 && ln == 0) return false; // "no fix" placeholder some GPS stacks report
        lastFix = System.currentTimeMillis();
        if (hasPosition() && Math.abs(la - lat) < MOVE_DEG && Math.abs(ln - lng) < MOVE_DEG) return false;
        lat = la;
        lng = ln;
        prefs.edit()
                .putLong(KEY_LAT, Double.doubleToLongBits(la))
                .putLong(KEY_LNG, Double.doubleToLongBits(ln))
                .apply();
        return true;
    }

    /** Uses an older (last known) fix only when there is no position at all yet. */
    boolean seed(Location l) {
        if (hasPosition() || l == null) return false;
        boolean changed = onLocation(l);
        lastFix = 0; // not a live fix
        return changed;
    }

    /** The stored choice: AUTO or a method id. */
    String methodChoice() {
        String id = prefs.getString(KEY_METHOD, AUTO);
        return PrayerTimes.byId(id) != null ? id : AUTO;
    }

    void setMethodChoice(String id) {
        prefs.edit().putString(KEY_METHOD, PrayerTimes.byId(id) != null ? id : AUTO).apply();
    }

    /** The method in use: the chosen one, or the usual one for the position. */
    PrayerTimes.Method method() {
        PrayerTimes.Method m = PrayerTimes.byId(methodChoice());
        if (m != null) return m;
        return hasPosition() ? PrayerTimes.forLocation(lat, lng) : PrayerTimes.byId("mwl");
    }

    boolean hanafi() {
        return prefs.getBoolean(KEY_HANAFI, false);
    }

    void setHanafi(boolean on) {
        prefs.edit().putBoolean(KEY_HANAFI, on).apply();
    }

    boolean hidden() {
        return prefs.getBoolean(KEY_HIDDEN, false);
    }

    void setHidden(boolean hidden) {
        prefs.edit().putBoolean(KEY_HIDDEN, hidden).apply();
    }

    /** One of ALERT_*; ALERT_FILE only while an imported file exists (else the chime). */
    String alertMode(boolean fileExists) {
        String m = prefs.getString(KEY_ALERT, ALERT_CHIME);
        if (ALERT_FILE.equals(m)) return fileExists ? m : ALERT_CHIME;
        return ALERT_SILENT.equals(m) || ALERT_OFF.equals(m) ? m : ALERT_CHIME;
    }

    void setAlertMode(String mode) {
        prefs.edit().putString(KEY_ALERT, mode).apply();
    }

    String soundName() {
        return prefs.getString(KEY_SOUND_NAME, null);
    }

    void setSoundName(String name) {
        prefs.edit().putString(KEY_SOUND_NAME, name).apply();
    }

    /** The first of the five prayers that begins after `after`: {PrayerTimes index, epoch millis}, or null. */
    long[] nextStart(long after) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(after);
        for (int d = 0; d < 2; d++) {
            long[] t = day(cal);
            if (t != null) {
                for (int k : PrayerTimes.PRAYERS) {
                    if (t[k] > after) return new long[] {k, t[k]};
                }
            }
            cal.add(Calendar.DAY_OF_MONTH, 1);
        }
        return null;
    }

    /** Schedule for the local date of cal, or null (no position, or no sunrise/sunset there). */
    long[] day(Calendar cal) {
        if (!hasPosition()) return null;
        return PrayerTimes.compute(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH), lat, lng, method(), hanafi());
    }

    /** The state at `now`, or null when no schedule can be computed. */
    Now at(long now) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        long[] t = day(cal);
        if (t == null) return null;
        Now n = new Now();
        for (int i = 0; i < PrayerTimes.PRAYERS.length; i++) {
            long start = t[PrayerTimes.PRAYERS[i]];
            if (now < start) {
                fill(n, t, false, i, false, now, start);
                return n;
            }
            if (now < start + NOW_WINDOW_MS) {
                fill(n, t, false, i, true, now, start);
                return n;
            }
        }
        // After Isha: tomorrow's schedule, Fajr next.
        cal.add(Calendar.DAY_OF_MONTH, 1);
        long[] next = day(cal);
        if (next == null) return null;
        fill(n, next, true, 0, false, now, next[PrayerTimes.FAJR]);
        return n;
    }

    private static void fill(Now n, long[] t, boolean tomorrow, int index, boolean current, long now, long start) {
        n.times = t;
        n.tomorrow = tomorrow;
        n.highlight = index;
        n.current = current;
        n.minutesLeft = current ? 0 : (int) Math.max(1, (start - now + 59999) / 60000);
        n.firstUpcoming = index;
    }

    // ---------------------------------------------------------------------------------- wording

    /** Indonesian / Malay names where the device speaks them, else English; indexed IMSAK..ISHA. */
    static String[] names(Locale l) {
        String lang = l == null ? "" : l.getLanguage();
        if ("in".equals(lang) || "id".equals(lang)) {
            return new String[] {"Imsak", "Subuh", "Terbit", "Dzuhur", "Ashar", "Maghrib", "Isya"};
        }
        if ("ms".equals(lang)) {
            return new String[] {"Imsak", "Subuh", "Syuruk", "Zohor", "Asar", "Maghrib", "Isyak"};
        }
        return new String[] {"Imsak", "Fajr", "Sunrise", "Dhuhr", "Asr", "Maghrib", "Isha"};
    }

    static boolean malayWorld(Locale l) {
        String lang = l == null ? "" : l.getLanguage();
        return "in".equals(lang) || "id".equals(lang) || "ms".equals(lang);
    }

    /** "in 1h 20m" / "20m lagi"; "now" / "sekarang" when current. */
    static String note(Now n, Locale l) {
        boolean ms = malayWorld(l);
        if (n.current) return ms ? "sekarang" : "now";
        int h = n.minutesLeft / 60;
        int m = n.minutesLeft % 60;
        String span = h > 0 ? h + (ms ? "j " : "h ") + m + "m" : m + "m";
        return ms ? span + " lagi" : "in " + span;
    }

    /** Widest possible note, for a stable plate width. */
    static String noteTemplate(Locale l) {
        return malayWorld(l) ? "23j 59m lagi" : "in 23h 59m";
    }

    /** Alert text: "It's time for Maghrib" / "Sudah masuk waktu Maghrib". */
    static String alertText(String name, Locale l) {
        String lang = l == null ? "" : l.getLanguage();
        if ("in".equals(lang) || "id".equals(lang)) return "Sudah masuk waktu " + name;
        if ("ms".equals(lang)) return "Telah masuk waktu " + name;
        return "It's time for " + name;
    }

    static String title(Locale l) {
        String lang = l == null ? "" : l.getLanguage();
        if ("in".equals(lang) || "id".equals(lang)) return "Jadwal salat";
        if ("ms".equals(lang)) return "Waktu solat";
        return "Prayer times";
    }
}
