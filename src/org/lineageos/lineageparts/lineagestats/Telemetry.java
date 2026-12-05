//Vmax
package org.lineageos.lineageparts.lineagestats;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.AmbientDisplayConfiguration;
import android.hardware.display.ColorDisplayManager;
import android.os.BatteryManager;
import android.os.BatteryStats.HistoryItem;
import android.os.BatteryStatsManager;
import android.os.BatteryUsageStats;
import android.os.BatteryUsageStatsQuery;
import android.os.DropBoxManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.util.proto.ProtoInputStream;
import android.util.proto.ProtoStream;

import com.android.internal.os.BatteryStatsHistoryIterator;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Allowlisted, coarsened telemetry for the daily check-in. Keys and privacy rules:
 * device/lge/joan-common/STATS.md (device_diag spec). Only integers and fixed codes leave the
 * phone; everything is read once per check-in from data the system already keeps.
 */
final class Telemetry {
    private static final String TAG = "LineageStats";
    static final int SCHEMA = 1;

    private static final String PREF_WIN_START = "tm_win_start";
    private static final String PREF_WIN_VERSION = "tm_win_version";
    private static final String PREF_JANK_FROM = "tm_jank_from";

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;
    private static final long MIN_WINDOW = 20 * HOUR;
    private static final int CAP_CRASH = 99;
    private static final int CAP_COUNT = 9999;
    private static final int HOT_DECI_C = 400;
    private static final int MAX_DROPBOX_PER_TAG = 500;

    private static final int PLUGGED = HistoryItem.STATE_BATTERY_PLUGGED_FLAG;
    private static final int SCREEN_ON = HistoryItem.STATE_SCREEN_ON_FLAG;
    private static final int CPU_RUNNING = HistoryItem.STATE_CPU_RUNNING_FLAG;

    // Kernel wakeup categories, matched on the phone; the raw reason never leaves it
    private static final String[] WAKE = {"wlan", "modem", "sns", "alarm", "tch", "fp", "pmic", "mpm", "oth"};
    private static final String[][] WAKE_MATCH = {
            {"wlan", "icnss", "cnss"},
            {"modem", "ipa", "rmnet", "qcom_rx_wakelock", "ipc", "netmgr", "netlink", "smp2p", "qmi", "qrtr", "radio"},
            {"dsps", "sensor", "slpi", "ssc"},
            {"alarm", "rtc", "timerfd"},
            {"touch", "event", "input", "gpio_keys"},
            {"fpc", "fingerprint"},
            {"qpnp", "spmi", "pmic", "health", "hvdcp", "usb", "charger", "battery", "pm660", "pmi8"},
            {"mpm"},
    };

    /** What a check-in sends, and the window state to store once the server accepted it. */
    static final class Report {
        JSONObject request;
        final JSONObject diag;
        final long nextWinStart; // 0: nothing to advance
        final long nextJankFrom;

        Report(JSONObject diag, long nextWinStart, long nextJankFrom) {
            this.diag = diag;
            this.nextWinStart = nextWinStart;
            this.nextJankFrom = nextJankFrom;
        }
    }

    private Telemetry() {}

    /** @param dryRun preview: never touches the stored window */
    static Report collect(Context context, String resolution, boolean dryRun) throws JSONException {
        final long t0 = SystemClock.elapsedRealtime();
        final SharedPreferences prefs = AnonymousStats.getPreferences(context);
        final long now = System.currentTimeMillis();
        final long todayUtc = now - Math.floorMod(now, DAY);
        final String version = Utilities.getModVersion();

        final JSONObject d = new JSONObject();
        d.put("resolution", resolution);
        d.put("m", SCHEMA);
        safe("state", () -> putState(context, d));

        long start = prefs.getLong(PREF_WIN_START, 0);
        if (start <= 0 || start > now) {
            // first run: the window starts now, this check-in carries state only
            if (!dryRun) {
                prefs.edit().putLong(PREF_WIN_START, now).putString(PREF_WIN_VERSION, version)
                        .putLong(PREF_JANK_FROM, todayUtc + DAY).commit();
            }
            return new Report(d, 0, 0);
        }
        long jankFrom = prefs.getLong(PREF_JANK_FROM, todayUtc + DAY);
        if (!version.equals(prefs.getString(PREF_WIN_VERSION, null))) {
            // new build: restart the window at this boot so builds never mix
            start = Math.max(start, now - SystemClock.elapsedRealtime());
            jankFrom = todayUtc + DAY;
            if (!dryRun) {
                prefs.edit().putLong(PREF_WIN_START, start).putString(PREF_WIN_VERSION, version)
                        .putLong(PREF_JANK_FROM, jankFrom).commit();
            }
        }
        if (now - start < MIN_WINDOW) {
            return new Report(d, 0, 0);
        }

        final long winStart = start;
        final long jankStart = jankFrom;
        safe("history", () -> putHistory(context, d, winStart, now));
        if (!d.has("w_h")) {
            // no usable history: keep the window open rather than send an empty one
            return new Report(d, 0, 0);
        }
        safe("boots", () -> putBoots(context, d, winStart, now));
        safe("dropbox", () -> putCrashes(context, d, winStart, now));
        safe("lmk", () -> putLowMemoryKills(d, winStart, now));
        safe("jank", () -> putJank(d, jankStart, todayUtc));
        Log.i(TAG, "telemetry window " + d.optInt("w_h") + " h collected in "
                + (SystemClock.elapsedRealtime() - t0) + " ms");
        return new Report(d, now, todayUtc);
    }

    static void commit(Context context, Report report) {
        if (report.nextWinStart <= 0) return;
        final SharedPreferences prefs = AnonymousStats.getPreferences(context);
        prefs.edit()
                .putLong(PREF_WIN_START, report.nextWinStart)
                .putLong(PREF_JANK_FROM, Math.max(report.nextJankFrom, prefs.getLong(PREF_JANK_FROM, 0)))
                .commit();
    }

    private interface Part {
        void run() throws Exception;
    }

    // one failing source must not drop the whole check-in
    private static void safe(String name, Part part) {
        try {
            part.run();
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "telemetry " + name + " skipped: " + e);
        }
    }

    private static int bool(boolean b) {
        return b ? 1 : 0;
    }

    private static void putState(Context context, JSONObject d) throws JSONException {
        final Intent battery = context.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            final int cycles = battery.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1);
            if (cycles >= 0) d.put("cyc", cycles / 10 * 10);
        }
        d.put("qd", bool(SystemProperties.getBoolean("persist.vendor.audio.hifi.enabled", false)));
        final boolean dualSpeakers = SystemProperties.getBoolean("persist.sys.vmax.dual_spk", false);
        d.put("ds2", bool(dualSpeakers));
        if (dualSpeakers) {
            try {
                d.put("dso", Math.round(Float.parseFloat(
                        SystemProperties.get("persist.sys.vmax.dual_spk_offset"))));
            } catch (NumberFormatException ignored) {
            }
        }
        final int pbe = SystemProperties.getInt("vendor.audio.vmax.dspk_ear_pbe", -1);
        if (pbe >= 0 && pbe <= 9) d.put("pbe", pbe);
        d.put("cpe", bool(!SystemProperties.getBoolean("persist.sys.vmax.cpu_high_freq", false)));
        d.put("kw", bool(Settings.Secure.getInt(context.getContentResolver(),
                Settings.Secure.DOUBLE_TAP_TO_WAKE, 0) != 0));
        d.put("aod", bool(new AmbientDisplayConfiguration(context)
                .alwaysOnEnabled(UserHandle.USER_SYSTEM)));
        final ColorDisplayManager cdm = context.getSystemService(ColorDisplayManager.class);
        if (cdm != null) d.put("cm", cdm.getColorMode());
        try {
            final String[] mm = readFirstLine("/sys/block/zram0/mm_stat").trim().split("\\s+");
            final long disk = Long.parseLong(readFirstLine("/sys/block/zram0/disksize").trim());
            if (disk > 0) d.put("zr", (int) (Long.parseLong(mm[0]) * 100 / disk));
        } catch (IOException | RuntimeException ignored) {
            // no zram or not readable
        }
    }

    private static String readFirstLine(String path) throws IOException {
        try (BufferedReader r = Files.newBufferedReader(Paths.get(path))) {
            final String line = r.readLine();
            if (line == null) throw new IOException("empty " + path);
            return line;
        }
    }

    // Battery history: screen-on/off time and coulomb-counter drain, deep sleep, heat, wakeups
    private static void putHistory(Context context, JSONObject d, long start, long end)
            throws JSONException {
        final BatteryUsageStatsQuery query = new BatteryUsageStatsQuery.Builder()
                .includeBatteryHistory()
                .includePowerComponents(new int[0])
                .build();
        final BatteryUsageStats stats =
                context.getSystemService(BatteryStatsManager.class).getBatteryUsageStats(query);
        if (stats == null) return;

        long on = 0, off = 0, charging = 0, awakeOff = 0, hot = 0, uahOn = 0, uahOff = 0;
        long first = -1;
        int tmax = Integer.MIN_VALUE;
        final int[] wake = new int[WAKE.length];
        final int[] abort = new int[WAKE.length];
        try (BatteryStatsHistoryIterator it = stats.iterateBatteryStatsHistory()) {
            long anchorWall = -1, anchorTime = 0;
            boolean have = false;
            long pWall = 0;
            int pStates = 0, pCharge = 0, pTemp = 0;
            HistoryItem rec;
            while ((rec = it.next()) != null) {
                if (rec.cmd == HistoryItem.CMD_START || rec.cmd == HistoryItem.CMD_SHUTDOWN) {
                    have = false; // powered off: no time or drain across the gap
                    anchorWall = -1;
                    continue;
                }
                if (rec.cmd == HistoryItem.CMD_CURRENT_TIME || rec.cmd == HistoryItem.CMD_RESET) {
                    anchorWall = rec.currentTime;
                    anchorTime = rec.time;
                }
                if (anchorWall < 0 || !rec.isDeltaData()) continue;
                final long wall = anchorWall + rec.time - anchorTime;
                if (first < 0) first = wall;
                if (have) {
                    final long a = Math.max(pWall, start), b = Math.min(wall, end);
                    if (b > a) {
                        final long dt = b - a;
                        if ((pStates & PLUGGED) != 0) {
                            charging += dt;
                        } else if ((pStates & SCREEN_ON) != 0) {
                            on += dt;
                        } else {
                            off += dt;
                            if ((pStates & CPU_RUNNING) != 0) awakeOff += dt;
                        }
                        if (pTemp >= HOT_DECI_C) hot += dt;
                    }
                    if (pWall >= start && wall <= end && ((pStates | rec.states) & PLUGGED) == 0
                            && pCharge > 0 && rec.batteryChargeUah > 0) {
                        final long drop = pCharge - rec.batteryChargeUah;
                        if ((pStates & SCREEN_ON) != 0) uahOn += drop;
                        else uahOff += drop;
                    }
                }
                if (wall >= start && wall <= end) {
                    tmax = Math.max(tmax, rec.batteryTemperature);
                    if (rec.wakeReasonTag != null && rec.wakeReasonTag.string != null
                            && (rec.states & (SCREEN_ON | PLUGGED)) == 0) {
                        final String reason = rec.wakeReasonTag.string;
                        final int cat = wakeCategory(reason);
                        if (reason.startsWith("Abort")) abort[cat]++;
                        else wake[cat]++;
                    }
                }
                have = true;
                pWall = wall;
                pStates = rec.states;
                pCharge = rec.batteryChargeUah;
                pTemp = rec.batteryTemperature;
            }
        } finally {
            try {
                stats.close();
            } catch (Exception ignored) {
            }
        }
        if (first < 0 || first >= end) return;
        final long covered = end - Math.max(start, first);
        final int hours = (int) Math.round(covered / (double) HOUR);
        if (hours < 1) return;
        d.put("w_h", hours);
        if (first > start + HOUR) d.put("part", 1);
        d.put("on_m", (int) (on / MINUTE));
        d.put("off_m", (int) (off / MINUTE));
        d.put("ch_m", (int) (charging / MINUTE));
        d.put("mah_on", (int) Math.max(0, Math.round(uahOn / 1000.0)));
        d.put("mah_off", (int) Math.max(0, Math.round(uahOff / 1000.0)));
        d.put("aw_m", (int) (awakeOff / MINUTE));
        d.put("hot_m", (int) (hot / MINUTE));
        if (tmax > Integer.MIN_VALUE) d.put("tmax", Math.round(tmax / 10f));
        for (int i = 0; i < WAKE.length; i++) {
            if (wake[i] > 0) d.put("wk_" + WAKE[i], Math.min(wake[i], CAP_COUNT));
            if (abort[i] > 0) d.put("ab_" + WAKE[i], Math.min(abort[i], CAP_COUNT));
        }
    }

    // "50 qcom,...-rpm:76 WLAN_CE_2" -> innermost IRQ first; aborts name wakeup sources
    static int wakeCategory(String reason) {
        final String s = reason.toLowerCase(Locale.ROOT);
        if (s.startsWith("abort")) return matchWake(s);
        final String[] chain = s.split(":");
        for (int i = chain.length - 1; i >= 0; i--) {
            final int cat = matchWake(chain[i]);
            if (cat != WAKE.length - 1) return cat;
        }
        return WAKE.length - 1;
    }

    private static int matchWake(String s) {
        for (int i = 0; i < WAKE_MATCH.length; i++) {
            for (String m : WAKE_MATCH[i]) {
                if (s.contains(m)) return i;
            }
        }
        return WAKE.length - 1;
    }

    // bootstat keeps "reason,epoch seconds" lines; count boots in the window by class.
    // Without the sepolicy grant the prop reads empty: count DropBox SYSTEM_BOOT entries instead
    private static void putBoots(Context context, JSONObject d, long start, long end)
            throws JSONException {
        final String history = SystemProperties.get("persist.sys.boot.reason.history", "");
        if (history.isEmpty()) {
            final DropBoxManager dbm = context.getSystemService(DropBoxManager.class);
            int boots = 0;
            DropBoxManager.Entry e = dbm.getNextEntry("SYSTEM_BOOT", start);
            while (e != null && boots < CAP_CRASH) {
                final long t = e.getTimeMillis();
                e.close();
                if (t > end) break;
                boots++;
                e = dbm.getNextEntry("SYSTEM_BOOT", t);
            }
            if (e != null) e.close();
            d.put("boots", boots);
            return;
        }
        int boots = 0, panic = 0, watchdog = 0, thermal = 0, battery = 0, other = 0;
        for (String line : history.split("\n")) {
            final int comma = line.lastIndexOf(',');
            if (comma <= 0) continue;
            final long ts;
            try {
                ts = Long.parseLong(line.substring(comma + 1).trim()) * 1000;
            } catch (NumberFormatException e) {
                continue;
            }
            if (ts <= start || ts > end) continue;
            boots++;
            final String r = line.substring(0, comma).toLowerCase(Locale.ROOT);
            if (r.contains("panic")) panic++;
            else if (r.contains("watchdog")) watchdog++;
            else if (r.contains("thermal")) thermal++;
            else if (r.contains("battery")) battery++;
            else if (!(r.startsWith("reboot") || r.startsWith("shutdown") || r.startsWith("cold")
                    || r.startsWith("bootloader") || r.startsWith("recovery"))) other++;
        }
        d.put("boots", Math.min(boots, CAP_CRASH));
        if (panic > 0) d.put("bt_pan", panic);
        if (watchdog > 0) d.put("bt_wd", watchdog);
        if (thermal > 0) d.put("bt_thr", thermal);
        if (battery > 0) d.put("bt_bat", battery);
        if (other > 0) d.put("bt_oth", other);
    }

    // DropBox entries since the window start, mapped to component codes on the phone
    private static void putCrashes(Context context, JSONObject d, long start, long end)
            throws JSONException {
        final DropBoxManager dbm = context.getSystemService(DropBoxManager.class);
        final PackageManager pm = context.getPackageManager();
        final Map<String, Integer> counts = new TreeMap<>();
        countDropBox(dbm, pm, "SYSTEM_TOMBSTONE", "cr_", start, end, counts);
        countDropBox(dbm, pm, "system_app_crash", "cr_", start, end, counts);
        countDropBox(dbm, pm, "data_app_crash", "cr_", start, end, counts);
        countDropBox(dbm, pm, "system_app_anr", "anr_", start, end, counts);
        countDropBox(dbm, pm, "data_app_anr", "anr_", start, end, counts);
        countDropBox(dbm, pm, "SYSTEM_RESTART", null, start, end, counts);
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            d.put(e.getKey(), Math.min(e.getValue(), CAP_CRASH));
        }
    }

    private static void countDropBox(DropBoxManager dbm, PackageManager pm, String tag,
            String prefix, long start, long end, Map<String, Integer> counts) {
        DropBoxManager.Entry e = dbm.getNextEntry(tag, start);
        int n = 0;
        while (e != null && n++ < MAX_DROPBOX_PER_TAG) {
            final long t = e.getTimeMillis();
            try {
                if (t > end) break;
                final String key = prefix == null ? "ssr"
                        : prefix + crashCode(tag, processOf(readHead(e)), pm);
                counts.merge(key, 1, Integer::sum);
            } finally {
                e.close();
            }
            e = dbm.getNextEntry(tag, t);
        }
        if (e != null) e.close();
    }

    private static String readHead(DropBoxManager.Entry e) {
        try (InputStream in = e.getInputStream()) {
            if (in == null) return "";
            final byte[] buf = new byte[4096];
            int len = 0, r;
            while (len < buf.length && (r = in.read(buf, len, buf.length - len)) > 0) len += r;
            return new String(buf, 0, len, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "";
        }
    }

    // tombstones carry "Cmdline: ...", app crashes/ANRs "Process: ..."
    private static String processOf(String head) {
        for (String line : head.split("\n")) {
            if (line.startsWith("Cmdline: ") || line.startsWith("Process: ")) {
                String p = line.substring(9).trim();
                final int sp = p.indexOf(' ');
                if (sp > 0) p = p.substring(0, sp);
                return p;
            }
        }
        return "";
    }

    static String crashCode(String tag, String process, PackageManager pm) {
        final String p = process.toLowerCase(Locale.ROOT);
        if (p.startsWith("/")) return nativeCode(p);
        final int colon = p.indexOf(':');
        final String pkg = colon > 0 ? p.substring(0, colon) : p;
        if (pkg.equals("system_server")) return "ss";
        if (pkg.equals("com.android.systemui")) return "sui";
        if (pkg.equals("com.android.launcher3")) return "l3";
        if (pkg.contains("vmax")) return "vmax";
        if (pkg.startsWith("org.lineageos.") || pkg.startsWith("lineageos.")) return "los";
        if (pkg.startsWith("com.google.") || pkg.equals("com.android.vending")
                || pkg.contains("hotwordenrollment")) return "gapp";
        if (pkg.equals("com.android.phone") || pkg.startsWith("com.qualcomm.qti.")
                || pkg.startsWith("org.codeaurora.ims")) return "radio";
        if (tag.startsWith("data_app")) return "app";
        if (tag.startsWith("system_app")) return "osys";
        // tombstone of a named process: an app (system or user), else a native daemon with
        // a non-path argv0 such as media.swcodec; the name stays on the phone either way
        if (pm != null) {
            try {
                final ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 ? "osys" : "app";
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return nativeCode(p);
    }

    private static String nativeCode(String p) {
        if (p.contains("vmax")) return "vmax";
        if (p.contains("audio")) return "audio";
        if (p.contains("fingerprint") || p.contains("biometric")) return "fp";
        if (p.contains("camera")) return "cam";
        if (p.contains("composer") || p.contains("surfaceflinger") || p.contains("gralloc")
                || p.contains("allocator") || p.contains("display")) return "hwc";
        if (p.contains("media") || p.contains("codec") || p.contains("omx")
                || p.contains("extractor") || p.contains("drm")) return "media";
        if (p.contains("wifi") || p.contains("wpa_") || p.contains("hostapd")
                || p.contains("cnss")) return "wifi";
        if (p.contains("rild") || p.contains("radio") || p.contains("ims")
                || p.contains("netmgr") || p.contains("qmi") || p.contains("cnd")
                || p.contains("modem") || p.contains("dataservice")) return "radio";
        return "osys";
    }

    // ApplicationExitInfo for all packages via the activity dump; counts LOW_MEMORY kills
    private static void putLowMemoryKills(JSONObject d, long start, long end)
            throws IOException, JSONException {
        final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        final long[] last = {-1};
        final int[] kills = {0};
        dumpLines("activity", new String[] {"exit-info"}, line -> {
            final int ts = line.indexOf("timestamp=");
            if (ts >= 0 && line.length() >= ts + 33) {
                try {
                    last[0] = fmt.parse(line.substring(ts + 10, ts + 33)).getTime();
                } catch (ParseException e) {
                    last[0] = -1;
                }
            } else if (line.contains("(LOW_MEMORY)") && last[0] > start && last[0] <= end) {
                kills[0]++;
            }
        });
        d.put("lmk", Math.min(kills[0], CAP_COUNT));
    }

    private interface LineSink {
        void accept(String line);
    }

    // oneway dump into a pipe, read until system_server closes it
    private static InputStream dump(String service, String[] args) throws IOException {
        final IBinder binder = ServiceManager.getService(service);
        if (binder == null) throw new IOException("no service " + service);
        final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        try {
            binder.dumpAsync(pipe[1].getFileDescriptor(), args);
        } catch (Exception e) {
            pipe[0].close();
            throw new IOException(e);
        } finally {
            pipe[1].close();
        }
        return new ParcelFileDescriptor.AutoCloseInputStream(pipe[0]);
    }

    private static void dumpLines(String service, String[] args, LineSink sink) throws IOException {
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(dump(service, args), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sink.accept(line);
        }
    }

    // GraphicsStatsService proto (libs/hwui/protos/graphicsstats.proto), UTC day buckets
    private static final long GS_STATS = ProtoStream.FIELD_TYPE_MESSAGE | ProtoStream.FIELD_COUNT_REPEATED | 1;
    private static final long GS_PACKAGE = ProtoStream.FIELD_TYPE_STRING | ProtoStream.FIELD_COUNT_SINGLE | 1;
    private static final long GS_START = ProtoStream.FIELD_TYPE_INT64 | ProtoStream.FIELD_COUNT_SINGLE | 3;
    private static final long GS_SUMMARY = ProtoStream.FIELD_TYPE_MESSAGE | ProtoStream.FIELD_COUNT_SINGLE | 5;
    private static final long GS_HIST = ProtoStream.FIELD_TYPE_MESSAGE | ProtoStream.FIELD_COUNT_REPEATED | 6;
    private static final long GS_TOTAL = ProtoStream.FIELD_TYPE_INT32 | ProtoStream.FIELD_COUNT_SINGLE | 1;
    private static final long GS_JANKY = ProtoStream.FIELD_TYPE_INT32 | ProtoStream.FIELD_COUNT_SINGLE | 2;
    private static final long GS_MS = ProtoStream.FIELD_TYPE_INT32 | ProtoStream.FIELD_COUNT_SINGLE | 1;
    private static final long GS_COUNT = ProtoStream.FIELD_TYPE_INT32 | ProtoStream.FIELD_COUNT_SINGLE | 2;

    private static final String[] JANK_GROUPS = {"sui", "l3", "app"};

    // complete UTC days in [from, todayUtc) not reported yet; all other apps merge into "app"
    @SuppressWarnings("unchecked")
    private static void putJank(JSONObject d, long from, long todayUtc)
            throws IOException, JSONException {
        if (from >= todayUtc) return;
        final long[] frames = new long[3], janky = new long[3];
        final Map<Integer, Long>[] hist = new Map[] {new HashMap<>(), new HashMap<>(), new HashMap<>()};
        final Set<Long> days = new HashSet<>();
        try (InputStream in = dump("graphicsstats", new String[] {"--proto"})) {
            final ProtoInputStream proto = new ProtoInputStream(in);
            while (proto.nextField() != ProtoInputStream.NO_MORE_FIELDS) {
                if (proto.getFieldNumber() != 1) continue;
                final long token = proto.start(GS_STATS);
                String pkg = "";
                long statsStart = 0;
                int total = 0, jank = 0;
                final Map<Integer, Long> h = new HashMap<>();
                while (proto.nextField() != ProtoInputStream.NO_MORE_FIELDS) {
                    switch (proto.getFieldNumber()) {
                        case 1 -> pkg = proto.readString(GS_PACKAGE);
                        case 3 -> statsStart = proto.readLong(GS_START);
                        case 5 -> {
                            final long t = proto.start(GS_SUMMARY);
                            while (proto.nextField() != ProtoInputStream.NO_MORE_FIELDS) {
                                if (proto.getFieldNumber() == 1) total = proto.readInt(GS_TOTAL);
                                else if (proto.getFieldNumber() == 2) jank = proto.readInt(GS_JANKY);
                            }
                            proto.end(t);
                        }
                        case 6 -> {
                            final long t = proto.start(GS_HIST);
                            int ms = 0, count = 0;
                            while (proto.nextField() != ProtoInputStream.NO_MORE_FIELDS) {
                                if (proto.getFieldNumber() == 1) ms = proto.readInt(GS_MS);
                                else if (proto.getFieldNumber() == 2) count = proto.readInt(GS_COUNT);
                            }
                            proto.end(t);
                            if (count > 0) h.merge(ms, (long) count, Long::sum);
                        }
                        default -> { }
                    }
                }
                proto.end(token);
                final long day = statsStart - Math.floorMod(statsStart, DAY);
                if (total <= 0 || day < from || day >= todayUtc) continue;
                final int g = pkg.equals("com.android.systemui") ? 0
                        : pkg.equals("com.android.launcher3") ? 1 : 2;
                days.add(day);
                frames[g] += total;
                janky[g] += jank;
                for (Map.Entry<Integer, Long> e : h.entrySet()) {
                    hist[g].merge(e.getKey(), e.getValue(), Long::sum);
                }
            }
        }
        if (days.isEmpty()) return;
        d.put("jd", days.size());
        for (int g = 0; g < 3; g++) {
            if (frames[g] <= 0) continue;
            d.put("fr_" + JANK_GROUPS[g], (int) Math.min(frames[g], 9_000_000));
            d.put("jk_" + JANK_GROUPS[g], (int) Math.min(janky[g], 9_000_000));
            final int p90 = percentile(hist[g], 0.9);
            if (p90 > 0) d.put("p90_" + JANK_GROUPS[g], p90);
        }
    }

    private static int percentile(Map<Integer, Long> hist, double q) {
        long n = 0;
        for (long c : hist.values()) n += c;
        if (n == 0) return 0;
        final long target = (long) Math.ceil(n * q);
        long seen = 0;
        for (Map.Entry<Integer, Long> e : new TreeMap<>(hist).entrySet()) {
            seen += e.getValue();
            if (seen >= target) return e.getKey();
        }
        return 0;
    }
}
