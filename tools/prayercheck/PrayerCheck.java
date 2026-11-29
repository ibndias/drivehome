package com.drivehome.launcher;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;

/**
 * Desktop check of PrayerTimes against published schedules (no Android needed):
 *   .\tools\prayercheck.ps1
 * Reference values were fetched on 2026-11-29 from api.aladhan.com (plain calculation, no offsets)
 * and api.myquran.com (Kemenag's official schedule for Kota Jakarta, which includes its margin).
 * Fails (exit 1) if any time is more than 1 minute off.
 */
public final class PrayerCheck {
    private static int worst;
    private static int failures;

    public static void main(String[] args) {
        PrayerTimes.Method kemenagPlain = new PrayerTimes.Method("k0", "Kemenag, no margin", 20, 18, 0, 0);
        PrayerTimes.Method kemenag = PrayerTimes.byId("kemenag");

        check("Jakarta, aladhan method 20", "Asia/Jakarta", 2026, 11, 29, -6.2087634, 106.845599, kemenagPlain,
                "04:03 05:27 11:41 15:06 17:54 19:09");
        check("Makkah, Umm al-Qura", "Asia/Riyadh", 2026, 11, 29, 21.4225, 39.8262, PrayerTimes.byId("makkah"),
                "05:20 06:40 12:09 15:16 17:37 19:07");
        check("London, MWL", "Europe/London", 2026, 11, 29, 51.5074, -0.1278, PrayerTimes.byId("mwl"),
                "05:40 07:41 11:49 13:39 15:56 17:51");
        check("New York, ISNA (summer time)", "America/New_York", 2026, 6, 15, 40.7128, -74.0060,
                PrayerTimes.byId("isna"), "03:45 05:24 12:57 16:57 20:29 22:09");
        // Kemenag does not publish the coordinates behind "Kota Jakarta"; Monas (city centre) is used.
        check("Jakarta, Kemenag official (Nov)", "Asia/Jakarta", 2026, 11, 29, -6.1754, 106.8272, kemenag,
                "04:06 05:24 11:44 15:09 17:58 19:12");
        check("Jakarta, Kemenag official (Jun)", "Asia/Jakarta", 2026, 6, 15, -6.1754, 106.8272, kemenag,
                "04:39 05:57 11:57 15:18 17:49 19:04");
        check("Jakarta, Kemenag, 4 km south", "Asia/Jakarta", 2026, 6, 15, -6.2088, 106.8456, kemenag,
                "04:39 05:57 11:57 15:18 17:49 19:04");

        // Auto method selection and the polar fallback.
        expect("auto Jakarta", PrayerTimes.forLocation(-6.2, 106.8).id, "kemenag");
        expect("auto Makkah", PrayerTimes.forLocation(21.4, 39.8).id, "makkah");
        expect("auto Karachi", PrayerTimes.forLocation(24.9, 67.0).id, "karachi");
        expect("auto Chicago", PrayerTimes.forLocation(41.9, -87.6).id, "isna");
        expect("auto Berlin", PrayerTimes.forLocation(52.5, 13.4).id, "mwl");
        long[] polar = PrayerTimes.compute(2026, 6, 21, 78.2, 15.6, PrayerTimes.byId("mwl"), false);
        expect("Svalbard midsummer has no sunset", String.valueOf(polar), "null");
        long[] oslo = PrayerTimes.compute(2026, 6, 21, 59.91, 10.75, PrayerTimes.byId("mwl"), false);
        expect("Oslo midsummer uses the angle rule", oslo == null ? "null" : "ok", "ok");

        System.out.println("worst difference: " + worst + " min; failures: " + failures);
        if (failures > 0) System.exit(1);
    }

    private static void check(String name, String zone, int y, int m, int d, double lat, double lng,
            PrayerTimes.Method method, String expected) {
        long[] t = PrayerTimes.compute(y, m, d, lat, lng, method, false);
        SimpleDateFormat f = new SimpleDateFormat("HH:mm");
        f.setTimeZone(TimeZone.getTimeZone(zone));
        String[] want = expected.split(" ");
        int[] idx = {PrayerTimes.FAJR, PrayerTimes.SUNRISE, PrayerTimes.DHUHR, PrayerTimes.ASR,
            PrayerTimes.MAGHRIB, PrayerTimes.ISHA};
        StringBuilder got = new StringBuilder();
        StringBuilder diff = new StringBuilder();
        boolean bad = false;
        for (int i = 0; i < idx.length; i++) {
            String g = t == null ? "--:--" : f.format(new Date(t[idx[i]]));
            got.append(g).append(' ');
            int delta = t == null ? 99 : minutes(g) - minutes(want[i]);
            diff.append(delta >= 0 ? "+" : "").append(delta).append(' ');
            worst = Math.max(worst, Math.abs(delta));
            if (Math.abs(delta) > 1) bad = true;
        }
        if (bad) failures++;
        System.out.printf("%-34s got %s%n%-34s ref %s  diff %s%s%n", name, got, "", expected, diff,
                bad ? "  <-- FAIL" : "");
    }

    private static int minutes(String hhmm) {
        return Integer.parseInt(hhmm.substring(0, 2)) * 60 + Integer.parseInt(hhmm.substring(3, 5));
    }

    private static void expect(String name, String got, String want) {
        boolean ok = want.equals(got);
        if (!ok) failures++;
        System.out.println((ok ? "ok   " : "FAIL ") + name + ": " + got);
    }
}
