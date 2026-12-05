package com.klipperdash.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Background printer watcher. Polls every printer's Moonraker and posts a notification
 * (optionally with a camera snapshot) when a selected event happens.
 * Config comes from the web UI via KlipperBridge.saveConfig().
 */
public class PrinterMonitorService extends Service {

    static final String PREFS = "cfg";
    static final String CH_EVENTS = "events";
    static final String CH_MONITOR = "status";
    private static final int ONGOING_ID = 1;

    private volatile boolean running;
    private Thread worker;
    private final Map<String, PState> states = new java.util.LinkedHashMap<>();

    /** What we remember about one printer between polls. */
    private static class PState {
        String state;               // last print_stats.state
        boolean sawFirstLayer, firstLayerSent;
        int layer2Count;            // consecutive polls on layer >= 2 (filters out z-hops)
        int lastLayer = -1;         // layer at the previous successful poll (-1 after a connection gap)
        String jobFile = "";        // file of the current job, to reset per-job flags
        String metaFile;            // file whose metadata we have
        double flh, lh;             // first layer height, layer height from Moonraker metadata
        double est;                 // slicer estimated print time (s)
        long gStart, gEnd;          // G-code body byte range (metadata)
        double slStart = -1;        // print_duration when the G-code body started (after PRINT_START)
        String slFile = "";
        String status = "";         // line for the ongoing status notification
        int progress = -1;          // 0..100 while printing
        boolean hasExc;             // printer has exception_manager (Snapmaker)
        String lastAlert = "";      // last alert text already notified
        double lastLayerZ = -1;     // Z of the final layer (to catch the frame before the bed drops)
        Bitmap lastFrame;           // snapshot taken during the final layer
        List<String> sensors;       // filament sensor object names (null = not discovered yet)
        Map<String, Boolean> detected = new HashMap<>();
    }

    // ---------------------------------------------------------------- lifecycle

    static void sync(Context ctx) {
        JSONObject cfg = loadConfig(ctx);
        boolean on = cfg != null && cfg.optJSONObject("notif") != null
                && cfg.optJSONObject("notif").optBoolean("on")
                && cfg.optJSONArray("printers") != null && cfg.optJSONArray("printers").length() > 0;
        Intent i = new Intent(ctx, PrinterMonitorService.class);
        if (on) {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } else ctx.stopService(i);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createChannels(this);
        Notification n = statusNotification();
        if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(ONGOING_ID, n);

        if (!running) {
            running = true;
            worker = new Thread(this::loop, "printer-monitor");
            worker.start();
        }
        return START_STICKY;
    }

    private String lastStatus = null;

    /** Ongoing notification: one line per printer, progress bar for the printing one. */
    private Notification statusNotification() {
        List<String> lines = new ArrayList<>();
        int prog = -1;
        String title = null;
        synchronized (states) {
            for (PState st : states.values()) {
                if (!st.status.isEmpty()) lines.add(st.status);
                if (st.progress >= 0 && prog < 0) { prog = st.progress; title = st.status; }
            }
        }
        if (title == null) title = lines.isEmpty() ? tr(this, "Connecting to printers…", "Kapcsolódás a nyomtatókhoz…") : lines.get(0);
        Notification.Builder b = new Notification.Builder(this, CH_MONITOR)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentIntent(openApp(this))
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(true);
        if (lines.size() > 1) {
            Notification.InboxStyle in = new Notification.InboxStyle();
            for (String l : lines) in.addLine(l);
            b.setStyle(in);
        }
        if (prog >= 0) b.setProgress(100, prog, false);
        return b.build();
    }

    private void updateStatus() {
        StringBuilder key = new StringBuilder();
        synchronized (states) { for (PState st : states.values()) key.append(st.status).append(st.progress); }
        if (key.toString().equals(lastStatus)) return;
        lastStatus = key.toString();
        getSystemService(NotificationManager.class).notify(ONGOING_ID, statusNotification());
    }

    static String fmtTime(long s) {
        long h = s / 3600, m = (s % 3600) / 60;
        return h > 0 ? h + "h " + m + "m" : m + "m";
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------------------------------------------------------------- polling

    private void loop() {
        while (running) {
            boolean anyPrinting = false;
            JSONObject cfg = loadConfig(this);
            if (cfg == null) break;
            JSONArray printers = cfg.optJSONArray("printers");
            JSONObject notif = cfg.optJSONObject("notif");
            if (printers == null || notif == null || !notif.optBoolean("on")) break;
            java.util.Set<String> urls = new java.util.HashSet<>();
            for (int i = 0; i < printers.length(); i++) urls.add(printers.optJSONObject(i).optString("url"));
            synchronized (states) { states.keySet().retainAll(urls); } // forget removed printers

            for (int i = 0; i < printers.length(); i++) {
                JSONObject p = printers.optJSONObject(i);
                if (p == null) continue;
                try {
                    if (check(p, notif)) anyPrinting = true;
                } catch (Exception e) {
                    PState st = states.get(p.optString("url"));
                    if (st != null) {
                        st.sensors = null; // rediscover after reconnect
                        st.lastLayer = -1; // connection gap: don't report stale first-layer events
                        st.status = p.optString("name") + " · " + tr(this, "offline", "nem elérhető");
                        st.progress = -1;
                    }
                }
            }
            updateStatus();
            try { Thread.sleep(anyPrinting ? 5000 : 15000); } catch (InterruptedException e) { break; }
        }
        stopSelf();
    }

    /** Polls one printer, fires notifications. Returns true while it is printing. */
    private boolean check(JSONObject p, JSONObject notif) throws Exception {
        String base = p.optString("url");
        PState st = states.get(base);
        if (st == null) { st = new PState(); synchronized (states) { states.put(base, st); } }

        if (st.sensors == null) {
            JSONArray objs = getJson(base + "/printer/objects/list").getJSONObject("result").getJSONArray("objects");
            st.sensors = new ArrayList<>();
            for (int i = 0; i < objs.length(); i++) {
                String o = objs.getString(i);
                if (o.startsWith("filament_switch_sensor ") || o.startsWith("filament_motion_sensor ")) st.sensors.add(o);
                if (o.equals("exception_manager")) st.hasExc = true;
            }
        }
        StringBuilder q = new StringBuilder("print_stats&webhooks&virtual_sdcard&gcode_move");
        if (st.hasExc) q.append("&exception_manager");
        for (String s : st.sensors) q.append('&').append(URLEncoder.encode(s, "UTF-8").replace("+", "%20"));
        JSONObject d = getJson(base + "/printer/objects/query?" + q).getJSONObject("result").getJSONObject("status");

        JSONObject ps = d.optJSONObject("print_stats");
        String now = ps != null ? ps.optString("state", "standby") : "standby";
        String wh = d.optJSONObject("webhooks") != null ? d.optJSONObject("webhooks").optString("state", "ready") : "ready";
        if ("shutdown".equals(wh) || "error".equals(wh)) now = "error";
        String file = ps != null ? ps.optString("filename", "") : "";
        JSONObject info = ps != null ? ps.optJSONObject("info") : null;
        int layer = info != null ? info.optInt("current_layer", 0) : 0;
        // The slicer reports layers (SET_PRINT_STATS_INFO): trust it. Layer stays 0 during PRINT_START (bed mesh, purge).
        boolean exactLayers = info != null && info.optInt("total_layer", 0) > 0;
        boolean extruding = ps != null && ps.optDouble("filament_used", 0) > 0;
        if (!file.isEmpty() && !file.equals(st.metaFile)) {
            // file metadata: slicer time estimate + layer heights
            try {
                JSONObject m = getJson(base + "/server/files/metadata?filename=" + URLEncoder.encode(file, "UTF-8").replace("+", "%20")).getJSONObject("result");
                st.flh = m.optDouble("first_layer_height", 0);
                st.lh = m.optDouble("layer_height", 0);
                st.est = m.optDouble("estimated_time", 0);
                st.gStart = m.optLong("gcode_start_byte", 0); st.gEnd = m.optLong("gcode_end_byte", 0);
            } catch (Exception e) { st.flh = 0; st.lh = 0; st.est = 0; st.gStart = 0; st.gEnd = 0; }
            st.metaFile = file;
        }
        if (!exactLayers && extruding && !file.isEmpty() && ("printing".equals(now) || "paused".equals(now))) {
            // No layer info from the slicer: work it out from Z and the file's layer heights.
            JSONObject gm = d.optJSONObject("gcode_move");
            JSONArray pos = gm != null ? gm.optJSONArray("gcode_position") : null;
            if (pos != null && st.flh > 0 && st.lh > 0) {
                double z = pos.optDouble(2, 0);
                layer = Math.max(1, (int) Math.ceil((z - st.flh) / st.lh + 1 - 1e-3));
            }
        }
        double progress = d.optJSONObject("virtual_sdcard") != null ? d.optJSONObject("virtual_sdcard").optDouble("progress", 0) : 0;
        double duration = ps != null ? ps.optDouble("print_duration", 0) : 0;
        boolean act = "printing".equals(now) || "paused".equals(now);
        if (!act || !file.equals(st.slFile)) { st.slFile = file; st.slStart = -1; }
        if (act && st.slStart < 0 && st.est > 0) {
            // Slicer time starts once Klipper moves on through the file, i.e. after PRINT_START (heating, mesh, priming) has returned.
            JSONObject vs = d.optJSONObject("virtual_sdcard");
            double fp = vs != null ? vs.optDouble("file_position", 0) : 0;
            long span = st.gEnd - st.gStart;
            double body = span > 0 ? Math.min(1, Math.max(0, (fp - st.gStart) / span)) : progress;
            if (span > 0 ? fp - st.gStart > 8192 : progress > 0.002) st.slStart = Math.max(0, duration - body * st.est);
        }
        String prev = st.state;
        String name = p.optString("name", base);

        if (prev != null) {
            boolean wasActive = "printing".equals(prev) || "paused".equals(prev);
            if ("printing".equals(now) && !wasActive) { st.sawFirstLayer = false; st.firstLayerSent = false; st.lastLayerZ = -1; st.lastFrame = null; }

            if (wasActive && "complete".equals(now)) {
                fire(p, notif, "done", name, tr(this, "Print done", "Nyomtatás kész"), file, st.lastFrame);
                st.lastFrame = null; st.lastLayerZ = -1;
            }
            if ("printing".equals(prev) && "paused".equals(now))
                fire(p, notif, "paused", name, tr(this, "Print paused", "Nyomtatás szüneteltetve"), file, null);
            if (!"error".equals(prev) && "error".equals(now))
                fire(p, notif, "error", name, tr(this, "Printer error", "Nyomtató hiba"), file, null);
            if (wasActive && "cancelled".equals(now))
                fire(p, notif, "error", name, tr(this, "Print cancelled", "Nyomtatás megszakítva"), file, null);
        }

        // new job (other file) = fresh per-job flags, even if a state change was missed while offline
        if (!file.isEmpty() && !file.equals(st.jobFile)) {
            st.jobFile = file; st.sawFirstLayer = false; st.firstLayerSent = false; st.layer2Count = 0;
        }
        if ("printing".equals(now)) {
            if (layer == 1) { st.sawFirstLayer = true; st.layer2Count = 0; }
            if (layer >= 2) st.layer2Count++;
            // only right at the layer 1 -> 2 change, seen without a connection gap;
            // after reconnecting mid-print (e.g. at layer 30) the event is stale and is skipped
            boolean fresh = st.lastLayer >= 1 && layer <= 3;
            if (st.sawFirstLayer && fresh && st.layer2Count >= (exactLayers ? 1 : 2) && !st.firstLayerSent) {
                st.firstLayerSent = true;
                fire(p, notif, "first_layer", name, tr(this, "First layer done", "Első réteg kész"), file, null);
            }
            if (layer > 3) st.firstLayerSent = true; // past the point: never send late
        }
        st.lastLayer = layer;

        // printer alerts: AI defect detection, filament tangle and other errors (Snapmaker exception info)
        String alert = alertText(ps != null ? ps.opt("exception") : null);
        if (alert.isEmpty() && d.optJSONObject("exception_manager") != null) {
            JSONArray ex = d.optJSONObject("exception_manager").optJSONArray("exceptions");
            if (ex != null && ex.length() > 0) alert = alertText(ex.opt(0));
        }
        if (!alert.isEmpty() && !alert.equals(st.lastAlert))
            fire(p, notif, "alert", name, tr(this, "Printer alert", "Nyomtató riasztás") + ": " + alert, file, null);
        st.lastAlert = alert;

        // print done image: keep a frame from the final layer, before PRINT_END lowers the bed
        int totalLayer = ps != null && ps.optJSONObject("info") != null ? ps.optJSONObject("info").optInt("total_layer", 0) : 0;
        JSONObject gm2 = d.optJSONObject("gcode_move");
        JSONArray pos2 = gm2 != null ? gm2.optJSONArray("gcode_position") : null;
        double zNow = pos2 != null ? pos2.optDouble(2, 0) : 0;
        boolean finalPart = (totalLayer > 0 && layer >= totalLayer) || progress >= 0.985;
        if ("printing".equals(now) && finalPart && wantsImage(notif, "done")) {
            if (st.lastLayerZ < 0 || zNow < st.lastLayerZ) st.lastLayerZ = zNow;
            if (zNow <= st.lastLayerZ + 1.5) { Bitmap f = snapshot(p); if (f != null) st.lastFrame = f; }
        }

        // status line for the ongoing notification
        boolean active = "printing".equals(now) || "paused".equals(now);
        if (active) {
            int pct = (int) Math.round(progress * 100);
            double remS = st.est > 0 ? (st.slStart < 0 ? st.est : Math.max(0, st.est - (duration - st.slStart))) : -1;
            double remC = progress > 0.01 ? duration / progress - duration : -1;
            double rem = remS > 0 ? remS : remC; // slicer estimate; calculated once the slicer one runs out
            String eta = rem >= 0 ? " · " + fmtTime((long) rem) + " " + tr(this, "left", "van hátra")
                    + " · ETA " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(System.currentTimeMillis() + (long) rem * 1000)) : "";
            String what = "paused".equals(now) ? tr(this, "Paused", "Szünetel") : tr(this, "Printing", "Nyomtat");
            st.status = name + " · " + what + " " + pct + "%" + eta;
            st.progress = pct;
        } else {
            String label;
            switch (now) {
                case "complete": label = tr(this, "Print done", "Kész"); break;
                case "cancelled": label = tr(this, "Cancelled", "Megszakítva"); break;
                case "error": label = tr(this, "Error", "Hiba"); break;
                default: label = tr(this, "Ready", "Készenlét");
            }
            st.status = name + " · " + label;
            st.progress = -1;
        }

        for (String s : st.sensors) {
            JSONObject so = d.optJSONObject(s);
            if (so == null || !so.optBoolean("enabled", true)) continue;
            boolean det = so.optBoolean("filament_detected", true);
            Boolean was = st.detected.get(s);
            // only while printing (or the poll that sees the runout pause) – not when swapping filament between prints
            boolean printingNow = "printing".equals(now) || ("printing".equals(prev) && "paused".equals(now));
            if (was != null && was && !det && printingNow)
                fire(p, notif, "runout", name, tr(this, "Filament runout", "Kifogyott a filament"), file, null);
            st.detected.put(s, det);
        }

        st.state = now;
        return "printing".equals(now) || "paused".equals(now);
    }

    private void fire(JSONObject p, JSONObject notif, String ev, String title, String text, String file, Bitmap frame) {
        JSONObject e = notif.optJSONObject("ev") != null ? notif.optJSONObject("ev").optJSONObject(ev) : null;
        if (e == null || !e.optBoolean("on")) return;
        post(this, p, title + " – " + text, file, e.optBoolean("img"), frame);
    }

    private static boolean wantsImage(JSONObject notif, String ev) {
        JSONObject e = notif.optJSONObject("ev") != null ? notif.optJSONObject("ev").optJSONObject(ev) : null;
        return e != null && e.optBoolean("on") && e.optBoolean("img");
    }

    /** Readable text from print_stats.exception / exception_manager entries. */
    static String alertText(Object o) {
        if (o == null || o == JSONObject.NULL) return "";
        if (o instanceof String) return ((String) o).trim();
        if (o instanceof JSONObject) {
            JSONObject e = (JSONObject) o;
            if (e.length() == 0) return "";
            for (String k : new String[]{"message", "msg", "reason", "description", "name"}) {
                String v = e.optString(k, "");
                if (!v.isEmpty()) return v;
            }
            if (e.has("code")) return "Code " + e.opt("code");
            String j = e.toString();
            return j.length() > 160 ? j.substring(0, 160) : j;
        }
        return String.valueOf(o);
    }

    // ---------------------------------------------------------------- helpers (also used by the test button)

    static void post(Context ctx, JSONObject p, String title, String text, boolean withImage) {
        post(ctx, p, title, text, withImage, null);
    }

    static void post(Context ctx, JSONObject p, String title, String text, boolean withImage, Bitmap frame) {
        createChannels(ctx);
        Notification.Builder b = new Notification.Builder(ctx, CH_EVENTS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(openApp(ctx));
        if (withImage) {
            Bitmap bmp = frame != null ? frame : snapshot(p);
            if (bmp == null && text != null && text.startsWith("#test")) b.setContentText(tr(ctx, "No camera image – set the snapshot URL in the printer settings", "Nincs kamerakép – add meg a snapshot címet a nyomtató beállításaiban"));
            else if (text != null && text.startsWith("#test")) b.setContentText(tr(ctx, "Notifications and camera image are working", "Az értesítés és a kamerakép működik"));
            if (bmp != null) {
                b.setLargeIcon(bmp);
                b.setStyle(new Notification.BigPictureStyle().bigPicture(bmp).bigLargeIcon((Bitmap) null));
            }
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.notify((int) (System.currentTimeMillis() & 0x7fffffff), b.build());
    }

    /** Candidate snapshot URLs, best first. */
    static List<String> snapshotUrls(JSONObject p) {
        List<String> out = new ArrayList<>();
        String base = p.optString("url");
        String snap = p.optString("snap", "");
        String cam = p.optString("cam", "none");
        if (!snap.isEmpty()) { out.add(abs(base, snap)); return out; }
        if ("go2rtc".equals(cam)) {
            String u = abs(base, p.optString("camUrl", ""));
            String src = p.optString("camSrc", "");
            if (src.isEmpty()) src = "printer";
            try { src = URLEncoder.encode(src, "UTF-8"); } catch (Exception ignored) { }
            out.add(u.replace("/api/webrtc", "/api/frame.jpeg") + "?src=" + src);
            return out;
        }
        // Ask Moonraker how the webcam is configured (works for Crowsnest, paxx12 U1 firmware, etc.)
        try {
            JSONArray cams = getJson(base + "/server/webcams/list").getJSONObject("result").getJSONArray("webcams");
            for (int i = 0; i < cams.length(); i++) {
                JSONObject c = cams.getJSONObject(i);
                String su = c.optString("snapshot_url", "");
                if (c.optBoolean("enabled", true) && !su.isEmpty()) out.add(abs(base, su));
            }
        } catch (Exception ignored) { }
        out.add(base + "/webcam/snapshot.jpg");
        out.add(base + "/webcam/?action=snapshot");
        out.add(base + "/webcam/snapshot");
        return out;
    }

    static String abs(String base, String u) {
        if (u.startsWith("http")) return u.replace("://localhost", "://" + Uri_host(base)).replace("://127.0.0.1", "://" + Uri_host(base));
        return base + (u.startsWith("/") ? "" : "/") + u;
    }

    static String Uri_host(String base) {
        try { return new URL(base).getHost(); } catch (Exception e) { return "localhost"; }
    }

    static Bitmap snapshot(JSONObject p) {
        for (String url : snapshotUrls(p)) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(8000);
                try (InputStream in = c.getInputStream()) {
                    Bitmap b = BitmapFactory.decodeStream(in);
                    if (b != null) return b;
                } finally { c.disconnect(); }
            } catch (Exception ignored) { }
        }
        return null;
    }

    static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(6000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(out.toString("UTF-8"));
        } finally { c.disconnect(); }
    }

    static JSONObject loadConfig(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        try { return new JSONObject(sp.getString("json", "{}")); } catch (Exception e) { return null; }
    }

    static String tr(Context ctx, String en, String hu) {
        JSONObject cfg = loadConfig(ctx);
        return cfg != null && "hu".equals(cfg.optString("lang")) ? hu : en;
    }

    static PendingIntent openApp(Context ctx) {
        Intent i = new Intent(ctx, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static void createChannels(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_EVENTS,
                tr(ctx, "Printer events", "Nyomtató események"), NotificationManager.IMPORTANCE_HIGH));
        nm.deleteNotificationChannel("monitor"); // old channel from v1.1
        NotificationChannel m = new NotificationChannel(CH_MONITOR,
                tr(ctx, "Print status", "Nyomtatás állapota"), NotificationManager.IMPORTANCE_LOW);
        m.setShowBadge(false);
        nm.createNotificationChannel(m);
    }
}
