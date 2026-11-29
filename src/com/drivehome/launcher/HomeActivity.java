package com.drivehome.launcher;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * The home screen ("Cockpit"). Entire UI is built in code. Left: the speed gauge. Right: time/date over
 * the now-playing card. Bottom: a dock of 8 pinned apps + "All apps". The app drawer is an in-activity
 * overlay; menus and pickers are {@link Sheet} dialogs.
 */
public class HomeActivity extends Activity
        implements AppRepository.Listener, DrawerView.Host, MediaCard.Host, Updater.Listener, KajianCard.Host {
    private static final String TAG = "DriveHome";
    private static final String PREFS = "drivehome";
    /** Slot assignments: "tile_<index>" = flattened component (same storage as the old tile grid). */
    private static final String KEY_TILE = "tile_";
    /** True = speed gauge on the right edge (driver sits on the right). */
    private static final String KEY_GAUGE_RIGHT = "gauge_right";
    private static final int REQUEST_PRAYER_SOUND = 41;
    private static final String KEY_KAJIAN_HIDDEN = "kajian_hidden";
    /** Home panel: today's kajian within this distance (straight line) come first, soonest first. */
    private static final double KAJIAN_NEARBY_KM = 15;
    /** "Soonest" order: only this close (a kajian on the other side of the country isn't soon). */
    private static final double KAJIAN_SOON_KM = 30;
    private static final int KAJIAN_MAX_ROWS = 60;
    private static final int APP_SLOTS = 8;
    private static final long SPEED_STALE_MS = 5000L;

    private static final String ORIGINAL_LAUNCHER_PKG = "com.dofun.variety";
    private static final ComponentName ORIGINAL_LAUNCHER =
            new ComponentName(ORIGINAL_LAUNCHER_PKG, "com.dofun.overseasvariety.Launcher");

    /** Never used as default/backfill slots (still assignable by hand if installed). */
    private static final String[] NEVER_DEFAULT = {
        ORIGINAL_LAUNCHER_PKG,
        "com.waze",
        "com.google.android.googlequicksearchbox",
        "com.google.android.projection.gearhead",
    };

    /** Tried first when a default package is missing, before plain alphabetical backfill. */
    private static final String[] PREFERRED_BACKFILL = {
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "com.android.chrome",
        "com.android.settings",
    };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AppCellView[] tiles = new AppCellView[APP_SLOTS];
    private final AppEntry[] tileEntries = new AppEntry[APP_SLOTS];
    /** True where the slot shows an app the user put there (not the slot's default). */
    private final boolean[] tilePinned = new boolean[APP_SLOTS];

    private AppRepository repo;
    private AppRepository.Snapshot snapshot;
    private SharedPreferences prefs;

    private HomeLayout home;
    private TileGrid dock;
    private SpeedGauge gauge;
    private ClockView clockView;
    private PrayerStrip prayerStrip;
    private Prayers prayers;
    private TextView updateChip;
    private KajianCard kajianCard;
    private MediaCard mediaCard;
    private DrawerView drawer;
    private Dialog dialog;

    private int layoutMode = -1; // 0 = landscape, 1 = portrait
    private boolean timeReceiverRegistered;
    private boolean resumed;
    private boolean locationActive;
    private boolean closeDrawerWhenHidden;
    private LocationManager locationManager;
    /** Latest GPS fix (kajian distances), or null. */
    private Location lastFix;
    /** The kajian list last shown: its date and order; on screen while dialog == kajianDialog. */
    private String kajianDate;
    private boolean kajianByTime;
    private Dialog kajianDialog;
    private final Kajian.Listener kajianListener = this::onKajianChanged;

    private final BroadcastReceiver timeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateClock();
        }
    };

    private final Runnable speedStale = () -> setSpeed(SpeedGauge.UNKNOWN);

    @SuppressWarnings("deprecation")
    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            onLocation(location);
        }

        // All four methods are abstract on API 29 and must be implemented.
        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
        }

        @Override
        public void onProviderEnabled(String provider) {
        }

        @Override
        public void onProviderDisabled(String provider) {
            handler.removeCallbacks(speedStale);
            setSpeed(SpeedGauge.UNKNOWN);
        }
    };

    /** The app's preferences (also read by PrayerAlarm / PrayerSound, outside this activity). */
    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    // ------------------------------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = prefs(this);
        prayers = new Prayers(prefs);
        migrateOldTiles();
        setContentView(buildUi());
        applyLayoutMode(getResources().getConfiguration());
        updateClock();

        repo = AppRepository.get(this);
        repo.addListener(this);
        repo.setPriorityPackages(priorityPackages());
        AppRepository.Snapshot s = repo.snapshot();
        if (s != null) onAppsChanged(s);
        repo.ensureLoaded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (closeDrawerWhenHidden) closeDrawer();
        registerTimeReceiver();
        resumed = true;
        Kajian.get(this).setListener(kajianListener);
        updateClock();
        startLocation();
        PrayerAlarm.schedule(this, prayers); // also after an update, a reboot or a missed alarm
        if (kajianHidden()) mediaCard.start(); // else the kajian panel has its place
        Updater updater = Updater.get(this);
        updater.setListener(this);
        syncUpdateChip();
        updater.maybeCheck();
    }

    @Override
    protected void onPause() {
        unregisterTimeReceiver();
        stopLocation();
        resumed = false;
        mediaCard.stop();
        Updater.get(this).setListener(null);
        Kajian.get(this).setListener(null);
        super.onPause();
    }

    // ------------------------------------------------------------------------------------------ self-update

    @Override
    public void onUpdateReady(int versionCode) {
        syncUpdateChip();
    }

    /** Chip visible only while a verified, newer APK is actually on disk. */
    private void syncUpdateChip() {
        if (updateChip == null) return;
        Updater u = Updater.get(this);
        int ready = u.readyVersion();
        if (ready > u.currentVersion()) {
            Ui.setText(updateChip, "Install update v" + ready);
            updateChip.setVisibility(View.VISIBLE);
        } else {
            updateChip.setVisibility(View.GONE);
        }
    }

    @Override
    public void onCheckResult(String message) {
        toast(message);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // An app was launched from the drawer: close it now that we are hidden (no visible flash).
        if (closeDrawerWhenHidden) closeDrawer();
    }

    @Override
    protected void onDestroy() {
        if (repo != null) repo.removeListener(this);
        dismissDialog();
        unregisterTimeReceiver();
        stopLocation();
        if (mediaCard != null) mediaCard.stop();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // HOME pressed: back to the plain home screen.
        dismissDialog();
        closeDrawer();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (isDrawerOpen()) closeDrawer();
        // Otherwise do nothing: a home screen has nowhere to go back to.
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyLayoutMode(newConfig);
        updateClock();
    }

    // ------------------------------------------------------------------------------------------ UI

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setFitsSystemWindows(true);

        // Information: bare on the window background. Long-press either = system menu.
        View.OnLongClickListener systemMenu = v -> {
            showSystemMenu();
            return true;
        };
        gauge = new SpeedGauge(this);
        gauge.setOnLongClickListener(systemMenu);
        clockView = new ClockView(this);
        clockView.setOnLongClickListener(systemMenu);

        // Today's prayer times from the GPS position, computed offline. Tap = full schedule + method.
        prayerStrip = new PrayerStrip(this);
        prayerStrip.setOnClickListener(v -> {
            if (PrayerSound.playing) {
                PrayerSound.stop(this); // the adhan is on: one big target to silence it
            } else {
                showPrayerSheet();
            }
        });
        prayerStrip.setVisibility(prayers.hidden() ? View.GONE : View.VISIBLE);

        // Shown only when Updater has a newer, verified APK downloaded. Tap -> Android's install prompt.
        updateChip = Ui.text(this, dp(Ui.T_BODY), Ui.WHITE, Ui.medium());
        updateChip.setGravity(Gravity.CENTER);
        updateChip.setBackground(Ui.pressable(Ui.ACCENT, Ui.ACCENT_PRESSED, dp(Ui.TOUCH / 2f)));
        updateChip.setPadding(dp(28), 0, dp(28), 0);
        updateChip.setVisibility(View.GONE);
        updateChip.setOnClickListener(v -> {
            // Hide immediately: a double tap must not create two install sessions.
            // onResume re-syncs it if the install was cancelled or failed.
            v.setVisibility(View.GONE);
            toast("Installing update…");
            Updater.get(this).install();
        });

        // The big card under the prayer times: kajian near here (KajianNow, fetched when there is
        // internet), or the media card when kajian are hidden. syncKajian picks.
        mediaCard = new MediaCard(this, this);
        mediaCard.setVisibility(View.GONE);
        kajianCard = new KajianCard(this, this);
        FrameLayout panel = new FrameLayout(this);
        panel.addView(mediaCard, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panel.addView(kajianCard, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Dock: one card holding the pinned apps; each cell shows its own pressed plate.
        dock = new TileGrid(this, 0);
        dock.setBackground(Ui.card(this));
        for (int i = 0; i < APP_SLOTS; i++) {
            AppCellView tile = newSlotCell(Ui.CARD_PRESSED);
            final int index = i;
            tile.setOnClickListener(v -> onTileClick(index));
            tile.setOnLongClickListener(v -> {
                showTileMenu(index);
                return true;
            });
            tiles[i] = tile;
            dock.addView(tile);
        }

        AppCellView allApps = new AppCellView(this, dp(64), dp(Ui.T_LABEL), Ui.medium(), false);
        allApps.setAllApps("All apps");
        allApps.setBackground(Ui.pressableCard(this));
        allApps.setOnClickListener(v -> openDrawer());

        home = new HomeLayout(this, gauge, clockView, prayerStrip, updateChip, panel, dock, allApps);
        home.setGaugeRight(prefs.getBoolean(KEY_GAUGE_RIGHT, false));
        root.addView(home, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        drawer = new DrawerView(this, this);
        drawer.setVisibility(View.GONE);
        root.addView(drawer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    /** A dock-style cell (64dp icon + label) whose pressed plate sits 6dp inside the cell. */
    private AppCellView newSlotCell(int pressedColor) {
        AppCellView cell = new AppCellView(this, dp(64), dp(Ui.T_LABEL), Ui.medium(), false);
        cell.setBackground(Ui.pressablePlate(pressedColor, dp(Ui.RADIUS - 6), dp(6)));
        return cell;
    }

    /** Landscape (normal): gauge | clock + media over an 8x1 dock. Portrait fallback: stacked, 4x2 dock. */
    private void applyLayoutMode(Configuration c) {
        boolean landscape = c == null || c.screenWidthDp == 0 || c.screenHeightDp == 0
                || c.screenWidthDp >= c.screenHeightDp;
        int mode = landscape ? 0 : 1;
        if (mode == layoutMode) return;
        layoutMode = mode;
        home.setPortrait(!landscape);
        if (landscape) {
            dock.setGrid(APP_SLOTS, 1);
            drawer.setColumns(8);
        } else {
            dock.setGrid(APP_SLOTS / 2, 2);
            drawer.setColumns(5);
        }
    }

    // ------------------------------------------------------------------------------------------ clock

    private void registerTimeReceiver() {
        if (timeReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_TIME_TICK);
            f.addAction(Intent.ACTION_TIME_CHANGED);
            f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            f.addAction(Intent.ACTION_DATE_CHANGED);
            registerReceiver(timeReceiver, f);
            timeReceiverRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "time receiver", e);
        }
    }

    private void unregisterTimeReceiver() {
        if (!timeReceiverRegistered) return;
        timeReceiverRegistered = false;
        try {
            unregisterReceiver(timeReceiver);
        } catch (RuntimeException ignored) {
        }
    }

    private void updateClock() {
        if (clockView == null) return;
        try {
            Date now = new Date();
            Locale loc = Locale.getDefault();
            boolean is24 = DateFormat.is24HourFormat(this);
            clockView.set(new SimpleDateFormat(is24 ? "HH:mm" : "h:mm", loc).format(now),
                    new SimpleDateFormat("EEEE", loc).format(now),
                    new SimpleDateFormat("d MMMM", loc).format(now));
        } catch (RuntimeException e) {
            Log.w(TAG, "clock", e);
        }
        updatePrayers(); // once a minute, and on time / time-zone / date changes
        syncKajian();
    }

    private java.text.DateFormat timeFormat() {
        return new SimpleDateFormat(DateFormat.is24HourFormat(this) ? "HH:mm" : "h:mm", Locale.getDefault());
    }

    // ------------------------------------------------------------------------------------------ prayer times

    private void updatePrayers() {
        if (prayerStrip == null || prayerStrip.getVisibility() == View.GONE) return;
        try {
            if (!prayers.hasPosition()) {
                prayerStrip.setMessage(hasFineLocation()
                        ? "Prayer times: waiting for the first GPS fix…"
                        : "Prayer times need location access");
                return;
            }
            Prayers.Now n = prayers.at(System.currentTimeMillis());
            if (n == null) {
                prayerStrip.setMessage("Prayer times can't be computed at this latitude today");
                return;
            }
            Locale loc = Locale.getDefault();
            String[] all = Prayers.names(loc);
            java.text.DateFormat f = timeFormat();
            String[] names = new String[PrayerStrip.CELLS];
            String[] times = new String[PrayerStrip.CELLS];
            for (int i = 0; i < PrayerStrip.CELLS; i++) {
                int k = PrayerTimes.PRAYERS[i];
                names[i] = all[k];
                times[i] = f.format(new Date(n.times[k]));
            }
            prayerStrip.setSchedule(names, times, Prayers.noteTemplate(loc));
            prayerStrip.setState(n.highlight, Prayers.note(n, loc), n.firstUpcoming);
        } catch (RuntimeException e) {
            Log.w(TAG, "prayers", e);
        }
    }

    /** First run with no saved position: start from the newest last-known fix, if any. */
    private void seedPrayerPosition(LocationManager lm) {
        if (prayers.hasPosition() || lm == null) return;
        Location best = null;
        for (String p : new String[] {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER}) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            } catch (RuntimeException ignored) {
                // provider missing or not allowed
            }
        }
        if (prayers.seed(best)) prayerSettingsChanged();
    }

    /** Tap on the strip: the whole day (or tomorrow, after Isha), the method and the Asr rule. */
    private void showPrayerSheet() {
        if (!prayers.hasPosition()) {
            toast(hasFineLocation() ? "Waiting for the first GPS fix" : "Allow location access for prayer times");
            return;
        }
        Locale loc = Locale.getDefault();
        boolean malay = Prayers.malayWorld(loc);
        long now = System.currentTimeMillis();
        Prayers.Now n = prayers.at(now);
        ArrayList<Sheet.Row> rows = new ArrayList<>(12);
        String subtitle;
        if (n != null) {
            String[] all = Prayers.names(loc);
            java.text.DateFormat f = timeFormat();
            int highlighted = PrayerTimes.PRAYERS[n.highlight];
            for (int k = malay ? PrayerTimes.IMSAK : PrayerTimes.FAJR; k <= PrayerTimes.ISHA; k++) {
                // Information rows: the time is what matters (bright); not tappable.
                Sheet.Row r = new Sheet.Row(all[k], null);
                r.note = f.format(new Date(n.times[k]));
                r.enabled = false;
                r.color = k == highlighted ? Ui.ACCENT : Ui.TEXT2;
                r.noteColor = k == highlighted ? Ui.ACCENT : Ui.TEXT;
                rows.add(r);
            }
            if (rows.size() % 2 == 1) {
                Sheet.Row blank = new Sheet.Row("", null); // keeps the settings rows on one line
                blank.enabled = false;
                rows.add(blank);
            }
            String day = malay ? (n.tomorrow ? "Besok" : "Hari ini") : (n.tomorrow ? "Tomorrow" : "Today");
            subtitle = day + ", " + new SimpleDateFormat("EEEE d MMMM", loc).format(new Date(n.times[PrayerTimes.FAJR]));
        } else {
            subtitle = "Can't be computed at this latitude today";
        }
        subtitle += " · " + String.format(Locale.US, "%.4f, %.4f", prayers.lat(), prayers.lng());
        long fix = prayers.lastFix();
        subtitle += fix > 0 && now - fix < 120000L ? " · GPS now" : " · saved position";

        PrayerTimes.Method m = prayers.method();
        boolean auto = Prayers.AUTO.equals(prayers.methodChoice());
        Sheet.Row method = new Sheet.Row("Method", this::showPrayerMethods);
        method.note = auto ? "Auto · " + m.name : m.name;
        method.noteColor = Ui.ACCENT; // settings: the current choice in accent = tap to change
        rows.add(method);
        final boolean hanafi = prayers.hanafi();
        Sheet.Row asr = new Sheet.Row("Asr rule", () -> {
            prayers.setHanafi(!hanafi);
            prayerSettingsChanged();
            showPrayerSheet();
        });
        asr.note = hanafi ? "Hanafi" : "Standard (Shafi'i)";
        asr.noteColor = Ui.ACCENT;
        rows.add(asr);

        String mode = prayers.alertMode(PrayerSound.file(this).isFile());
        Sheet.Row alert = new Sheet.Row("Alert", this::showPrayerAlerts);
        alert.note = alertLabel(mode);
        alert.noteColor = Ui.ACCENT;
        rows.add(alert);
        Sheet.Row test;
        if (PrayerSound.playing) {
            test = new Sheet.Row("Stop sound", () -> PrayerSound.stop(this));
        } else {
            boolean audible = Prayers.ALERT_CHIME.equals(mode) || Prayers.ALERT_FILE.equals(mode);
            test = new Sheet.Row("Test sound", () -> PrayerSound.play(this, -1, 0L, true));
            test.note = audible ? "Play now" : "No sound chosen";
            test.enabled = audible;
            if (!audible) test.color = Ui.TEXT2;
        }
        rows.add(test);

        GridView grid = Sheet.rows(this, rows, 2, this::pick);
        showDialog(Sheet.create(this, null, Prayers.title(loc), subtitle, grid, listHeight(rows.size(), 2, 0)),
                dp(960));
    }

    private void showPrayerMethods() {
        String choice = prayers.methodChoice();
        ArrayList<Sheet.Row> rows = new ArrayList<>(PrayerTimes.METHODS.length + 1);
        String auto = prayers.hasPosition()
                ? PrayerTimes.forLocation(prayers.lat(), prayers.lng()).name : "by location";
        Sheet.Row a = new Sheet.Row("Automatic · " + auto, () -> setPrayerMethod(Prayers.AUTO));
        if (Prayers.AUTO.equals(choice)) {
            a.check = true;
            a.color = Ui.ACCENT;
        } else {
            a.note = "by location";
        }
        rows.add(a);
        for (final PrayerTimes.Method m : PrayerTimes.METHODS) {
            Sheet.Row r = new Sheet.Row(m.name, () -> setPrayerMethod(m.id));
            if (m.id.equals(choice)) {
                r.check = true;
                r.color = Ui.ACCENT;
            } else {
                r.note = m.detail();
            }
            rows.add(r);
        }
        GridView list = Sheet.rows(this, rows, 1, this::pick);
        showDialog(Sheet.create(this, null, "Calculation method", "Use the one your local mosque follows",
                list, listHeight(rows.size(), 1, 0)), dp(960));
    }

    private void setPrayerMethod(String id) {
        prayers.setMethodChoice(id);
        prayerSettingsChanged();
        showPrayerSheet();
    }

    /** New position, method or Asr rule: redraw the strip and move the next alert. */
    private void prayerSettingsChanged() {
        updatePrayers();
        PrayerAlarm.schedule(this, prayers);
    }

    private String alertLabel(String mode) {
        if (Prayers.ALERT_FILE.equals(mode)) return shortName(prayers.soundName());
        if (Prayers.ALERT_SILENT.equals(mode)) return "Notification only";
        if (Prayers.ALERT_OFF.equals(mode)) return "Off";
        return "Chime";
    }

    private static String shortName(String name) {
        if (name == null || name.isEmpty()) return "Audio file";
        return name.length() <= 26 ? name : name.substring(0, 25) + "\u2026";
    }

    /** What plays at the start of each prayer. */
    private void showPrayerAlerts() {
        boolean hasFile = PrayerSound.file(this).isFile();
        String mode = prayers.alertMode(hasFile);
        ArrayList<Sheet.Row> rows = new ArrayList<>(5);
        rows.add(alertRow("Chime", "Built in, 3 seconds", Prayers.ALERT_CHIME, mode));
        if (hasFile) {
            rows.add(alertRow(shortName(prayers.soundName()), "Your audio file", Prayers.ALERT_FILE, mode));
            Sheet.Row other = new Sheet.Row("Choose another audio file\u2026", this::pickPrayerSound);
            other.note = "MP3, M4A, OGG, WAV";
            rows.add(other);
        } else {
            Sheet.Row choose = new Sheet.Row("Adhan or other audio file\u2026", this::pickPrayerSound);
            choose.note = "USB, SD card or Downloads";
            rows.add(choose);
        }
        rows.add(alertRow("Notification only", "No sound", Prayers.ALERT_SILENT, mode));
        rows.add(alertRow("Off", "No alerts", Prayers.ALERT_OFF, mode));
        GridView list = Sheet.rows(this, rows, 1, this::pick);
        showDialog(Sheet.create(this, null, "Alert at prayer time",
                "Plays at the media volume. Tap the alert or the prayer strip to stop it.",
                list, listHeight(rows.size(), 1, 0)), dp(960));
    }

    private Sheet.Row alertRow(String label, String note, final String value, String mode) {
        Sheet.Row r = new Sheet.Row(label, () -> {
            prayers.setAlertMode(value);
            PrayerAlarm.schedule(this, prayers);
            showPrayerSheet();
        });
        if (value.equals(mode)) {
            r.check = true;
            r.color = Ui.ACCENT;
        } else {
            r.note = note;
        }
        return r;
    }

    /** The system file picker (Android's own, else any app that offers audio). */
    private void pickPrayerSound() {
        Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*");
        Intent get = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*");
        for (Intent i : new Intent[] {open, get}) {
            try {
                startActivityForResult(i, REQUEST_PRAYER_SOUND);
                return;
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "picker " + i.getAction(), e);
            }
        }
        toast("No file picker on this unit");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PRAYER_SOUND) return;
        final Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) return;
        final Context app = getApplicationContext();
        toast("Copying the audio file\u2026");
        new Thread(() -> {
            final String name = PrayerSound.importFile(app, uri); // copy + check it plays
            handler.post(() -> {
                if (name == null) {
                    toast("Can't play that file \u2014 try an MP3");
                    return;
                }
                prayers.setSoundName(name);
                prayers.setAlertMode(Prayers.ALERT_FILE);
                PrayerAlarm.schedule(this, prayers);
                toast("Prayer alert: " + name);
                if (!isFinishing() && !isDestroyed()) showPrayerSheet();
            });
        }, "prayer-sound-import").start();
    }

    // ------------------------------------------------------------------------------------------ kajian

    private boolean kajianHidden() {
        return prefs.getBoolean(KEY_KAJIAN_HIDDEN, false);
    }

    /** {lat, lng} to measure from: the live GPS fix, else the saved prayer-time position; null if none. */
    private double[] kajianOrigin() {
        Location l = lastFix;
        if (l != null && SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos() < 5 * 60 * 1_000_000_000L) {
            return new double[] {l.getLatitude(), l.getLongitude()};
        }
        return prayers.hasPosition() ? new double[] {prayers.lat(), prayers.lng()} : null;
    }

    /** Today's kajian within KAJIAN_NEARBY_KM that haven't ended; -1 while that isn't known. */
    private int kajianNearby() {
        double[] o = kajianOrigin();
        List<Kajian.Item> items = Kajian.get(this).items(Kajian.date(0));
        if (o == null || items == null) return -1;
        long now = System.currentTimeMillis();
        int n = 0;
        for (Kajian.Item k : items) {
            if (!k.ended(now) && Kajian.km(o[0], o[1], k.lat, k.lng) <= KAJIAN_NEARBY_KM) n++;
        }
        return n;
    }

    /**
     * Each minute and on new data: fetch if due (returns at once when not), then the home panel:
     * the next two kajian within KAJIAN_NEARBY_KM (soonest first), else the two nearest. With kajian
     * hidden, the media card has the space back (and only then listens to media sessions).
     */
    private void syncKajian() {
        if (kajianCard == null) return;
        boolean hidden = kajianHidden();
        kajianCard.setVisibility(hidden ? View.GONE : View.VISIBLE);
        mediaCard.setVisibility(hidden ? View.VISIBLE : View.GONE);
        if (!hidden) {
            mediaCard.stop();
        } else if (resumed) {
            mediaCard.start();
        }
        if (hidden) return;

        Kajian kj = Kajian.get(this);
        String today = Kajian.date(0);
        kj.request(today, false);
        double[] o = kajianOrigin();
        List<Kajian.Item> items = kj.items(today);
        if (o == null) {
            kajianCard.showMessage(hasFineLocation() ? "Kajian near you: waiting for the first GPS fix\u2026"
                    : "Kajian near you needs location access", null);
            return;
        }
        if (items == null) {
            kajianCard.showMessage(kj.offline(today) ? "Kajian near you needs the internet once a day. Tap to try again."
                    : "Loading kajian near you\u2026", null);
            return;
        }
        long now = System.currentTimeMillis();
        ArrayList<Kajian.Near> all = Kajian.near(items, o[0], o[1], now);
        ArrayList<Kajian.Near> close = new ArrayList<>();
        for (Kajian.Near n : all) {
            if (n.km <= KAJIAN_NEARBY_KM) close.add(n);
        }
        String km = Math.round(KAJIAN_NEARBY_KM) + " km";
        if (!close.isEmpty()) {
            Kajian.sortByTime(close);
            kajianCard.show(close, now, true, close.size() + " today within " + km);
        } else if (!all.isEmpty()) {
            kajianCard.show(all, now, true, "none within " + km + " today");
        } else {
            kajianCard.showMessage("No more kajian today", "tomorrow and more");
        }
    }

    @Override
    public void onKajianPick(Kajian.Near n) {
        kajianDate = null; // "List" from the details opens today's list
        showKajianDetail(n);
    }

    @Override
    public void onKajianAll() {
        showKajian(Kajian.date(0), false, true);
    }

    private void onKajianChanged() {
        syncKajian();
        // The list is open: show what changed (loaded, offline). Never requests again from here,
        // so a failure can't turn into a retry loop.
        if (kajianDialog != null && kajianDialog == dialog && kajianDate != null) {
            showKajian(kajianDate, kajianByTime, false);
        }
    }

    private static String dayName(String date) {
        SimpleDateFormat f = new SimpleDateFormat("EEEE d MMMM", Locale.getDefault());
        f.setTimeZone(Kajian.WIB);
        return f.format(Kajian.noon(date));
    }

    /**
     * The list: today's (still to come or running) or tomorrow's kajian, nearest first or soonest
     * first (within KAJIAN_SOON_KM). load = check the server if due.
     */
    private void showKajian(final String date, final boolean byTime, boolean load) {
        Kajian kj = Kajian.get(this);
        if (load) kj.request(date, true);
        boolean isToday = date.equals(Kajian.date(0));
        long now = System.currentTimeMillis();
        double[] o = kajianOrigin();
        List<Kajian.Item> items = kj.items(date);
        String message = null;
        boolean retry = false;
        ArrayList<Kajian.Near> list = null;
        if (o == null) {
            message = hasFineLocation() ? "Waiting for the first GPS fix\u2026" : "Kajian nearby needs location access";
        } else if (items == null) {
            retry = kj.offline(date) && !kj.busy(date);
            message = retry ? "Can't reach KajianNow \u2014 no internet? Tap to try again." : "Loading kajian\u2026";
        } else {
            list = Kajian.near(items, o[0], o[1], isToday ? now : 0L);
            if (byTime) {
                for (int i = list.size() - 1; i >= 0; i--) {
                    if (list.get(i).km > KAJIAN_SOON_KM) list.remove(i);
                }
                Kajian.sortByTime(list);
            }
            while (list.size() > KAJIAN_MAX_ROWS) list.remove(list.size() - 1);
            if (list.isEmpty()) {
                String km = Math.round(KAJIAN_SOON_KM) + " km";
                message = byTime ? "No kajian within " + km + (isToday ? " for the rest of today" : " tomorrow")
                        : isToday ? "No more kajian today" : "No kajian listed for tomorrow yet";
            }
        }

        View content;
        if (message != null) {
            TextView t = Ui.text(this, dp(Ui.T_BODY), retry ? Ui.TEXT : Ui.TEXT2, Ui.regular());
            t.setGravity(Gravity.CENTER);
            t.setText(message);
            if (retry) {
                t.setBackground(Ui.pressable(0, Ui.BUTTON_PRESSED, dp(Ui.RADIUS_SMALL)));
                t.setOnClickListener(v -> showKajian(date, byTime, true));
            }
            content = t;
        } else {
            content = kajianList(list, now, isToday);
        }
        // Always the full height: switching day or order never moves the buttons under the finger.
        int height = listHeight(1000, 1, 0, dp(KajianRowView.HEIGHT));

        // Day and order: in the header, so the list gets the whole height.
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        final String today = Kajian.date(0);
        final String tomorrow = Kajian.date(1);
        bar.addView(segment("Today", date.equals(today), () -> showKajian(today, byTime, true)));
        bar.addView(segment("Tomorrow", date.equals(tomorrow), () -> showKajian(tomorrow, byTime, true)));
        View space = new View(this);
        bar.addView(space, new LinearLayout.LayoutParams(dp(16), 1));
        bar.addView(segment("Nearest", !byTime, () -> showKajian(date, false, false)));
        bar.addView(segment("Soonest", byTime, () -> showKajian(date, true, false)));

        String subtitle = dayName(date);
        if (items != null && kj.offline(date)) subtitle += " \u00b7 offline, saved list";
        Dialog d = Sheet.create(this, null, "Kajian near you", subtitle, bar, content, height);
        showDialog(d, dp(1200));
        kajianDate = date;
        kajianByTime = byTime;
        kajianDialog = d;
    }

    private GridView kajianList(final List<Kajian.Near> list, final long now, final boolean live) {
        final int rowH = dp(KajianRowView.HEIGHT);
        GridView grid = Sheet.grid(this, 1);
        grid.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return list.size() + 1; // + where the data comes from
            }

            @Override
            public Object getItem(int position) {
                return position < list.size() ? list.get(position) : null;
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public int getViewTypeCount() {
                return 2;
            }

            @Override
            public int getItemViewType(int position) {
                return position < list.size() ? 0 : 1;
            }

            @Override
            public boolean areAllItemsEnabled() {
                return false;
            }

            @Override
            public boolean isEnabled(int position) {
                return position < list.size();
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (position >= list.size()) {
                    return convertView instanceof TextView ? convertView : kajianFooter();
                }
                KajianRowView v;
                if (convertView instanceof KajianRowView) {
                    v = (KajianRowView) convertView;
                } else {
                    v = new KajianRowView(parent.getContext());
                    v.setLayoutParams(new AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, rowH));
                }
                Kajian.Near n = list.get(position);
                v.bind(n, live ? n.item.status(now) : "", live && n.item.ongoing(now));
                return v;
            }
        });
        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < list.size()) showKajianDetail(list.get(position));
        });
        return grid;
    }

    private TextView kajianFooter() {
        TextView t = Ui.text(this, dp(Ui.T_BODY), Ui.TEXT2, Ui.regular());
        t.setSingleLine(false);
        t.setMaxLines(3);
        t.setLineSpacing(dp(4), 1f);
        t.setPadding(dp(20), dp(14), dp(20), dp(14));
        t.setText("Data: " + Kajian.SOURCE + ", sent in by the community and read from posters by a program: "
                + "check with the organiser before you go. Distances are in a straight line.");
        t.setLayoutParams(new AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return t;
    }

    /** One kajian: everything known about it, with Navigate (Google Maps) and the poster. */
    private void showKajianDetail(final Kajian.Near n) {
        final Kajian.Item k = n.item;
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(16), 0, dp(16), dp(16));
        kajianField(fields, "When", k.when);
        kajianField(fields, "Speaker", k.speaker);
        kajianField(fields, "Topic", k.topic);
        kajianField(fields, "Book", k.book);
        kajianField(fields, "Place", k.place);
        String addr = k.addr;
        if (!k.city.isEmpty() && !addr.toLowerCase(Locale.ROOT).contains(k.city.toLowerCase(Locale.ROOT))) {
            addr = addr.isEmpty() ? k.city : addr + ", " + k.city;
        }
        kajianField(fields, "Address", addr);
        kajianField(fields, "Contact", k.contact);
        kajianField(fields, "Notes", k.notes);
        kajianField(fields, "Tags", k.tags);
        TextView caution = multiline(Ui.TEXT2);
        caution.setText("Read from a poster by a program: check the time and place with the organiser before you go. "
                + "Data: " + Kajian.SOURCE + ".");
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(24);
        fields.addView(caution, clp);
        ScrollView scroll = scroller();
        scroll.addView(fields);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final String listDate = kajianDate != null ? kajianDate : Kajian.date(0);
        buttons.addView(sheetButton("List", false, () -> showKajian(listDate, kajianByTime, false)));
        if (!k.image.isEmpty() || !k.text.isEmpty()) {
            buttons.addView(sheetButton(k.image.isEmpty() ? "Message" : "Poster", false, () -> showKajianSource(n)));
        }
        buttons.addView(sheetButton("Navigate", true, () -> {
            dismissDialog();
            navigateTo(k);
        }));
        String subtitle = Kajian.distance(n.km) + " away \u00b7 " + dayName(k.date);
        showDialog(Sheet.create(this, null, k.title(), subtitle, buttons, scroll, sheetBodyMax()), dp(1200));
    }

    private void kajianField(LinearLayout parent, String label, String value) {
        if (value == null || value.isEmpty()) return;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView l = Ui.text(this, dp(Ui.T_BODY), Ui.TEXT2, Ui.regular());
        l.setText(label);
        row.addView(l, new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView v = multiline(Ui.TEXT);
        v.setMaxLines(6);
        v.setText(value);
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        parent.addView(row, lp);
    }

    /** The poster (tap = fit / fill the width) or the source message, loaded on demand. */
    private void showKajianSource(final Kajian.Near n) {
        final Kajian.Item k = n.item;
        final boolean poster = !k.image.isEmpty();
        final FrameLayout frame = new FrameLayout(this);
        final TextView msg = Ui.text(this, dp(Ui.T_BODY), Ui.TEXT2, Ui.regular());
        msg.setGravity(Gravity.CENTER);
        msg.setText(poster ? "Loading the poster\u2026" : "Loading the message\u2026");
        frame.addView(msg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.addView(sheetButton("Details", false, () -> showKajianDetail(n)));
        buttons.addView(sheetButton("Navigate", true, () -> {
            dismissDialog();
            navigateTo(k);
        }));
        final Dialog d = Sheet.create(this, null, poster ? "Poster" : "Source message",
                poster ? "Tap it to zoom" : k.title(), buttons, frame, sheetBodyMax());
        showDialog(d, dp(1200));
        int width = Math.min(dp(1200), home != null && home.getWidth() > 0 ? home.getWidth() - dp(32) : dp(1200)) - dp(24);
        if (poster) {
            Kajian.get(this).image(k.image, width, b -> {
                if (dialog != d) return; // closed or replaced meanwhile
                if (b == null) {
                    msg.setText("Can't load the poster (no internet?)");
                    return;
                }
                showPoster(frame, b);
            });
        } else {
            Kajian.get(this).text(k.text, text -> {
                if (dialog != d) return;
                if (text == null || text.isEmpty()) {
                    msg.setText("Can't load the message (no internet?)");
                    return;
                }
                TextView t = multiline(Ui.TEXT);
                t.setText(text);
                t.setPadding(dp(16), 0, dp(16), dp(16));
                ScrollView sv = scroller();
                sv.addView(t);
                frame.removeAllViews();
                frame.addView(sv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            });
        }
    }

    private void showPoster(FrameLayout frame, Bitmap b) {
        final ImageView fit = new ImageView(this);
        fit.setScaleType(ImageView.ScaleType.FIT_CENTER);
        fit.setImageBitmap(b);
        final ScrollView wide = scroller();
        ImageView full = new ImageView(this);
        full.setAdjustViewBounds(true);
        full.setScaleType(ImageView.ScaleType.FIT_CENTER);
        full.setImageBitmap(b);
        wide.addView(full, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wide.setVisibility(View.GONE);
        fit.setOnClickListener(v -> {
            fit.setVisibility(View.GONE);
            wide.setVisibility(View.VISIBLE);
            wide.scrollTo(0, 0);
        });
        full.setOnClickListener(v -> {
            wide.setVisibility(View.GONE);
            fit.setVisibility(View.VISIBLE);
        });
        frame.removeAllViews();
        FrameLayout.LayoutParams all = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        frame.addView(fit, all);
        frame.addView(wide, new FrameLayout.LayoutParams(all));
    }

    /** Turn-by-turn in Google Maps; any maps app as a fallback. */
    private void navigateTo(Kajian.Item k) {
        String ll = String.format(Locale.US, "%.6f,%.6f", k.lat, k.lng);
        Intent nav = new Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + ll))
                .setPackage("com.google.android.apps.maps")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (tryStart(nav)) return;
        String label = k.place.isEmpty() ? k.title() : k.place;
        Intent geo = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + ll + "?q=" + ll + "(" + Uri.encode(label) + ")"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!tryStart(geo)) toast("No maps app to navigate with");
    }

    private TextView multiline(int color) {
        TextView t = Ui.text(this, dp(Ui.T_BODY), color, Ui.regular());
        t.setSingleLine(false);
        t.setLineSpacing(dp(4), 1f);
        return t;
    }

    private ScrollView scroller() {
        ScrollView sv = new ScrollView(this);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalFadingEdgeEnabled(false);
        sv.setScrollbarFadingEnabled(false);
        sv.setFillViewport(true);
        return sv;
    }

    /** A pill button for sheet headers; primary = accent. */
    private TextView sheetButton(String label, boolean primary, final Runnable action) {
        TextView b = Ui.text(this, dp(Ui.T_BODY), primary ? Ui.WHITE : Ui.TEXT, Ui.medium());
        b.setText(label);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(26), 0, dp(26), 0);
        float r = dp(Ui.TOUCH / 2f);
        b.setBackground(primary ? Ui.pressable(Ui.ACCENT, Ui.ACCENT_PRESSED, r) : Ui.pressable(Ui.BUTTON, Ui.BUTTON_PRESSED, r));
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(Ui.TOUCH));
        lp.setMarginStart(dp(8));
        b.setLayoutParams(lp);
        return b;
    }

    /** One choice of a pair (Today / Tomorrow): the current one in accent on a raised plate, not tappable. */
    private TextView segment(String label, boolean on, Runnable action) {
        TextView b = sheetButton(label, false, action);
        if (on) {
            b.setTextColor(Ui.ACCENT);
            b.setBackground(Ui.rounded(Ui.BUTTON_HI, dp(Ui.TOUCH / 2f)));
            b.setOnClickListener(null);
            b.setClickable(false);
        }
        return b;
    }

    // ------------------------------------------------------------------------------------------ GPS speed

    private boolean hasFineLocation() {
        try {
            return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void startLocation() {
        boolean granted = hasFineLocation();
        gauge.setAvailable(granted);
        if (!granted) {
            setSpeed(SpeedGauge.UNKNOWN);
            return;
        }
        if (locationActive) return;
        setSpeed(SpeedGauge.UNKNOWN);
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, Looper.getMainLooper());
            locationManager = lm;
            locationActive = true;
            seedPrayerPosition(lm);
        } catch (SecurityException e) {
            Log.w(TAG, "location permission", e);
        } catch (RuntimeException e) {
            // No GPS provider on this device, or the service is unavailable.
            Log.w(TAG, "location", e);
        }
    }

    private void stopLocation() {
        handler.removeCallbacks(speedStale);
        if (!locationActive) return;
        locationActive = false;
        try {
            if (locationManager != null) locationManager.removeUpdates(locationListener);
        } catch (RuntimeException ignored) {
        }
    }

    private void onLocation(Location l) {
        if (l == null) return;
        lastFix = l;
        setSpeed(l.hasSpeed() ? Math.max(0, Math.round(l.getSpeed() * 3.6f)) : SpeedGauge.UNKNOWN);
        handler.removeCallbacks(speedStale);
        handler.postDelayed(speedStale, SPEED_STALE_MS); // fix lost -> "--"
        if (prayers.onLocation(l)) prayerSettingsChanged(); // only after moving a few km
    }

    /** At most 1 Hz; the gauge ignores unchanged values and never re-lays out. */
    private void setSpeed(int kmh) {
        if (gauge != null) gauge.setSpeed(kmh);
    }

    // ------------------------------------------------------------------------------------------ apps & slots

    @Override
    public void onAppsChanged(AppRepository.Snapshot s) {
        snapshot = s;
        bindTiles();
        drawer.setApps(s.apps);
        mediaCard.setSnapshot(s);
    }

    private HashSet<String> priorityPackages() {
        HashSet<String> set = new HashSet<>();
        for (String[] d : AppRepository.DEFAULT_TILES) set.add(d[0]);
        for (String p : PREFERRED_BACKFILL) set.add(p);
        for (int i = 0; i < APP_SLOTS; i++) {
            String v = prefs.getString(KEY_TILE + i, null);
            ComponentName cn = v == null ? null : ComponentName.unflattenFromString(v);
            if (cn != null) set.add(cn.getPackageName());
        }
        return set;
    }

    private static boolean neverDefault(String pkg) {
        for (String p : NEVER_DEFAULT) {
            if (p.equals(pkg)) return true;
        }
        return false;
    }

    /**
     * Apps for slots the user has not assigned, in order: the default packages that are installed,
     * then backfill. Entry i is slot i's default; later entries replace defaults that are taken.
     */
    private List<AppEntry> defaultCandidates(AppRepository.Snapshot s) {
        final int max = APP_SLOTS * 3;
        ArrayList<AppEntry> out = new ArrayList<>(max);
        HashSet<String> usedPkgs = new HashSet<>();
        for (String[] d : AppRepository.DEFAULT_TILES) {
            if (out.size() >= max) break;
            AppEntry e = s.byPackage.get(d[0]);
            if (e != null && usedPkgs.add(e.packageName)) out.add(e);
        }
        for (String p : PREFERRED_BACKFILL) {
            if (out.size() >= max) break;
            AppEntry e = s.byPackage.get(p);
            if (e != null && usedPkgs.add(e.packageName)) out.add(e);
        }
        for (AppEntry e : s.apps) {
            if (out.size() >= max) break;
            if (neverDefault(e.packageName)) continue;
            if (usedPkgs.add(e.packageName)) out.add(e);
        }
        return out;
    }

    /**
     * Resolves what every slot shows, never putting an app on the home screen twice:
     * 1. the user's assignments (skipping uninstalled apps and repeats),
     * 2. each remaining slot's own default, if that app is not already placed,
     * 3. anything still empty takes the next default that is not placed.
     */
    /**
     * One-time: the pre-Cockpit layout had 11 app tiles (tile_0..tile_10); the dock has
     * {@link #APP_SLOTS}. Move user picks from the dropped slots into free dock slots (no
     * duplicates) and delete the old keys, so nothing reappears if the dock ever grows.
     */
    private void migrateOldTiles() {
        if (prefs.getBoolean("slots_v2", false)) return;
        SharedPreferences.Editor ed = prefs.edit();
        HashSet<String> kept = new HashSet<>();
        for (int i = 0; i < APP_SLOTS; i++) {
            String v = prefs.getString(KEY_TILE + i, null);
            if (v != null) kept.add(v);
        }
        int free = 0;
        for (int k = APP_SLOTS; k < 11; k++) {
            String v = prefs.getString(KEY_TILE + k, null);
            ed.remove(KEY_TILE + k);
            if (v == null || !kept.add(v)) continue;
            while (free < APP_SLOTS && prefs.getString(KEY_TILE + free, null) != null) free++;
            if (free < APP_SLOTS) ed.putString(KEY_TILE + free++, v);
        }
        ed.putBoolean("slots_v2", true).apply();
    }

    private void resolveSlots(AppRepository.Snapshot s, AppEntry[] out, boolean[] pinned) {
        HashSet<String> usedKeys = new HashSet<>();
        HashSet<String> usedPkgs = new HashSet<>();
        for (int i = 0; i < APP_SLOTS; i++) {
            out[i] = null;
            pinned[i] = false;
            String saved = prefs.getString(KEY_TILE + i, null);
            AppEntry e = saved == null ? null : s.byKey.get(saved);
            if (e != null && usedKeys.add(e.key)) {
                usedPkgs.add(e.packageName);
                out[i] = e;
                pinned[i] = true;
            }
        }
        List<AppEntry> candidates = defaultCandidates(s);
        for (int i = 0; i < APP_SLOTS && i < candidates.size(); i++) {
            if (out[i] != null) continue;
            AppEntry e = candidates.get(i);
            if (!usedKeys.contains(e.key) && usedPkgs.add(e.packageName)) {
                usedKeys.add(e.key);
                out[i] = e;
            }
        }
        int next = 0;
        for (int i = 0; i < APP_SLOTS; i++) {
            if (out[i] != null) continue;
            while (next < candidates.size()) {
                AppEntry e = candidates.get(next++);
                if (!usedKeys.contains(e.key) && usedPkgs.add(e.packageName)) {
                    usedKeys.add(e.key);
                    out[i] = e;
                    break;
                }
            }
        }
    }

    private void bindTiles() {
        AppRepository.Snapshot s = snapshot;
        if (s == null) return;
        resolveSlots(s, tileEntries, tilePinned);
        for (int i = 0; i < APP_SLOTS; i++) {
            // "+" only once loading has finished, so slots do not flash it during start-up.
            tiles[i].setEmptyLabel(tileEntries[i] == null && s.complete ? "Add app" : null);
            tiles[i].bind(tileEntries[i]);
        }
    }

    /** Home slot showing this app, or -1. */
    private int slotOf(AppEntry e) {
        if (e == null) return -1;
        for (int i = 0; i < APP_SLOTS; i++) {
            AppEntry t = tileEntries[i];
            if (t != null && t.key.equals(e.key)) return i;
        }
        return -1;
    }

    /** Stores slot i (the slot's own default is stored as "no assignment"). */
    private static void putSlot(SharedPreferences.Editor ed, List<AppEntry> candidates, int i, AppEntry e) {
        AppEntry def = i < candidates.size() ? candidates.get(i) : null;
        if (e == null || (def != null && def.key.equals(e.key))) ed.remove(KEY_TILE + i);
        else ed.putString(KEY_TILE + i, e.key);
    }

    private void applySlots(SharedPreferences.Editor ed) {
        ed.apply(); // in-memory immediately; written to disk in the background
        repo.setPriorityPackages(priorityPackages());
        bindTiles();
    }

    /**
     * Puts app into slot index. If the app is already on the home screen the two slots swap, so an
     * app is never shown twice.
     */
    private void assignSlot(int index, AppEntry app) {
        AppRepository.Snapshot s = snapshot;
        if (s == null || app == null || index < 0 || index >= APP_SLOTS) return;
        int other = slotOf(app);
        if (other == index) return;
        List<AppEntry> candidates = defaultCandidates(s);
        SharedPreferences.Editor ed = prefs.edit();
        if (other >= 0) putSlot(ed, candidates, other, tileEntries[index]);
        putSlot(ed, candidates, index, app);
        applySlots(ed);
    }

    private boolean packageOnHome(String pkg) {
        for (int i = 0; i < APP_SLOTS; i++) {
            AppEntry t = tileEntries[i];
            if (t != null && t.packageName.equals(pkg)) return true;
        }
        return false;
    }

    /** What "Remove from home" would put into the slot: its default, or the next default not on home. */
    private AppEntry replacementFor(AppRepository.Snapshot s, int index) {
        List<AppEntry> candidates = defaultCandidates(s);
        if (index < candidates.size() && !packageOnHome(candidates.get(index).packageName)) {
            return candidates.get(index);
        }
        for (AppEntry e : candidates) {
            if (!packageOnHome(e.packageName)) return e;
        }
        return null;
    }

    private void removeFromHome(int index) {
        AppRepository.Snapshot s = snapshot;
        if (s == null || index < 0 || index >= APP_SLOTS) return;
        SharedPreferences.Editor ed = prefs.edit();
        putSlot(ed, defaultCandidates(s), index, replacementFor(s, index));
        applySlots(ed);
    }

    private void onTileClick(int index) {
        AppEntry e = tileEntries[index];
        if (e == null) {
            showTileMenu(index); // empty slot: let the user pick an app
            return;
        }
        launch(e.component);
    }

    // ------------------------------------------------------------------------------------------ sheets

    /** Long-press on a home slot: remove it from home, or choose another app for the slot. */
    private void showTileMenu(final int index) {
        final AppRepository.Snapshot s = snapshot;
        if (s == null || s.apps.isEmpty()) {
            toast("Apps are still loading");
            return;
        }
        final AppEntry current = tileEntries[index];
        ArrayList<Sheet.Row> rows = new ArrayList<>(s.apps.size());
        for (final AppEntry e : s.apps) {
            Sheet.Row r = new Sheet.Row(e.label, () -> assignSlot(index, e));
            r.icon = e.gridIcon;
            r.iconSlot = true;
            if (current != null && current.key.equals(e.key)) {
                r.note = "This slot";
                r.enabled = false;
            } else if (slotOf(e) >= 0) {
                r.note = "On home"; // choosing it swaps the two slots
            }
            rows.add(r);
        }
        final int columns = 2;
        GridView grid = Sheet.rows(this, rows, columns, this::pick);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int extra = 0;
        if (current != null && tilePinned[index]) {
            AppEntry back = replacementFor(s, index);
            Sheet.Row remove = new Sheet.Row("Remove from home", null);
            remove.remove = true;
            remove.color = Ui.ACCENT;
            if (back != null) {
                List<AppEntry> candidates = defaultCandidates(s);
                boolean ownDefault = index < candidates.size() && candidates.get(index).key.equals(back.key);
                remove.note = ownDefault ? "Back to " + back.label : back.label + " instead";
            }
            RowView rv = new RowView(this);
            rv.bind(remove);
            final String currentKey = current.key;
            rv.setOnClickListener(v -> {
                dismissDialog();
                // Only if the slot still holds the app this menu was opened for.
                AppEntry nowThere = tileEntries[index];
                if (nowThere != null && currentKey.equals(nowThere.key) && tilePinned[index]) removeFromHome(index);
            });
            int rowH = dp(RowView.HEIGHT);
            int gap = dp(8);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowH);
            rlp.bottomMargin = gap;
            body.addView(rv, rlp);
            extra = rowH + gap;
        }
        int gridHeight = listHeight(rows.size(), columns, extra);
        body.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, gridHeight));

        String title = current != null ? current.label : "Empty slot";
        showDialog(Sheet.create(this, current != null ? current.gridIcon : null, title,
                "Choose the app for this home slot", body, gridHeight + extra), dp(960));
    }

    /** Long-press on an app in the drawer. */
    @Override
    public void onDrawerMenu(final AppEntry e) {
        if (e == null) return;
        ArrayList<Sheet.Row> rows = new ArrayList<>(3);
        final int slot = slotOf(e);
        if (slot >= 0) {
            Sheet.Row on = new Sheet.Row("On home screen", null);
            on.check = true;
            on.enabled = false;
            on.color = Ui.TEXT2;
            rows.add(on);
            if (tilePinned[slot]) {
                rows.add(new Sheet.Row("Remove from home", () -> {
                    // Re-resolve at tap time: a package change while the menu was open may
                    // have moved apps between slots.
                    int now = slotOf(e);
                    if (now >= 0 && tilePinned[now]) removeFromHome(now);
                    closeDrawer(); // the home screen itself confirms the change
                }));
            }
        } else {
            rows.add(new Sheet.Row("Pin to home screen", () -> showPinChooser(e)));
        }
        rows.add(new Sheet.Row("App info", () -> openAppInfo(e)));
        showMenu(e.gridIcon, e.label, null, rows);
    }

    /** "Pin to home screen": the dock is shown as it is on the home screen; tap the slot to use. */
    private void showPinChooser(final AppEntry app) {
        if (snapshot == null) return;
        if (slotOf(app) >= 0) {
            toast(app.label + " is already on home");
            return;
        }
        boolean hasEmpty = false;
        TileGrid strip = new TileGrid(this, 0);
        strip.setGrid(APP_SLOTS, 1);
        strip.setBackground(Ui.card(this));
        for (int i = 0; i < APP_SLOTS; i++) {
            AppCellView cell = newSlotCell(Ui.BUTTON_PRESSED);
            if (tileEntries[i] == null) {
                hasEmpty = true;
                cell.setEmptyLabel("Empty");
            }
            cell.bind(tileEntries[i]);
            final int index = i;
            cell.setOnClickListener(v -> {
                dismissDialog();
                assignSlot(index, app);
                closeDrawer(); // the home screen itself confirms the change
            });
            strip.addView(cell);
        }
        String hint = hasEmpty ? "Tap an empty slot, or the app to replace" : "Tap the app to replace";
        showDialog(Sheet.create(this, app.gridIcon, "Pin " + app.label + " to home", hint, strip, dp(128)),
                dp(APP_SLOTS * 138 + 24));
    }

    private void showSystemMenu() {
        ArrayList<Sheet.Row> rows = new ArrayList<>(6);
        rows.add(new Sheet.Row("Original launcher", this::openOriginalLauncher));
        rows.add(new Sheet.Row("Choose home app", this::openHomeSettings));
        rows.add(new Sheet.Row("Android settings", this::openAndroidSettings));
        Sheet.Row update = new Sheet.Row("Check for updates", () -> {
            toast("Checking for updates…");
            Updater.get(this).checkNow();
        });
        update.note = "v" + Updater.get(this).currentVersion();
        rows.add(update);
        // The gauge belongs on the driver's side of the screen (left- or right-hand drive).
        final boolean right = prefs.getBoolean(KEY_GAUGE_RIGHT, false);
        rows.add(new Sheet.Row(right ? "Move speed to the left" : "Move speed to the right", () -> {
            prefs.edit().putBoolean(KEY_GAUGE_RIGHT, !right).apply();
            home.setGaugeRight(!right);
        }));
        final boolean prayersHidden = prayers.hidden();
        Sheet.Row prayerRow = new Sheet.Row(prayersHidden ? "Show prayer times" : "Hide prayer times", () -> {
            prayers.setHidden(!prayersHidden);
            prayerStrip.setVisibility(prayersHidden ? View.VISIBLE : View.GONE);
            if (!prayersHidden) PrayerSound.stop(this);
            prayerSettingsChanged();
        });
        prayerRow.note = prayersHidden ? null : "and their alerts";
        rows.add(prayerRow);
        final boolean kajianOff = kajianHidden();
        Sheet.Row kajianRow = new Sheet.Row(kajianOff ? "Show kajian nearby" : "Hide kajian nearby", () -> {
            prefs.edit().putBoolean(KEY_KAJIAN_HIDDEN, !kajianOff).apply();
            syncKajian();
        });
        kajianRow.note = kajianOff ? "instead of music" : "music card back";
        rows.add(kajianRow);
        showMenu(null, "DriveHome", null, rows);
    }

    private void showMenu(Bitmap icon, String title, String subtitle, List<Sheet.Row> rows) {
        GridView list = Sheet.rows(this, rows, 1, this::pick);
        int height = listHeight(rows.size(), 1, 0);
        showDialog(Sheet.create(this, icon, title, subtitle, list, height), dp(600));
    }

    private void pick(Sheet.Row row) {
        dismissDialog();
        if (row.action != null) row.action.run();
    }

    /**
     * Height for a row list inside a sheet: all rows if they fit the screen, otherwise a whole
     * number of rows plus half a row (the cut-off row shows that the list scrolls).
     */
    private int listHeight(int count, int columns, int extra) {
        return listHeight(count, columns, extra, dp(RowView.HEIGHT));
    }

    private int listHeight(int count, int columns, int extra, int rowH) {
        int lines = (count + columns - 1) / columns;
        int avail = sheetBodyMax() - extra;
        if (lines * rowH <= avail) return lines * rowH;
        int whole = Math.max(1, (avail - rowH / 2) / rowH);
        return whole * rowH + rowH / 2;
    }

    /** The tallest sheet body: screen minus a margin, the header (close button + padding), the bottom margin. */
    private int sheetBodyMax() {
        int screen = home != null && home.getHeight() > 0 ? home.getHeight()
                : getResources().getDisplayMetrics().heightPixels - dp(116);
        return screen - dp(24) - dp(Ui.TOUCH + 24) - dp(12);
    }

    private void openOriginalLauncher() {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_HOME);
        i.setComponent(ORIGINAL_LAUNCHER);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!tryStart(i)) {
            Intent li = launchIntentFor(ORIGINAL_LAUNCHER_PKG);
            if (li == null || !tryStart(li)) toast("Original launcher not available");
        }
    }

    private void openHomeSettings() {
        Intent i = new Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!tryStart(i)) openAndroidSettings();
    }

    private void openAndroidSettings() {
        Intent i = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!tryStart(i)) toast("Settings not available");
    }

    private void openAppInfo(AppEntry e) {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", e.packageName, null));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!tryStart(i)) toast("Can't open app info");
    }

    /** Shows a sheet: no open/close animation, no dim layer, no shadow; only one at a time. */
    private void showDialog(Dialog d, int width) {
        dismissDialog();
        if (isFinishing() || isDestroyed()) return;
        try {
            Window w = d.getWindow();
            if (w != null) {
                w.setWindowAnimations(0);
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                w.setDimAmount(0f);
                w.setElevation(0f);
                w.setBackgroundDrawable(Ui.rounded(Ui.DIALOG, dp(Ui.RADIUS), Ui.DIALOG_STROKE, Math.max(1, dp(1))));
                int max = home != null && home.getWidth() > 0 ? home.getWidth() - dp(32) : width;
                w.setLayout(Math.max(dp(240), Math.min(width, max)), ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            d.setOnDismissListener((DialogInterface di) -> {
                if (dialog == di) dialog = null;
            });
            dialog = d;
            d.show();
        } catch (RuntimeException e) {
            dialog = null;
            Log.w(TAG, "dialog", e);
        }
    }

    private void dismissDialog() {
        Dialog d = dialog;
        dialog = null;
        if (d != null) {
            try {
                d.dismiss();
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ------------------------------------------------------------------------------------------ drawer

    private boolean isDrawerOpen() {
        return drawer != null && drawer.getVisibility() == View.VISIBLE;
    }

    private void openDrawer() {
        closeDrawerWhenHidden = false;
        if (isDrawerOpen()) return;
        dismissDialog();
        drawer.setVisibility(View.VISIBLE);
        home.setVisibility(View.INVISIBLE); // keeps its layout, but is not drawn under the drawer
    }

    private void closeDrawer() {
        closeDrawerWhenHidden = false;
        if (!isDrawerOpen()) return;
        drawer.setVisibility(View.GONE);
        home.setVisibility(View.VISIBLE);
        drawer.scrollToTop();
    }

    @Override
    public void onDrawerLaunch(AppEntry e) {
        if (launch(e.component)) closeDrawerWhenHidden = true;
    }

    @Override
    public void onDrawerSettings() {
        openAndroidSettings();
    }

    @Override
    public void onDrawerClose() {
        closeDrawer();
    }

    // ------------------------------------------------------------------------------------------ launching

    @Override
    @SuppressWarnings("deprecation")
    public void openPlayer(String pkg, PendingIntent sessionActivity) {
        if (pkg != null && launchPackageQuietly(pkg)) return;
        if (sessionActivity != null) {
            try {
                sessionActivity.send();
                overridePendingTransition(0, 0);
                return;
            } catch (PendingIntent.CanceledException | RuntimeException ignored) {
            }
        }
        if (!MediaCard.MUSIC_PKG.equals(pkg) && launchPackageQuietly(MediaCard.MUSIC_PKG)) return;
        toast("Player not available");
    }

    /** Launches a package's main activity; false (no toast) if it has none or the start fails. */
    private boolean launchPackageQuietly(String pkg) {
        AppRepository.Snapshot s = snapshot;
        AppEntry e = s == null ? null : s.byPackage.get(pkg);
        Intent i;
        if (e != null) {
            i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(e.component);
        } else {
            i = launchIntentFor(pkg); // only on tap, for players not in the app list
            if (i == null) return false;
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return tryStart(i);
    }

    private Intent launchIntentFor(String pkg) {
        try {
            return getPackageManager().getLaunchIntentForPackage(pkg);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean launch(ComponentName cn) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(cn);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (tryStart(i)) return true;
        toast("Can't open this app");
        return false;
    }

    /** startActivity without transition animation; never throws. */
    @SuppressWarnings("deprecation")
    private boolean tryStart(Intent i) {
        try {
            startActivity(i);
            overridePendingTransition(0, 0);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "not found: " + i);
        } catch (SecurityException e) {
            Log.w(TAG, "not allowed: " + i);
        } catch (RuntimeException e) {
            Log.w(TAG, "start failed: " + i, e);
        }
        return false;
    }

    private void toast(String msg) {
        try {
            Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException ignored) {
        }
    }
}
