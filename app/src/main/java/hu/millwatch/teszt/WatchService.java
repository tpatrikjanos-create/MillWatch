package hu.millwatch.teszt;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.*;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.UUID;

/** A háttérben tartja a kapcsolatot az órával. Minden a főszálon fut, kivéve az időjárás letöltését. */
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
public class WatchService extends Service {
    static WatchService live;
    /** A megnyitott felület ezen kapja a változásokat. */
    static Runnable screen;

    private static UUID uuid(String s) { return UUID.fromString("0000" + s + "-0000-1000-8000-00805f9b34fb"); }
    static final UUID SVC = uuid("0af0");
    private static final UUID WRITE = uuid("0af6"), CCCD = uuid("2902");
    private static final UUID[] NOTIFY = {uuid("0af7"), uuid("0af2")};
    private static final long SYNC_EVERY = 20 * 60000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Store store;
    Phone phone;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writer;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private final Proto.Joiner[] joiners = {new Proto.Joiner(), new Proto.Joiner()};
    private boolean writing;
    private int nextNotify, mtu = 23, tries;
    private long lastRx;

    /** nincs, keres (várja, hogy az óra elérhető legyen), kapcsol, parosit, kesz, hiba */
    private String link = "nincs", error = "";
    private boolean quick;   // a felhasználó most párosít, ilyenkor rövid a türelmi idő
    private int battery = -1, slots = 10, lang;
    private boolean charging, syncing, fractional;
    private String firmware = "", callMac = "", face = "";
    private final List<String> faces = new ArrayList<>();
    private List<Proto.Alarm> alarms = new ArrayList<>();
    private final java.util.Set<Integer> known = new java.util.HashSet<>();
    private final ArrayDeque<String> log = new ArrayDeque<>();

    /* ---------- indulás ---------- */
    static void start(Context c) {
        if (Store.get(c).str("mac").isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 31 && c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return;
        try { c.startForegroundService(new Intent(c, WatchService.class)); } catch (RuntimeException ignored) { }
    }

    /** Új óra kiválasztása a felületről. */
    static void pair(Context c, String mac, String name, String oldAuth) {
        Store s = Store.get(c);
        boolean same = mac.equals(s.str("mac"));
        s.set("mac", mac);
        s.set("name", name);
        if (oldAuth.length() == 24) s.set("auth", oldAuth); else if (!same) s.set("auth", "");
        if (live != null) { live.quick = true; live.tries = 0; live.connect(false); } else { s.set("quick", 1); start(c); }
    }

    static void forget(Context c) {
        Store s = Store.get(c);
        s.set("mac", "");
        s.set("auth", "");
        if (live != null) { live.close(); live.link = "nincs"; live.push(); live.stopForeground(STOP_FOREGROUND_REMOVE); live.stopSelf(); }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        live = this;
        store = Store.get(this);
        adapter = ((BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
        phone = new Phone(this, ui, new Phone.Out() {
            @Override public void send(byte[] c) { WatchService.this.send(c); }
            @Override public void changed() { push(); }
        });
        NotificationChannel ch = new NotificationChannel("ora", "Óra kapcsolata", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
        registerReceiver(system, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        IntentFilter time = new IntentFilter(Intent.ACTION_TIME_CHANGED);
        time.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        time.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        registerReceiver(system, time);
        if (NotifyService.live != null) phone.startMedia();
        ui.postDelayed(periodic, SYNC_EVERY);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, status(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(1, status());
        } catch (RuntimeException e) { stopSelf(); return START_NOT_STICKY; }
        if (gatt == null) { quick = store.on("quick", false); store.set("quick", 0); connect(false); }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        live = null;
        ui.removeCallbacksAndMessages(null);
        phone.stopRing();
        phone.stopMedia();
        close();
        unregisterReceiver(system);
        super.onDestroy();
    }

    private final BroadcastReceiver system = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(a)) {
                int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
                if (s == BluetoothAdapter.STATE_ON) connect(true);
                else if (s == BluetoothAdapter.STATE_TURNING_OFF) { close(); link = "keres"; push(); }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(a)) push();
            else if (ready()) send(Proto.time(Calendar.getInstance(), fractional));
        }
    };

    private final Runnable periodic = new Runnable() {
        @Override public void run() { ui.postDelayed(this, SYNC_EVERY); if (ready()) { sync(); weather(false); } }
    };

    private Notification status() {
        String t = "kesz".equals(link) ? "Csatlakozva" + (battery >= 0 ? ", töltöttség " + battery + "%" : "") : "Várom, hogy az óra elérhető legyen";
        return new Notification.Builder(this, "ora").setSmallIcon(R.drawable.ic_stat).setContentTitle(phone.ringing() ? "Itt a telefonod!" : store.str("name"))
                .setContentText(t).setOngoing(true).setShowWhen(false)
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE)).build();
    }

    void push() {
        if (!store.str("mac").isEmpty()) getSystemService(NotificationManager.class).notify(1, status());
        if (screen != null) screen.run();
    }

    private void note(String s) { log.add(s); while (log.size() > 260) log.poll(); }
    String diary() { return String.join("\n", log); }

    /* ---------- kapcsolat ---------- */
    boolean ready() { return "kesz".equals(link); }

    void connect(boolean patient) {
        close();
        String mac = store.str("mac");
        if (mac.isEmpty() || adapter == null || !adapter.isEnabled()) { link = mac.isEmpty() ? "nincs" : "keres"; push(); return; }
        link = patient ? "keres" : "kapcsol";
        if (!patient) error = "";
        push();
        gatt = adapter.getRemoteDevice(mac).connectGatt(this, patient, callback, BluetoothDevice.TRANSPORT_LE);
        if (!patient) ui.postDelayed(giveUp, 25000);
    }

    /** Ha most nem érhető el, türelmesen vár: a rendszer magától kapcsolódik, amint az óra a közelben van. */
    private final Runnable giveUp = () -> {
        if (ready()) return;
        note("Időtúllépés: " + link);
        if (quick) { quick = false; error = "parosit".equals(link) ? "valasz" : "kapcsolat"; }
        connect(true);
    };

    private void close() {
        ui.removeCallbacks(giveUp);
        for (Wait w : new ArrayList<>(waits)) ui.removeCallbacks(w);
        waits.clear();
        queue.clear();
        known.clear();
        writing = false;
        syncing = false;
        writer = null;
        mtu = 23;
        joiners[0] = new Proto.Joiner();
        joiners[1] = new Proto.Joiner();
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        private void on(BluetoothGatt g, Runnable r) { ui.post(() -> { if (g == gatt) r.run(); }); }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int code, int state) {
            on(g, () -> {
                note("Kapcsolat: állapot " + state + ", kód " + code);
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    link = "kapcsol";
                    push();
                    ui.removeCallbacks(giveUp);
                    ui.postDelayed(giveUp, 25000);
                    if (!g.requestMtu(247)) g.discoverServices();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    boolean again = quick && ++tries < 5;
                    if (quick && !again) { quick = false; error = "kapcsolat"; }
                    close();
                    link = "keres";
                    push();
                    ui.postDelayed(() -> { if (gatt == null) connect(!again); }, 1500);
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int size, int code) { on(g, () -> { if (code == 0) mtu = size; if (writer == null) g.discoverServices(); }); }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int code) {
            on(g, () -> {
                if (writer != null) return;
                BluetoothGattService s = g.getService(SVC);
                writer = s == null ? null : s.getCharacteristic(WRITE);
                if (writer == null) {
                    if (code != 0) { giveUp.run(); return; }
                    close();
                    link = "hiba";
                    error = "masik";
                    quick = false;
                    push();
                    return;
                }
                nextNotify = 0;
                enableNext(g);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int code) { on(g, () -> { if (!ready()) enableNext(g); }); }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int code) { on(g, () -> { writing = false; pump(); }); }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v == null) return;
            byte[] copy = v.clone();
            int j = NOTIFY[0].equals(c.getUuid()) ? 0 : 1;
            on(g, () -> { lastRx = SystemClock.elapsedRealtime(); byte[] all = joiners[j].add(copy); if (all != null) receive(all); });
        }
    };

    private void enableNext(BluetoothGatt g) {
        BluetoothGattService s = g.getService(SVC);
        while (s != null && nextNotify < NOTIFY.length) {
            BluetoothGattCharacteristic c = s.getCharacteristic(NOTIFY[nextNotify++]);
            BluetoothGattDescriptor d = c == null ? null : c.getDescriptor(CCCD);
            if (d == null) continue;
            g.setCharacteristicNotification(c, true);
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (g.writeDescriptor(d)) return;
        }
        if (s != null && "kapcsol".equals(link)) login();
    }

    /* ---------- küldés és válaszok ---------- */
    void send(byte[] c) {
        if (writer == null) return;
        int id = Proto.parse(c).id;
        // A párosítás kódja és az értesítések szövege nem kerül a naplóba
        note("> " + (id >> 8 == 4 || id == (0x10000 | Proto.F_NOTIFY) || id == (0x10000 | Proto.F_MUSIC) ? Integer.toHexString(id) + " (" + c.length + " bájt)" : hex(c, 60)));
        queue.addAll(Proto.split(c, Math.max(20, mtu - 3)));
        pump();
    }

    private void pump() {
        if (writing || writer == null || queue.isEmpty()) return;
        boolean fast = (writer.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        writer.setWriteType(fast ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        writer.setValue(queue.peek());
        if (gatt.writeCharacteristic(writer)) { writing = true; queue.poll(); } else ui.postDelayed(this::pump, 60);
    }

    static String hex(byte[] a, int max) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < a.length && i < max; i++) s.append(String.format("%02x ", a[i]));
        return s.append(a.length > max ? "… (" + a.length + " bájt)" : "").toString().trim();
    }

    private interface Done { void on(byte[] body); }

    private final List<Wait> waits = new ArrayList<>();

    /** Várakozás egy válaszra. Null, ha nem jött meg; hosszú adatnál addig vár, amíg csorog. */
    private final class Wait implements Runnable {
        final int[] ids; final Done done; final long ms;
        Wait(Done done, long ms, int... ids) { this.ids = ids; this.done = done; this.ms = ms; waits.add(this); ui.postDelayed(this, ms); }
        @Override public void run() {
            if (SystemClock.elapsedRealtime() - lastRx < 2500 && ids[0] == (0x10000 | Proto.F_HEALTH)) { ui.postDelayed(this, 1500); return; }
            waits.remove(this);
            note("Nem jött válasz: " + Integer.toHexString(ids[0]));
            done.on(null);
        }
    }

    private void ask(byte[] c, long ms, Done d) { new Wait(d, ms, Proto.parse(c).id); send(c); }

    private void receive(byte[] all) {
        Proto.Packet p = Proto.parse(all);
        note("< " + (p.id >> 8 == 4 ? Integer.toHexString(p.id) + " (párosítás)" : p.id == 0x204 ? "204 (címek)" : hex(all, 90)));
        for (Wait w : waits) for (int id : w.ids) if (id == p.id) {
            waits.remove(w);
            ui.removeCallbacks(w);
            w.done.on(p.body);
            return;
        }
        event(p.id, p.body);
    }

    /* ---------- belépés ---------- */
    private void login() {
        link = "parosit";
        push();
        String a = store.str("auth");
        if (a.length() == 24) {
            byte[] k = new byte[12];
            for (int i = 0; i < 12; i++) k[i] = (byte) Integer.parseInt(a.substring(2 * i, 2 * i + 2), 16);
            new Wait(r -> { if (r != null && r.length > 0 && r[0] == 0) enter(); else { store.set("auth", ""); bind(); } }, 6000, 0x405, 0x403);
            send(Proto.auth(k));
        } else bind();
    }

    private void bind() {
        ui.removeCallbacks(giveUp);
        ui.postDelayed(giveUp, 50000);
        new Wait(r -> {
            if (r == null) { enter(); return; }                     // régebbi óra: nem kér párosítást
            if (r.length == 0 || r[0] != 0) { refused(); return; }
            if (r.length < 15) { enter(); return; }
            byte[] k = Proto.answer(java.util.Arrays.copyOfRange(r, 3, 15));
            new Wait(x -> {
                if (x == null || x.length == 0 || x[0] != 0) { refused(); return; }
                store.set("auth", hex(k, 12).replace(" ", ""));
                enter();
            }, 20000, 0x405, 0x403);
            send(Proto.auth(k));
        }, 30000, 0x401);
        send(Proto.bind());
    }

    private void refused() { close(); quick = false; link = "hiba"; error = "elutasit"; push(); }

    private void enter() {
        ask(Proto.b(2, 2), 4000, base -> {
            if (base == null) { giveUp.run(); return; }
            ui.removeCallbacks(giveUp);
            if (base.length > 1 && base[1] > 0) slots = Math.min(10, base[1]);
            quick = false;
            tries = 0;
            error = "";
            link = "kesz";
            push();
            for (int k : new int[]{0x07, 0x04, 0xeb, 0x05, 0xb0}) send(Proto.b(2, k));
            send(Proto.frame(Proto.F_LANGS));
            ui.postDelayed(this::configure, 1800);
        });
    }

    private void configure() {
        if (!ready()) return;
        send(Proto.host());
        send(Proto.time(Calendar.getInstance(), fractional));
        for (String k : new String[]{"lang", "goal", "height", "hr", "wrist", "water", "move"}) apply(k);
        if (store.prefs.contains("bright")) apply("bright");
        send(Proto.findPhone(true));
        send(Proto.musicOn());
        send(Proto.frame(Proto.F_ALARMS_GET, (byte) 0));
        send(Proto.frame(Proto.F_FACES));
        phone.refresh();
        weather(false);
        ui.postDelayed(this::sync, 1500);
    }

    private int age() { return Calendar.getInstance().get(Calendar.YEAR) - store.num("year", 1991); }

    /** Egy beállítás elküldése az órának. */
    void apply(String k) {
        if (!ready()) return;
        switch (k) {
            case "lang": case "h24": send(Proto.units(store.num("lang", lang > 0 ? lang : 2), store.on("h24", true))); break;
            case "goal": send(Proto.goal(store.num("goal", 8000))); break;
            case "height": case "weight": case "sex": case "year":
                if (store.num("height", 0) > 0 && store.num("weight", 0) > 0)
                    send(Proto.user(store.num("height", 175), store.num("weight", 75), store.num("sex", 0) == 1, store.num("year", 1991), System.currentTimeMillis()));
                if (k.equals("year")) send(Proto.pulse(store.on("hr", true), age()));
                break;
            case "hr": send(Proto.pulse(store.on("hr", true), age())); break;
            case "wrist": send(Proto.wrist(store.on("wrist", true))); break;
            case "bright": send(Proto.bright(store.num("bright", 60))); break;
            case "water": case "waterMin": send(Proto.water(store.on("water", false), store.num("waterMin", 90))); break;
            case "move": case "moveMin": send(Proto.move(store.on("move", false), store.num("moveMin", 60))); break;
            default:
        }
    }

    /* ---------- amit az óra magától küld ---------- */
    private void event(int id, byte[] b) {
        switch (id) {
            case 0x205: if (b.length >= 5) { battery = Proto.u8(b, 4); push(); } break;
            case 0x207: fractional = b.length > 1 && (b[1] >> 2 & 1) != 0; break;
            case 0x2eb: if (b.length >= 3) { firmware = b[0] + "." + b[1] + "." + b[2]; push(); } break;
            case 0x2b0: if (b.length > 0 && b[0] > 0 && !store.prefs.contains("bright")) { store.set("bright", b[0]); push(); } break;
            case 0x204: if (b.length >= 12) { StringBuilder m = new StringBuilder(); for (int i = 6; i < 12; i++) m.append(i > 6 ? ":" : "").append(String.format("%02X", b[i])); callMac = m.toString(); push(); } break;
            case 0x740: send(Proto.join(Proto.b(7, 0x40), java.util.Arrays.copyOf(b, Math.min(12, b.length))));
                if (b.length > 2 && b[0] == 0 && b[2] == 1) send(Proto.frame(Proto.F_ALARMS_GET, (byte) 0)); break;
            case 0x702: if (b.length > 0 && b[0] == 1) phone.stopRing(); else phone.startRing(); break;
            case 0x701: if (b.length > 0) phone.key(Proto.u8(b, 0), b.length > 1 ? Proto.u8(b, 1) : 0); break;
            case 0x10000 | Proto.F_LANGS: if (b.length > 1) { lang = Proto.u8(b, 1); push(); } break;
            case 0x10000 | Proto.F_ALARMS_GET: alarms = Proto.readAlarms(b); push(); break;
            case 0x10000 | Proto.F_ALARMS: send(Proto.frame(Proto.F_ALARMS_GET, (byte) 0)); break;
            case 0x10000 | Proto.F_FACE: send(Proto.frame(Proto.F_FACES)); break;
            case 0x10000 | Proto.F_FACES: {
                List<String> f = Proto.readFaces(b);
                if (!f.isEmpty()) { face = f.remove(0); faces.clear(); faces.addAll(f); push(); }
                break;
            }
            default:
        }
    }

    /* ---------- egészségadatok ---------- */
    void sync() {
        if (!ready() || syncing) return;
        syncing = true;
        push();
        send(Proto.b(2, 5));
        ask(Proto.healthTypes(), 5000, r -> step(0));
    }

    private void step(int i) {
        if (!syncing) return;
        if (i >= Proto.TYPES.length) { syncing = false; store.set("synced", (int) (System.currentTimeMillis() / 1000)); push(); return; }
        ask(Proto.health(false, i), 8000, r -> {
            if (r == null || r.length < 1 || r[0] == 1) { step(i + 1); return; }
            try { note("Adat " + Integer.toHexString(Proto.TYPES[i]) + ": " + store.read(r) + " bájt"); }
            catch (RuntimeException e) { note("Hibás adat " + Integer.toHexString(Proto.TYPES[i]) + ": " + e); }
            ask(Proto.health(true, i), 4000, x -> step(i + 1));
        });
    }

    /* ---------- értesítés, hívás ---------- */
    private String plain(String s) { return store.on("fixHu", false) ? s.replace('ő', 'ö').replace('ű', 'ü').replace('Ő', 'Ö').replace('Ű', 'Ü') : s; }

    void notice(int id, String pkg, String app, String title, String text) {
        if (!ready()) return;
        int n = Proto.appId(pkg);
        if (known.add(n)) send(Proto.registerApp(n));
        send(Proto.notify(id, n, plain(app), plain(title), plain(text)));
    }

    void incoming(int id, String who) { if (!callsReady()) notice(id, "hu.millwatch.hivas", "Telefon", "Bejövő hívás", who); }

    private boolean callsReady() {
        try { return !callMac.isEmpty() && adapter.getRemoteDevice(callMac).getBondState() == BluetoothDevice.BOND_BONDED; } catch (IllegalArgumentException e) { return false; }
    }

    /** A hívások hangja külön, hagyományos Bluetooth-kapcsolaton megy. */
    void pairCalls() {
        if (callMac.isEmpty() || callsReady()) return;
        BluetoothDevice d = adapter.getRemoteDevice(callMac);
        try { BluetoothDevice.class.getMethod("createBond", int.class).invoke(d, BluetoothDevice.TRANSPORT_BREDR); } catch (Exception e) { d.createBond(); }
    }

    /* ---------- ébresztők, számlap ---------- */
    void setAlarms(JSONArray in) throws JSONException {
        List<Proto.Alarm> l = new ArrayList<>();
        for (int i = 0; i < slots; i++) {
            Proto.Alarm a = new Proto.Alarm();
            JSONObject o = i < in.length() ? in.getJSONObject(i) : null;
            if (o != null) { a.used = true; a.on = o.getBoolean("on"); a.hour = o.getInt("h"); a.minute = o.getInt("m"); a.days = o.getInt("days"); a.name = plain(o.optString("name")); }
            l.add(a);
        }
        send(Proto.alarms(l));
        send(Proto.frame(Proto.F_ALARMS_GET, (byte) 0));
    }

    void showFace(String f) { send(Proto.showFace(f)); }

    /* ---------- időjárás (Open-Meteo, ingyenes, fiók nélkül) ---------- */
    void weather(boolean now) {
        String city = store.str("city");
        if (city.isEmpty()) return;
        if (!now && System.currentTimeMillis() / 1000 - store.num("wtime", 0) < 3000 && !store.str("weather").isEmpty()) { sendWeather(); return; }
        new Thread(() -> {
            try {
                String at = store.str("cityAt");
                if (at.isEmpty()) {
                    JSONArray r = new JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=hu&name=" + URLEncoder.encode(city, "UTF-8"))).optJSONArray("results");
                    if (r == null || r.length() == 0) { store.set("weather", ""); store.set("cityBad", 1); ui.post(this::push); return; }
                    JSONObject p = r.getJSONObject(0);
                    at = "latitude=" + p.getDouble("latitude") + "&longitude=" + p.getDouble("longitude");
                    store.set("cityAt", at);
                    store.set("city", p.getString("name"));
                }
                String w = get("https://api.open-meteo.com/v1/forecast?" + at + "&timezone=auto&forecast_days=6&current=temperature_2m,relative_humidity_2m,weather_code&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,uv_index_max");
                new JSONObject(w).getJSONObject("current");
                store.set("cityBad", 0);
                store.set("weather", w);
                store.set("wtime", (int) (System.currentTimeMillis() / 1000));
                ui.post(() -> { sendWeather(); push(); });
            } catch (Exception e) { ui.post(() -> note("Időjárás: " + e.getMessage())); }
        }).start();
    }

    private static String get(String url) throws java.io.IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(10000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            return o.toString("UTF-8");
        } finally { c.disconnect(); }
    }

    private void sendWeather() {
        if (!ready()) return;
        try {
            JSONObject o = new JSONObject(store.str("weather")), c = o.getJSONObject("current"), d = o.getJSONObject("daily");
            Proto.Weather w = new Proto.Weather();
            w.city = plain(store.str("city"));
            w.code = Proto.icon(c.getInt("weather_code"));
            w.temp = (int) Math.round(c.getDouble("temperature_2m"));
            w.humidity = c.getInt("relative_humidity_2m");
            JSONArray max = d.getJSONArray("temperature_2m_max"), min = d.getJSONArray("temperature_2m_min"), code = d.getJSONArray("weather_code");
            w.max = (int) Math.round(max.getDouble(0));
            w.min = (int) Math.round(min.getDouble(0));
            w.uv = (int) Math.round(d.getJSONArray("uv_index_max").optDouble(0, 0));
            String up = d.getJSONArray("sunrise").getString(0), down = d.getJSONArray("sunset").getString(0);
            w.sun = new int[]{Integer.parseInt(up.substring(11, 13)), Integer.parseInt(up.substring(14, 16)), Integer.parseInt(down.substring(11, 13)), Integer.parseInt(down.substring(14, 16))};
            w.days = new int[5][];
            for (int i = 0; i < 5; i++) w.days[i] = new int[]{Proto.icon(code.getInt(i + 1)), (int) Math.round(max.getDouble(i + 1)), (int) Math.round(min.getDouble(i + 1))};
            send(Proto.weatherOn());
            send(Proto.weather(w, Calendar.getInstance()));
        } catch (JSONException e) { note("Időjárás: " + e.getMessage()); }
    }

    /* ---------- a felületnek ---------- */
    static JSONObject state(Context c) throws JSONException {
        Store s = Store.get(c);
        WatchService w = live;
        JSONObject o = new JSONObject().put("mac", s.str("mac")).put("name", s.str("name")).put("link", w == null ? "nincs" : w.link)
                .put("synced", s.num("synced", 0)).put("city", s.str("city")).put("cityBad", s.on("cityBad", false));
        String wx = s.str("weather");
        if (!wx.isEmpty()) { JSONObject cur = new JSONObject(wx).getJSONObject("current"); o.put("temp", cur.getDouble("temperature_2m")).put("wcode", Proto.icon(cur.getInt("weather_code"))); }
        JSONObject p = new JSONObject();
        for (java.util.Map.Entry<String, ?> e : s.prefs.getAll().entrySet()) if (e.getValue() instanceof Integer) p.put(e.getKey(), e.getValue());
        o.put("prefs", p);
        String list = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        o.put("listener", list != null && list.contains(c.getPackageName()));
        o.put("free", ((android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(c.getPackageName()));
        String apps = s.str("apps");
        o.put("apps", apps.isEmpty() ? new JSONObject() : new JSONObject(apps));
        if (w == null) return o;
        o.put("error", w.error).put("battery", w.battery).put("firmware", w.firmware).put("syncing", w.syncing).put("lang", s.num("lang", w.lang)).put("ringing", w.phone.ringing())
                .put("face", w.face).put("faces", new JSONArray(w.faces)).put("slots", w.slots).put("canCall", !w.callMac.isEmpty()).put("calls", w.callsReady());
        JSONArray al = new JSONArray();
        for (Proto.Alarm a : w.alarms) if (a.used) al.put(new JSONObject().put("on", a.on).put("h", a.hour).put("m", a.minute).put("days", a.days).put("name", a.name));
        return o.put("alarms", al);
    }
}
