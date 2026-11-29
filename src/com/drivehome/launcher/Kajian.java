package com.drivehome.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kajian (study circle) schedules from the KajianNow API, for the "Kajian nearby" list.
 *
 * The network is used only when there is a reason, as the API asks: a day's list (nationwide,
 * ~300 entries, ~230 KB) is fetched once; after that only /last_update (37 bytes) is checked, at
 * most every 30 minutes (5 when the list is opened), and the day is fetched again only when it
 * moved. Today's and tomorrow's lists are kept on disk, so they still show without internet.
 *
 * The same kajian is often sent in by several groups; those copies are merged. Times are WIB
 * (Asia/Jakarta), as the API publishes them; "ba'da Maghrib" etc. resolve to the computed prayer
 * time at the kajian's own position. Distances are straight lines from the caller's position.
 *
 * Threading: all state lives on the main thread; the workers only do I/O and parsing.
 */
final class Kajian {
    static final String SOURCE = "KajianNow (kajian.derrylab.com)";
    private static final String API = "https://kajian-api.derrylab.com";
    private static final String TAG = "DriveHomeKajian";
    /** The API's times and dates: Western Indonesia time (fixed UTC+7). */
    static final TimeZone WIB = TimeZone.getTimeZone("Asia/Jakarta");

    private static final long CHECK_MS = 30 * 60000L;
    private static final long CHECK_OPEN_MS = 5 * 60000L;
    private static final long RETRY_MS = 10 * 60000L;
    private static final long MINUTE = 60000L;
    /** Assumed length when a kajian has no end time (as KajianNow's own site). */
    private static final long DEFAULT_LENGTH_MS = 90 * MINUTE;
    private static final int MAX_SCHEDULE_BYTES = 4 << 20;
    private static final int MAX_IMAGE_BYTES = 8 << 20;
    private static final int MAX_TEXT_BYTES = 256 << 10;
    /** Copies of one kajian: same start, within this many km, a word of the speaker's name in common. */
    private static final double SAME_PLACE_KM = 0.3;
    /** ...or this far apart (one place pinned twice), with the same speaker and the same title. */
    private static final double NEAR_PLACE_KM = 3.0;

    // Prayer-relative times: PrayerTimes indices, plus three of our own.
    private static final int JUMAT = 100;
    private static final int DHUHA = 101;
    private static final int SYURUQ = 102;

    interface Listener {
        /** A list was loaded or replaced, or a load started / failed. Main thread. */
        void onKajianChanged();
    }

    interface ImageCallback {
        /** The poster, or null when it can't be loaded. Main thread. */
        void onImage(Bitmap b);
    }

    interface TextCallback {
        /** The source message, or null. Main thread. */
        void onText(String s);
    }

    /** One kajian. Immutable after parsing. */
    static final class Item {
        String id = "";
        String date = "";
        String speaker = "";
        String topic = "";
        String book = "";
        String tags = "";
        String place = "";
        String addr = "";
        String city = "";
        String contact = "";
        String notes = "";
        /** Poster / source message: paths under the API's base URL, or "". */
        String image = "";
        String text = "";
        double lat;
        double lng;
        /** Epoch ms; start 0 = unknown. */
        long start;
        long end;
        /** "13:00", "Ba'da Maghrib", "Dhuha"… */
        String startLabel = "";
        /** "until 14:30", "adhan 17:58", "about 06:20" or "". */
        String startNote = "";
        /** "13:00–14:30", "Ba'da Maghrib (17:58) – Isya'"… for the detail page. */
        String when = "";

        /** What it is about: the topic, else the book, else the tags. */
        String title() {
            if (!topic.isEmpty()) return topic;
            if (!book.isEmpty()) return book;
            return tags.isEmpty() ? "Kajian" : tags;
        }

        /** Who and where: "Ustadz … · Masjid …, City". */
        String who() {
            StringBuilder b = new StringBuilder(speaker);
            String where = place.isEmpty() ? city : (city.isEmpty() || place.contains(city) ? place : place + ", " + city);
            if (!where.isEmpty()) {
                if (b.length() > 0) b.append(" · ");
                b.append(where);
            }
            return b.toString();
        }

        boolean ended(long now) {
            return start != 0 && now > end;
        }

        boolean ongoing(long now) {
            return start != 0 && now >= start && now <= end;
        }

        /** "now", "in 25 min" when it starts within the hour, else "". */
        String status(long now) {
            if (ongoing(now)) return "now";
            if (start > now && start - now <= 60 * MINUTE) return "in " + (start - now + MINUTE - 1) / MINUTE + " min";
            return "";
        }
    }

    /** An item with its distance from the position the list was made for. */
    static final class Near {
        final Item item;
        final double km;

        Near(Item item, double km) {
            this.item = item;
            this.km = km;
        }
    }

    /** What is known about one date. */
    private static final class Day {
        List<Item> items; // null until loaded
        String version = ""; // the API's last_update when the items were fetched
        long checked; // when the version was last confirmed with the server
        long failed; // when the last attempt failed, 0 if it didn't
        boolean busy;
        boolean diskTried;
    }

    private static final class Result {
        List<Item> items;
        String version;
        boolean failed;
    }

    private static Kajian sInstance;

    static synchronized Kajian get(Context c) {
        if (sInstance == null) sInstance = new Kajian(c.getApplicationContext());
        return sInstance;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Schedules. */
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    /** Posters and source messages: never queued behind a slow schedule download. */
    private final ExecutorService media = Executors.newSingleThreadExecutor();
    private final HashMap<String, Day> days = new HashMap<>();
    private final String vid;
    private Listener listener;

    private Kajian(Context app) {
        this.app = app;
        SharedPreferences p = app.getSharedPreferences("kajian", Context.MODE_PRIVATE);
        String v = p.getString("vid", null);
        if (v == null) {
            // Anonymous visitor id, as the API asks (it counts visitors, nothing else).
            v = UUID.randomUUID().toString();
            p.edit().putString("vid", v).apply();
        }
        vid = v;
    }

    void setListener(Listener l) {
        listener = l;
    }

    // ------------------------------------------------------------------------------------------ dates

    /** "yyyy-MM-dd" in WIB, days from today. */
    static String date(int days) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(WIB);
        return f.format(new Date(System.currentTimeMillis() + days * 86400000L)); // WIB has no DST
    }

    /** The date as a Date at 12:00 WIB (for formatting the day name). */
    static Date noon(String date) {
        int[] ymd = ymd(date);
        if (ymd == null) return new Date();
        return new Date(wib(ymd, 12, 0));
    }

    // ------------------------------------------------------------------------------------------ state

    /** The kajian of that date, or null while it isn't loaded. Main thread. */
    List<Item> items(String date) {
        Day d = days.get(date);
        return d == null ? null : d.items;
    }

    boolean busy(String date) {
        Day d = days.get(date);
        return d != null && d.busy;
    }

    /** The last attempt to reach the server failed (no internet?). */
    boolean offline(String date) {
        Day d = days.get(date);
        return d != null && d.failed != 0;
    }

    /** When the server's data last changed ("2026-11-29 13:57:47", WIB), or "". */
    String version(String date) {
        Day d = days.get(date);
        return d == null ? "" : d.version;
    }

    /**
     * Loads a date if needed: from disk first, then the server (only if its data changed since).
     * open = the user is looking at the list (check more often, retry at once).
     */
    void request(final String date, boolean open) {
        Day d = days.get(date);
        if (d == null) {
            d = new Day();
            days.put(date, d);
        }
        if (d.busy) return;
        long now = System.currentTimeMillis();
        if (d.items != null && d.failed == 0) {
            long age = now - d.checked;
            if (age >= 0 && age < (open ? CHECK_OPEN_MS : CHECK_MS)) return;
        }
        long sinceFail = now - d.failed;
        if (!open && d.failed != 0 && sinceFail >= 0 && sinceFail < RETRY_MS) return;
        d.busy = true;
        final boolean tryDisk = !d.diskTried && d.items == null;
        d.diskTried = true;
        final String known = d.items != null ? d.version : null;
        final boolean wasEmpty = d.items == null;
        net.execute(() -> {
            final Result r = load(date, tryDisk, known);
            main.post(() -> apply(date, r, wasEmpty));
        });
        if (wasEmpty) changed(); // "Loading…"
    }

    private void apply(String date, Result r, boolean wasEmpty) {
        Day d = days.get(date);
        if (d == null) {
            d = new Day();
            days.put(date, d);
        }
        d.busy = false;
        boolean wasFailed = d.failed != 0;
        boolean replaced = r.items != null;
        if (replaced) {
            d.items = r.items;
            d.version = r.version;
        }
        long now = System.currentTimeMillis();
        if (r.failed) {
            d.failed = now;
        } else {
            d.failed = 0;
            d.checked = now;
        }
        // Forget days that are over.
        String today = date(0);
        String tomorrow = date(1);
        for (Iterator<String> it = days.keySet().iterator(); it.hasNext(); ) {
            String k = it.next();
            if (!k.equals(today) && !k.equals(tomorrow) && !days.get(k).busy) it.remove();
        }
        if (replaced || wasEmpty || wasFailed != r.failed) changed();
    }

    private void changed() {
        Listener l = listener;
        if (l != null) l.onKajianChanged();
    }

    // ------------------------------------------------------------------------------------------ worker

    private Result load(String date, boolean tryDisk, String known) {
        Result r = new Result();
        String version = known;
        if (tryDisk) {
            String[] cached = readCache(date);
            if (cached != null) {
                try {
                    r.items = parse(cached[1], date);
                    r.version = version = cached[0];
                } catch (JSONException | RuntimeException e) {
                    Log.w(TAG, "cache " + date, e);
                }
            }
        }
        try {
            String latest = lastUpdate();
            if (version == null || !version.equals(latest)) {
                String body = new String(get(API + "/schedule?date=" + date + "&vid=" + vid, MAX_SCHEDULE_BYTES),
                        StandardCharsets.UTF_8);
                List<Item> items = parse(body, date);
                writeCache(date, latest, body);
                r.items = items;
                r.version = latest;
            }
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "load " + date + ": " + e);
            r.failed = true;
        }
        return r;
    }

    private static String lastUpdate() throws IOException, JSONException {
        JSONObject o = new JSONObject(new String(get(API + "/last_update", 4096), StandardCharsets.UTF_8));
        String v = o.optString("last_update", "");
        if (v.isEmpty()) throw new IOException("no last_update");
        return v;
    }

    private File cacheDir() {
        return new File(app.getFilesDir(), "kajian");
    }

    /** {version, body}, or null. */
    private String[] readCache(String date) {
        File f = new File(cacheDir(), date + ".json");
        if (!f.isFile() || f.length() > MAX_SCHEDULE_BYTES + 256) return null;
        try (InputStream in = new FileInputStream(f)) {
            String s = new String(readAll(in, MAX_SCHEDULE_BYTES + 256), StandardCharsets.UTF_8);
            int nl = s.indexOf('\n');
            return nl <= 0 ? null : new String[] {s.substring(0, nl), s.substring(nl + 1)};
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Keeps today's and tomorrow's lists only. */
    private void writeCache(String date, String version, String body) {
        File dir = cacheDir();
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File tmp = new File(dir, date + ".tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write((version + "\n").getBytes(StandardCharsets.UTF_8));
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            File f = new File(dir, date + ".json");
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            String keep1 = date(0) + ".json";
            String keep2 = date(1) + ".json";
            File[] all = dir.listFiles();
            for (int i = 0; all != null && i < all.length; i++) {
                String n = all[i].getName();
                if (!n.equals(keep1) && !n.equals(keep2)) {
                    //noinspection ResultOfMethodCallIgnored
                    all[i].delete();
                }
            }
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "cache write", e);
        }
    }

    private static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "DriveHome");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                return readAll(in, max);
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > max) throw new IOException("response too large");
        }
        return bo.toByteArray();
    }

    // ------------------------------------------------------------------------------------------ posters

    /** A path from the API ("images/….jpg"), checked so it can only name a file under the base URL. */
    private static boolean safePath(String p) {
        return p != null && !p.isEmpty() && p.length() < 300 && !p.contains("..") && p.matches("[A-Za-z0-9_./-]+")
                && !p.startsWith("/");
    }

    /** Loads the poster, decoded at least `width` px wide where the file allows (never more than needed). */
    void image(final String path, final int width, final ImageCallback cb) {
        if (!safePath(path)) {
            cb.onImage(null);
            return;
        }
        media.execute(() -> {
            Bitmap b = null;
            try {
                byte[] data = get(API + "/" + path, MAX_IMAGE_BYTES);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (o.outWidth > 0 && o.outHeight > 0) {
                    int sample = 1;
                    while (o.outWidth / (sample * 2) >= width
                            || (long) (o.outWidth / sample) * (o.outHeight / sample) > 4_000_000L) {
                        sample *= 2;
                    }
                    BitmapFactory.Options d = new BitmapFactory.Options();
                    d.inSampleSize = sample;
                    d.inPreferredConfig = Bitmap.Config.RGB_565;
                    b = BitmapFactory.decodeByteArray(data, 0, data.length, d);
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                Log.w(TAG, "poster: " + e);
            }
            final Bitmap result = b;
            main.post(() -> cb.onImage(result));
        });
    }

    /** Loads the source message (a text file). */
    void text(final String path, final TextCallback cb) {
        if (!safePath(path)) {
            cb.onText(null);
            return;
        }
        media.execute(() -> {
            String s = null;
            try {
                s = new String(get(API + "/" + path, MAX_TEXT_BYTES), StandardCharsets.UTF_8).trim();
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "source text: " + e);
            }
            final String result = s;
            main.post(() -> cb.onText(result));
        });
    }

    // ------------------------------------------------------------------------------------------ distance

    /** Great-circle distance in km. */
    static double km(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * 6371.0 * Math.asin(Math.min(1.0, Math.sqrt(h)));
    }

    /** The kajian of a list that haven't ended by `now`, with their distance, nearest first. */
    static ArrayList<Near> near(List<Item> items, double lat, double lng, long now) {
        ArrayList<Near> out = new ArrayList<>(items == null ? 0 : items.size());
        if (items == null) return out;
        for (Item k : items) {
            if (!k.ended(now)) out.add(new Near(k, km(lat, lng, k.lat, k.lng)));
        }
        Collections.sort(out, (a, b) -> Double.compare(a.km, b.km));
        return out;
    }

    /** By start time (running ones first, unknown times last); ties nearest first. */
    static void sortByTime(List<Near> list) {
        Collections.sort(list, (a, b) -> {
            long sa = a.item.start == 0 ? Long.MAX_VALUE : a.item.start;
            long sb = b.item.start == 0 ? Long.MAX_VALUE : b.item.start;
            if (sa != sb) return sa < sb ? -1 : 1;
            return Double.compare(a.km, b.km);
        });
    }

    /** "800 m", "2.4 km", "38 km". */
    static String distance(double km) {
        if (km < 0.95) return Math.max(100, Math.round(km * 10) * 100) + " m";
        if (km < 9.95) return String.format(Locale.getDefault(), "%.1f km", km);
        return String.format(Locale.getDefault(), "%,d km", Math.round(km));
    }

    // ------------------------------------------------------------------------------------------ parsing

    /** The API's array for one date: items with a position, copies merged. Worker thread. */
    static List<Item> parse(String body, String date) throws JSONException {
        JSONArray a = new JSONArray(body);
        ArrayList<Item> out = new ArrayList<>(a.length());
        ArrayList<HashSet<String>> names = new ArrayList<>(a.length());
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
        hm.setTimeZone(WIB);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            Item k = o == null ? null : item(o, date, hm);
            if (k == null) continue;
            HashSet<String> words = words(k.speaker);
            int dup = -1;
            for (int j = 0; j < out.size() && dup < 0; j++) {
                if (same(out.get(j), names.get(j), k, words)) dup = j;
            }
            if (dup < 0) {
                out.add(k);
                names.add(words);
            } else if (score(k) > score(out.get(dup))) {
                out.set(dup, k); // keep the copy that says the most (a poster first)
                names.set(dup, words);
            }
        }
        return out;
    }

    private static Item item(JSONObject o, String date, SimpleDateFormat hm) {
        double lat = o.optDouble("lat", Double.NaN);
        double lng = o.optDouble("lng", Double.NaN);
        if (Double.isNaN(lat) || Double.isNaN(lng) || Math.abs(lat) > 90 || Math.abs(lng) > 180
                || (lat == 0 && lng == 0)) {
            return null; // can't say how far it is
        }
        Item k = new Item();
        k.lat = lat;
        k.lng = lng;
        k.id = str(o, "id");
        String d = str(o, "date");
        k.date = ymd(d) != null ? d : date;
        k.speaker = str(o, "speaker");
        k.topic = str(o, "topic");
        k.book = str(o, "book");
        k.tags = str(o, "tags");
        k.place = str(o, "loc_name");
        k.addr = str(o, "addr");
        k.city = str(o, "city");
        k.contact = str(o, "contact");
        k.notes = str(o, "notes");
        k.image = str(o, "src_image");
        k.text = str(o, "src_text");
        times(k, str(o, "time_start"), str(o, "time_end"), hm);
        return k;
    }

    /** Trimmed text, whitespace collapsed; "" for missing, null or "undefined". */
    private static String str(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String s = String.valueOf(v).replaceAll("\\s+", " ").trim();
        return s.equalsIgnoreCase("null") || s.equalsIgnoreCase("undefined") ? "" : s;
    }

    // Prayer-relative times: "bada_maghrib", "Ba'da Isya", "bakda subuh", "dhuha", "menjelang_isya"…
    private static final Pattern CLOCK = Pattern.compile("^\\s*(\\d{1,2})\\s*[.:]\\s*(\\d{2})");
    private static final Pattern BADA = Pattern.compile("ba'?da|bakda|ba'?do|ba.da");
    private static final String[][] PRAYER_WORDS = {
            {"subuh", "shubuh", "fajar", "fajr"},
            {"jum'at", "jumat", "jum at", "jumuah", "jumu'ah", "jum'ah", "jumah"},
            {"dzuhur", "dhuhur", "zhuhur", "zuhur", "dzuhr", "zuhr", "dhuhr", "luhur", "lohor", "dohor"},
            {"ashar", "asar", "ashr", "asr"},
            {"maghrib", "magrib"},
            {"isya", "isyak", "isha"},
            {"dhuha", "duha"},
            {"syuruq", "syuruk", "terbit"},
    };
    private static final int[] PRAYER_CODES = {
            PrayerTimes.FAJR, JUMAT, PrayerTimes.DHUHR, PrayerTimes.ASR, PrayerTimes.MAGHRIB, PrayerTimes.ISHA,
            DHUHA, SYURUQ,
    };

    private static int prayerOf(String lower) {
        for (int i = 0; i < PRAYER_WORDS.length; i++) {
            for (String w : PRAYER_WORDS[i]) {
                if (lower.contains(w)) return PRAYER_CODES[i];
            }
        }
        return -1;
    }

    private static String prayerName(int code) {
        switch (code) {
            case PrayerTimes.FAJR: return "Subuh";
            case JUMAT: return "Jum'at";
            case PrayerTimes.DHUHR: return "Dzuhur";
            case PrayerTimes.ASR: return "Ashar";
            case PrayerTimes.MAGHRIB: return "Maghrib";
            case PrayerTimes.ISHA: return "Isya'";
            case DHUHA: return "Dhuha";
            default: return "Syuruq";
        }
    }

    /** The prayer's time at the kajian (computed), else a rough WIB time. */
    private static long prayerTime(Item k, long[] t, int code) {
        if (t != null) {
            switch (code) {
                case JUMAT: return t[PrayerTimes.DHUHR];
                case DHUHA: return t[PrayerTimes.SUNRISE] + 20 * MINUTE;
                case SYURUQ: return t[PrayerTimes.SUNRISE];
                default: return t[code];
            }
        }
        int[] ymd = ymd(k.date);
        if (ymd == null) return 0;
        switch (code) {
            case PrayerTimes.FAJR: return wib(ymd, 4, 45);
            case SYURUQ: return wib(ymd, 5, 45);
            case DHUHA: return wib(ymd, 6, 30);
            case PrayerTimes.ASR: return wib(ymd, 15, 15);
            case PrayerTimes.MAGHRIB: return wib(ymd, 18, 0);
            case PrayerTimes.ISHA: return wib(ymd, 19, 15);
            default: return wib(ymd, 12, 0);
        }
    }

    private static void times(Item k, String rawStart, String rawEnd, SimpleDateFormat hm) {
        int[] ymd = ymd(k.date);
        long[] table = null;
        boolean tableTried = false;

        // Start.
        String s = rawStart.toLowerCase(Locale.ROOT);
        Matcher m = CLOCK.matcher(s);
        int startPrayer = -1;
        if (ymd != null && m.find() && Integer.parseInt(m.group(1)) < 24 && Integer.parseInt(m.group(2)) < 60) {
            k.start = wib(ymd, Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
            k.startLabel = hm.format(new Date(k.start));
        } else if ((startPrayer = prayerOf(s)) >= 0) {
            table = prayers(k, ymd);
            tableTried = true;
            k.start = prayerTime(k, table, startPrayer);
            String name = prayerName(startPrayer);
            boolean bada = BADA.matcher(s).find() && startPrayer != DHUHA && startPrayer != SYURUQ;
            k.startLabel = bada ? "Ba'da " + name : name;
            String at = k.start == 0 ? "" : hm.format(new Date(k.start));
            if (startPrayer == DHUHA || table == null) {
                k.startNote = at.isEmpty() ? "" : "about " + at;
            } else {
                k.startNote = (startPrayer == SYURUQ ? "sunrise " : "adhan ") + at;
            }
        } else {
            k.startLabel = pretty(rawStart);
        }

        // End.
        String e = rawEnd.toLowerCase(Locale.ROOT);
        String endLabel = "";
        long end = 0;
        m = CLOCK.matcher(e);
        int endPrayer;
        if (ymd != null && m.find() && Integer.parseInt(m.group(1)) <= 24 && Integer.parseInt(m.group(2)) < 60) {
            end = wib(ymd, Math.min(23, Integer.parseInt(m.group(1))), Integer.parseInt(m.group(2)));
            endLabel = hm.format(new Date(end));
            if (k.start != 0 && end <= k.start) end += 86400000L; // past midnight
        } else if ((endPrayer = prayerOf(e)) >= 0) {
            if (!tableTried) table = prayers(k, ymd);
            boolean bada = BADA.matcher(e).find();
            end = prayerTime(k, table, endPrayer) + (bada ? 30 * MINUTE : 0);
            endLabel = (bada ? "ba'da " : "") + prayerName(endPrayer);
        }
        if (k.start != 0 && end <= k.start) end = k.start + DEFAULT_LENGTH_MS; // "selesai", none, odd
        k.end = end;
        if (startPrayer < 0 && !endLabel.isEmpty()) k.startNote = "until " + endLabel;

        StringBuilder w = new StringBuilder(k.startLabel.isEmpty() ? "Time not given" : k.startLabel);
        if (startPrayer >= 0 && k.start != 0) w.append(" (").append(hm.format(new Date(k.start))).append(')');
        if (!endLabel.isEmpty()) w.append(" – ").append(endLabel);
        k.when = w.toString();
    }

    private static long[] prayers(Item k, int[] ymd) {
        if (ymd == null) return null;
        try {
            return PrayerTimes.compute(ymd[0], ymd[1], ymd[2], k.lat, k.lng, PrayerTimes.forLocation(k.lat, k.lng), false);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "bada_dzuhur" → "Bada dzuhur"; anything we can't read is shown as sent. */
    private static String pretty(String raw) {
        String s = raw.replace('_', ' ').trim();
        if (s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static int[] ymd(String date) {
        if (date == null || date.length() != 10 || date.charAt(4) != '-' || date.charAt(7) != '-') return null;
        try {
            int y = Integer.parseInt(date.substring(0, 4));
            int mo = Integer.parseInt(date.substring(5, 7));
            int d = Integer.parseInt(date.substring(8, 10));
            if (y < 2000 || mo < 1 || mo > 12 || d < 1 || d > 31) return null;
            return new int[] {y, mo, d};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long wib(int[] ymd, int h, int min) {
        Calendar c = Calendar.getInstance(WIB, Locale.US);
        c.clear();
        c.set(ymd[0], ymd[1] - 1, ymd[2], h, min, 0);
        return c.getTimeInMillis();
    }

    // ------------------------------------------------------------------------------------------ copies

    /** Honorifics and very common name parts: sharing only these doesn't make two speakers one. */
    private static final HashSet<String> NOT_A_NAME = new HashSet<>(java.util.Arrays.asList(
            "ustadz", "ustadzah", "ustazd", "ustaz", "ustazah", "ustd", "ustdz", "ust", "ustadzuna", "syaikh",
            "syekh", "syeikh", "asy", "kak", "drs", "mpd", "msc", "phd", "mag", "shi", "sag", "pdi", "hum",
            "bin", "binti", "ibnu", "ibn", "abu", "abdul", "muhammad", "mohammad", "muhamad", "ahmad", "dan",
            "the", "and"));

    /** Name words: lower case, 3+ letters, no titles, doubled letters collapsed ("Aminuddin" = "Aminudin"). */
    private static HashSet<String> words(String s) {
        HashSet<String> out = new HashSet<>();
        for (String t : s.toLowerCase(Locale.ROOT).split("[^a-z]+")) {
            if (t.length() < 3 || NOT_A_NAME.contains(t) || t.startsWith("hafi") || t.startsWith("hafz")) continue;
            StringBuilder b = new StringBuilder(t.length());
            for (int i = 0; i < t.length(); i++) {
                if (i == 0 || t.charAt(i) != t.charAt(i - 1)) b.append(t.charAt(i));
            }
            out.add(b.toString());
        }
        return out;
    }

    private static boolean same(Item a, HashSet<String> aw, Item b, HashSet<String> bw) {
        if (a.start == 0 || a.start != b.start) {
            if (a.start != 0 || b.start != 0 || !a.startLabel.equalsIgnoreCase(b.startLabel)) return false;
        }
        double d = km(a.lat, a.lng, b.lat, b.lng);
        if (d > NEAR_PLACE_KM) return false;
        if (d <= SAME_PLACE_KM) {
            if (aw.isEmpty() || bw.isEmpty()) return common(words(a.title()), words(b.title())) > 0;
            return common(aw, bw) > 0;
        }
        if (common(aw, bw) == 0) return false;
        HashSet<String> ta = words(a.title());
        HashSet<String> tb = words(b.title());
        return !ta.isEmpty() && !tb.isEmpty() && common(ta, tb) * 2 >= Math.min(ta.size(), tb.size());
    }

    private static int common(HashSet<String> a, HashSet<String> b) {
        int n = 0;
        for (String w : a) {
            if (b.contains(w)) n++;
        }
        return n;
    }

    private static int score(Item k) {
        return (k.image.isEmpty() ? 0 : 4) + (k.contact.isEmpty() ? 0 : 2) + (k.book.isEmpty() ? 0 : 1)
                + (k.addr.isEmpty() ? 0 : 1);
    }
}
