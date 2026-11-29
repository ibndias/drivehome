package com.drivehome.launcher;

/**
 * Offline prayer times computed from the sun's position: no network and no data files, only the
 * date, the GPS position and a calculation method.
 *
 * Astronomy: the usual low-precision solar formulas (declination and equation of time; well under a
 * minute of error between the polar circles), sunrise/sunset with the sun's centre 0.833 degrees
 * below the horizon (refraction + its radius; per method), twilight angles, Asr by shadow length, the
 * "angle-based" rule for nights where twilight never fully ends (high latitudes in summer).
 *
 * Pure Java (no Android types), so it can be checked on a desktop JVM: see tools/prayercheck.
 */
final class PrayerTimes {
    static final int IMSAK = 0;
    static final int FAJR = 1;
    static final int SUNRISE = 2;
    static final int DHUHR = 3;
    static final int ASR = 4;
    static final int MAGHRIB = 5;
    static final int ISHA = 6;
    static final int COUNT = 7;

    /** The five daily prayers, in order (indexes into a schedule). */
    static final int[] PRAYERS = {FAJR, DHUHR, ASR, MAGHRIB, ISHA};

    /** A calculation convention: twilight angles plus the authority's own adjustments. */
    static final class Method {
        final String id;
        final String name;
        final double fajrAngle;
        /** Isha angle; ignored when {@link #ishaMinutes} is set. */
        final double ishaAngle;
        /** Isha = Maghrib + this many minutes (Umm al-Qura), or 0. */
        final int ishaMinutes;
        /**
         * Safety margin in minutes (Kemenag "ihtiyat"): added to every prayer and taken off sunrise,
         * and each time is then rounded outward to the whole minute (prayers up, sunrise down), so a
         * published time is never early. 0 = plain rounding to the nearest minute.
         */
        final int ihtiyat;
        /** Margin for Dhuhr, which some authorities set one minute longer than the rest. */
        final int dhuhrIhtiyat;
        /** Sun's centre below the horizon at sunrise/sunset, degrees (0.833 = refraction + radius). */
        final double horizon;

        Method(String id, String name, double fajrAngle, double ishaAngle, int ishaMinutes, int ihtiyat) {
            this(id, name, fajrAngle, ishaAngle, ishaMinutes, ihtiyat, ihtiyat, 0.833);
        }

        Method(String id, String name, double fajrAngle, double ishaAngle, int ishaMinutes, int ihtiyat,
                int dhuhrIhtiyat, double horizon) {
            this.id = id;
            this.name = name;
            this.fajrAngle = fajrAngle;
            this.ishaAngle = ishaAngle;
            this.ishaMinutes = ishaMinutes;
            this.ihtiyat = ihtiyat;
            this.dhuhrIhtiyat = dhuhrIhtiyat;
            this.horizon = horizon;
        }

        /** e.g. "Fajr 20°, Isha 18°, +2 min (Dhuhr +3)". */
        String detail() {
            StringBuilder b = new StringBuilder();
            b.append("Fajr ").append(deg(fajrAngle)).append(", Isha ");
            if (ishaMinutes > 0) b.append(ishaMinutes).append(" min after Maghrib");
            else b.append(deg(ishaAngle));
            if (ihtiyat > 0) b.append(", +").append(ihtiyat).append(" min");
            if (dhuhrIhtiyat != ihtiyat) b.append(" (Dhuhr +").append(dhuhrIhtiyat).append(')');
            return b.toString();
        }

        private static String deg(double a) {
            return (a == Math.rint(a) ? Integer.toString((int) a) : Double.toString(a)) + "°";
        }
    }

    static final Method[] METHODS = {
        // Kemenag's Ephemeris Hisab Rukyat: 2 min margin, 3 for Dhuhr, sun at -1 degree for sunrise/sunset.
        new Method("kemenag", "Kemenag (Indonesia)", 20, 18, 0, 2, 3, 1.0),
        new Method("jakim", "JAKIM (Malaysia)", 20, 18, 0, 0),
        new Method("muis", "MUIS (Singapore)", 20, 18, 0, 0),
        new Method("mwl", "Muslim World League", 18, 17, 0, 0),
        new Method("makkah", "Umm al-Qura (Makkah)", 18.5, 0, 90, 0),
        new Method("egypt", "Egyptian Authority", 19.5, 17.5, 0, 0),
        new Method("karachi", "Karachi", 18, 18, 0, 0),
        new Method("isna", "ISNA (North America)", 15, 15, 0, 0),
    };

    private PrayerTimes() {}

    /** The method with this id, or null. */
    static Method byId(String id) {
        if (id == null) return null;
        for (Method m : METHODS) {
            if (m.id.equals(id)) return m;
        }
        return null;
    }

    /**
     * The usual method for a position (rough boxes; anywhere else gets Muslim World League).
     * Indonesia, Malaysia, Singapore and Brunei all use 20/18 degrees; Kemenag's 2-minute margin
     * is the safe choice for the whole box.
     */
    static Method forLocation(double lat, double lng) {
        if (in(lat, lng, -11.5, 7.5, 94, 141.5)) return byId("kemenag");
        if (in(lat, lng, 12, 32.5, 34.5, 60)) return byId("makkah");     // Arabian Peninsula
        if (in(lat, lng, 22, 32, 24, 34.5)) return byId("egypt");
        if (in(lat, lng, 5, 37.5, 60, 93)) return byId("karachi");       // Pakistan, India, Bangladesh
        if (in(lat, lng, 14, 72, -170, -52)) return byId("isna");        // North America
        return byId("mwl");
    }

    private static boolean in(double lat, double lng, double s, double n, double w, double e) {
        return lat >= s && lat <= n && lng >= w && lng <= e;
    }

    /**
     * Times for the local calendar date y-m-d (month 1-12) at lat/lng, as epoch milliseconds on
     * whole minutes, indexed IMSAK..ISHA. Null where the sun does not rise or set that day.
     *
     * @param hanafi Asr when a shadow is twice an object's length (Hanafi) instead of once.
     */
    static long[] compute(int y, int m, int d, double lat, double lng, Method method, boolean hanafi) {
        if (method == null || Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 89.9) return null;
        Calc c = new Calc(julian(y, m, d), lat, lng);

        // First guesses in UT hours (local solar 5, 6, 12, 13, 18, 18 h), refined twice: the sun's
        // position is evaluated at each estimate, then at the improved one.
        double shift = -lng / 15.0;
        double fajr = 5 + shift;
        double sunrise = 6 + shift;
        double dhuhr = 12 + shift;
        double asr = 13 + shift;
        double sunset = 18 + shift;
        double isha = 18 + shift;
        for (int i = 0; i < 2; i++) {
            fajr = keep(c.angleTime(method.fajrAngle, fajr, true), fajr);
            sunrise = keep(c.angleTime(method.horizon, sunrise, true), sunrise);
            dhuhr = c.noon(dhuhr);
            asr = keep(c.asrTime(hanafi ? 2 : 1, asr), asr);
            sunset = keep(c.angleTime(method.horizon, sunset, false), sunset);
            isha = keep(c.angleTime(method.ishaAngle, isha, false), isha);
        }
        // Final pass leaves NaN where the sun never reaches the angle.
        fajr = c.angleTime(method.fajrAngle, fajr, true);
        sunrise = c.angleTime(method.horizon, sunrise, true);
        dhuhr = c.noon(dhuhr);
        asr = c.asrTime(hanafi ? 2 : 1, asr);
        sunset = c.angleTime(method.horizon, sunset, false);
        isha = c.angleTime(method.ishaAngle, isha, false);
        if (Double.isNaN(sunrise) || Double.isNaN(sunset) || Double.isNaN(asr)) return null;

        // Angle-based rule: Fajr/Isha no further from sunrise/sunset than angle/60 of the night.
        double night = 24 - (sunset - sunrise);
        double fajrMax = method.fajrAngle / 60.0 * night;
        if (Double.isNaN(fajr) || sunrise - fajr > fajrMax) fajr = sunrise - fajrMax;
        if (method.ishaMinutes > 0) {
            isha = sunset + method.ishaMinutes / 60.0;
        } else {
            double ishaMax = method.ishaAngle / 60.0 * night;
            if (Double.isNaN(isha) || isha - sunset > ishaMax) isha = sunset + ishaMax;
        }

        long day = Math.round((c.jd0 - 2440587.5) * 86400000.0); // 00:00 UT of the date
        int margin = method.ihtiyat;
        long[] out = new long[COUNT];
        out[FAJR] = toMinute(day, fajr, margin);
        out[SUNRISE] = toMinute(day, sunrise, -margin);
        out[DHUHR] = toMinute(day, dhuhr, method.dhuhrIhtiyat);
        out[ASR] = toMinute(day, asr, margin);
        out[MAGHRIB] = toMinute(day, sunset, margin);
        out[ISHA] = toMinute(day, isha, margin);
        out[IMSAK] = out[FAJR] - 10 * MINUTE;
        return out;
    }

    private static final long MINUTE = 60000L;

    /** UT hours -> epoch millis on a whole minute; margin != 0 adds it and rounds away from the prayer. */
    private static long toMinute(long day, double hours, int margin) {
        long t = day + Math.round(hours * 3600000.0);
        if (margin > 0) return Math.floorDiv(t + margin * MINUTE + MINUTE - 1, MINUTE) * MINUTE;
        if (margin < 0) return Math.floorDiv(t + margin * MINUTE, MINUTE) * MINUTE;
        return Math.floorDiv(t + MINUTE / 2, MINUTE) * MINUTE;
    }

    /** During the refinement passes, keep the previous estimate when the angle is not reached. */
    private static double keep(double v, double previous) {
        return Double.isNaN(v) ? previous : v;
    }

    /** Julian day number at 00:00 UT of a Gregorian date. */
    static double julian(int y, int m, int d) {
        if (m <= 2) {
            y -= 1;
            m += 12;
        }
        double a = Math.floor(y / 100.0);
        double b = 2 - a + Math.floor(a / 4);
        return Math.floor(365.25 * (y + 4716)) + Math.floor(30.6001 * (m + 1)) + d + b - 1524.5;
    }

    /** One day at one place; times are UT hours from 00:00 UT of the date. */
    private static final class Calc {
        final double jd0;
        final double lat;
        final double lng;
        double decl;
        double eqt;

        Calc(double jd0, double lat, double lng) {
            this.jd0 = jd0;
            this.lat = lat;
            this.lng = lng;
        }

        /** Sun's declination (degrees) and the equation of time (hours) at UT hour t. */
        void sun(double t) {
            double n = jd0 + t / 24.0 - 2451545.0;
            double g = fix(357.529 + 0.98560028 * n, 360);
            double q = fix(280.459 + 0.98564736 * n, 360);
            double l = fix(q + 1.915 * dsin(g) + 0.020 * dsin(2 * g), 360);
            double e = 23.439 - 0.00000036 * n;
            double ra = fix(Math.toDegrees(Math.atan2(dcos(e) * dsin(l), dcos(l))) / 15.0, 24);
            decl = Math.toDegrees(Math.asin(dsin(e) * dsin(l)));
            double et = q / 15.0 - ra;
            eqt = et - 24 * Math.rint(et / 24); // within minutes of zero, never a day off
        }

        /** Solar noon (Dhuhr) near estimate t. */
        double noon(double t) {
            sun(t);
            return 12 - eqt - lng / 15.0;
        }

        /** When the sun is `angle` degrees below the horizon, before or after noon; NaN if never. */
        double angleTime(double angle, double t, boolean beforeNoon) {
            sun(t);
            double noon = 12 - eqt - lng / 15.0;
            double cos = (-dsin(angle) - dsin(decl) * dsin(lat)) / (dcos(decl) * dcos(lat));
            if (cos < -1 || cos > 1 || Double.isNaN(cos)) return Double.NaN;
            double h = Math.toDegrees(Math.acos(cos)) / 15.0;
            return beforeNoon ? noon - h : noon + h;
        }

        /** Asr: an object's shadow = factor x its length + its noon shadow. */
        double asrTime(int factor, double t) {
            sun(t);
            double alt = Math.toDegrees(Math.atan(1.0 / (factor + Math.tan(Math.toRadians(Math.abs(lat - decl))))));
            return angleTime(-alt, t, false);
        }
    }

    private static double fix(double v, double range) {
        return v - range * Math.floor(v / range);
    }

    private static double dsin(double deg) {
        return Math.sin(Math.toRadians(deg));
    }

    private static double dcos(double deg) {
        return Math.cos(Math.toRadians(deg));
    }
}
