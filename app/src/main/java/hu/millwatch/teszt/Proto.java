/* MillWatch. A VeryFit (IDO) óraprotokoll csomagjai.
   A formátumok a Gadgetbridge VeryFit-támogatásából származnak (AGPL-3.0), ezért ez a program is AGPL-3.0. */
package hu.millwatch.teszt;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

final class Proto {
    private Proto() { }

    static final int ON = 0xaa, OFF = 0x55;
    static final int F_WEATHER = 0x3a, F_MUSIC = 0x0a, F_ALARMS = 0x0e, F_ALARMS_GET = 0x0f, F_APPS = 0x3c, F_FACE = 0x08,
            F_FACES = 0x31, F_NOTIFY = 0x60, F_HEALTH = 0x04, F_HEALTH_TYPES = 0x05, F_LANGS = 0x15;
    private static int seq;

    /* ---------- csomagok ---------- */
    static byte[] b(int... v) { byte[] r = new byte[v.length]; for (int i = 0; i < v.length; i++) r[i] = (byte) v[i]; return r; }

    static byte[] join(byte[] a, byte[] c) { byte[] r = Arrays.copyOf(a, a.length + c.length); System.arraycopy(c, 0, r, a.length, c.length); return r; }

    static int crc16(byte[] d, int from, int len) {
        int c = 0xffff;
        for (int i = from; i < from + len; i++) {
            c = ((c >>> 8) | (c << 8)) & 0xffff;
            c ^= d[i] & 0xff;
            c ^= (c & 0xff) >>> 4;
            c ^= (c << 12) & 0xffff;
            c ^= (c & 0xff) << 5;
            c &= 0xffff;
        }
        return c;
    }

    static byte[] frame(int cmd, byte... body) { seq = (seq + 1) & 0xffff; return frame(cmd, seq, body); }

    static byte[] frame(int cmd, int n, byte[] body) {
        int len = 11 + body.length;
        byte[] f = new byte[14 + body.length];
        System.arraycopy(b(0x33, 0xda, 0xad, 0xda, 0xad, 1, len, len >> 8, cmd, cmd >> 8, n, n >> 8), 0, f, 0, 12);
        System.arraycopy(body, 0, f, 12, body.length);
        int c = crc16(f, 1, f.length - 3);
        f[f.length - 2] = (byte) c;
        f[f.length - 1] = (byte) (c >> 8);
        return f;
    }

    /** A hosszú keret darabokban megy, mindegyik elején ott a jelölő. */
    static List<byte[]> split(byte[] c, int max) {
        List<byte[]> out = new ArrayList<>();
        if (c.length <= max) { out.add(c); return out; }
        for (int at = 1; at < c.length; at += max - 1) {
            int n = Math.min(max - 1, c.length - at);
            byte[] p = new byte[n + 1];
            p[0] = 0x33;
            System.arraycopy(c, at, p, 1, n);
            out.add(p);
        }
        return out;
    }

    static boolean framed(byte[] d) {
        return d.length >= 12 && d[0] == 0x33 && d[1] == (byte) 0xda && d[2] == (byte) 0xad && d[3] == (byte) 0xda && d[4] == (byte) 0xad;
    }

    /** Összerakja a darabokban érkező kereteket. Null, amíg nincs meg az egész. */
    static final class Joiner {
        private ByteArrayOutputStream part;
        private int need;

        byte[] add(byte[] v) {
            if (part != null) {
                if (v.length == 0 || v[0] != 0x33) return v;
                if (!framed(v)) {
                    part.write(v, 1, v.length - 1);
                    if (part.size() < need) return null;
                    byte[] all = part.toByteArray();
                    part = null;
                    return all;
                }
                part = null;
            }
            if (!framed(v)) return v;
            need = u16(v, 6) + 3;
            if (v.length >= need) return v;
            part = new ByteArrayOutputStream();
            part.write(v, 0, v.length);
            return null;
        }
    }

    static final class Packet {
        /** Keretesnél 0x10000 | parancs, rövidnél csoport << 8 | kulcs. */
        int id = -1;
        byte[] body = new byte[0];
    }

    static Packet parse(byte[] d) {
        Packet p = new Packet();
        if (d.length < 2) return p;
        if (framed(d)) {
            int end = Math.min(d.length, u16(d, 6) + 3) - 2;
            p.id = 0x10000 | u16(d, 8);
            if (end > 12) p.body = Arrays.copyOfRange(d, 12, end);
        } else {
            p.id = (d[0] & 0xff) << 8 | d[1] & 0xff;
            p.body = Arrays.copyOfRange(d, 2, d.length);
        }
        return p;
    }

    static int u8(byte[] d, int i) { return d[i] & 0xff; }
    static int u16(byte[] d, int i) { return u8(d, i) | u8(d, i + 1) << 8; }
    static long u32(byte[] d, int i) { return u16(d, i) | (long) u16(d, i + 2) << 16; }

    /** Levágja a szöveget úgy, hogy ne vágjon ketté betűt. */
    static byte[] utf(String s, int max) {
        byte[] a = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        if (a.length <= max) return a;
        int n = max;
        while (n > 0 && (a[n] & 0xc0) == 0x80) n--;
        return Arrays.copyOf(a, n);
    }

    static String text(byte[] d, int at, int max) {
        int end = at;
        while (end < d.length && end < at + max && d[end] != 0) end++;
        return at >= d.length ? "" : new String(d, at, end - at, StandardCharsets.UTF_8);
    }

    /* ---------- párosítás ---------- */
    static byte[] bind() { return b(4, 1, 2, 2, 1, 3); }

    static byte[] answer(byte[] challenge) {
        byte[] r = new byte[12];
        for (int i = 0; i < 6; i++) { r[i] = challenge[i + 6]; r[i + 6] = (byte) (challenge[i] ^ challenge[i + 6]); }
        return r;
    }

    static byte[] auth(byte[] answer) { return join(b(4, 5, 12, 0), answer); }

    /* ---------- beállítások ---------- */
    static byte[] time(Calendar c) {
        ByteBuffer o = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        o.put(b(3, 1)).putShort((short) c.get(Calendar.YEAR)).put((byte) (c.get(Calendar.MONTH) + 1)).put((byte) c.get(Calendar.DAY_OF_MONTH))
                .put((byte) c.get(Calendar.HOUR_OF_DAY)).put((byte) c.get(Calendar.MINUTE)).put((byte) c.get(Calendar.SECOND))
                .put((byte) ((c.get(Calendar.DAY_OF_WEEK) + 5) % 7)).putInt(0);
        return o.array();   // az időzóna a végén: timeZone()
    }

    static byte[] time(Calendar c, boolean fractional) {
        int ms = c.getTimeZone().getOffset(c.getTimeInMillis());
        int z = fractional ? ms / 36000 : ms / 3600000;
        if (z < 0) z = (fractional ? 1200 : 12) - z;
        byte[] t = time(c);
        t[14] = (byte) z;
        t[15] = (byte) (z >> 8);
        return t;
    }

    static byte[] units(int lang, boolean h24) { return b(3, 0x11, 1, 1, 1, 0x4b, lang, h24 ? 1 : 2, 0, 0, 1, 1, 0, 0, 1); }

    static byte[] goal(int steps) { return b(3, 3, 0, steps, steps >> 8, steps >> 16, steps >> 24, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0); }

    static byte[] user(int cm, int kg, boolean female, int year, long now) {
        ByteBuffer o = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN);
        o.put(b(3, 0x10, cm)).putShort((short) (kg * 100)).put((byte) (female ? 1 : 0)).putShort((short) year).put((byte) 1).put((byte) 1)
                .putInt((int) (now / 1000)).put((byte) 2);
        return o.array();
    }

    private static int on(boolean v) { return v ? ON : OFF; }

    static byte[] host() { return b(3, 0x23, 2, 0); }
    static byte[] findPhone(boolean v) { return b(3, 0x26, on(v), 0, 0, 0); }
    static byte[] musicOn() { return b(3, 0x2a, ON, OFF); }
    static byte[] wrist(boolean v) { return b(3, 0x28, on(v), 5, 1, 0, 0, 23, 59); }
    static byte[] bright(int level) { return b(3, 0x32, Math.max(1, Math.min(5, Math.round(level / 20f))) * 20, 1, 0, 1, 22, 0, 7, 0, 0x14, 6); }
    static byte[] move(boolean v, int min) { return b(3, 0x47, v ? 1 : 0, min, min >> 8, 8, 0, 20, 0, 0x7f, 0, 1, 1, 12, 0, 14, 0); }
    static byte[] water(boolean v, int min) { return b(3, 0x60, v ? 1 : 0, 8, 0, 21, 0, 0x7f, min, 0, 1, 12, 0, 14, 0); }

    static byte[] pulse(boolean v, int age) {
        int m = 220 - age;
        return b(3, 0x24, m * 60 / 100, m * 70 / 100, m * 90 / 100, m, m / 2, m * 60 / 100, m * 70 / 100, m * 80 / 100, m * 90 / 100,
                0x14, v ? 1 : 0, 1, 0, 0, 23, 59);
    }

    static byte[] findWatch() { return b(6, 4, 0, 0, 0, 0); }

    /* ---------- értesítés ---------- */
    static byte[] registerApp(int app) { return frame(F_APPS, b(0, 0, 0, 1, 0, 1, app, app >> 8, 1, 1)); }

    static byte[] notify(int id, int app, String source, String title, String body) {
        byte[] s = utf(source, 30), t = utf(title, 60), x = utf(body, 240);
        ByteBuffer o = ByteBuffer.allocate(19 + s.length + t.length + x.length).order(ByteOrder.LITTLE_ENDIAN);
        o.put(b(1, 1, 0, 1)).putShort((short) app).putInt(id).putInt(t.length).putShort((short) x.length).put(b(1, s.length, 1)).put(s).put(t).put(x);
        return frame(F_NOTIFY, o.array());
    }

    static int appId(String pkg) { return Math.abs(pkg.hashCode() % 0x7ffe) + 1; }

    /* ---------- ébresztők ---------- */
    static final class Alarm {
        boolean used, on;
        int hour, minute, days;   // days: 1 = hétfő ... 64 = vasárnap
        String name = "";
    }

    static byte[] alarms(List<Alarm> list) {
        byte[] o = new byte[2 + 34 * list.size()];
        o[1] = (byte) list.size();
        for (int i = 0; i < list.size(); i++) {
            Alarm a = list.get(i);
            int at = 2 + 34 * i;
            o[at] = (byte) (i + 1);
            o[at + 1] = (byte) (a.used ? OFF : ON);   // itt fordítva: 55 = foglalt, AA = üres
            o[at + 7] = 10;
            o[at + 9] = 3;
            if (!a.used) continue;
            o[at + 3] = (byte) a.hour;
            o[at + 4] = (byte) a.minute;
            o[at + 5] = (byte) ((a.days & 0x7f) << 1 | (a.on ? 1 : 0));
            byte[] n = utf(a.name, 24);
            System.arraycopy(n, 0, o, at + 10, n.length);
        }
        return frame(F_ALARMS, o);
    }

    static List<Alarm> readAlarms(byte[] p) {
        List<Alarm> l = new ArrayList<>();
        for (int at = 2; at + 34 <= p.length; at += 34) {
            Alarm a = new Alarm();
            a.used = u8(p, at + 1) == OFF;
            if (a.used) { a.hour = u8(p, at + 3); a.minute = u8(p, at + 4); a.on = (p[at + 5] & 1) != 0; a.days = u8(p, at + 5) >> 1; a.name = text(p, at + 10, 24); }
            l.add(a);
        }
        return l;
    }

    /* ---------- számlapok ---------- */
    /** Az első elem a most látható számlap, utána az összes. */
    static List<String> readFaces(byte[] p) {
        List<String> l = new ArrayList<>();
        if (p.length < 63) return l;
        l.add(text(p, 5, 30));
        for (int i = 0, at = 63; i < u8(p, 62) && at + 40 <= p.length; i++, at += 40) { String f = text(p, at + 10, 30); if (!f.isEmpty()) l.add(f); }
        return l;
    }

    static byte[] showFace(String file) { byte[] o = new byte[31]; o[0] = 1; byte[] n = utf(file, 30); System.arraycopy(n, 0, o, 1, n.length); return frame(F_FACE, o); }

    /* ---------- zene ---------- */
    static byte[] music(String track, String artist, boolean playing, int pos, int length, int volume) {
        byte[] o = new byte[139];
        if (track == null) { o[0] = 3; return frame(F_MUSIC, o); }
        o[0] = (byte) (playing ? 1 : 2);
        put16(o, 1, pos);
        put16(o, 3, length);
        byte[] t = utf(track, 64), a = utf(artist, 64);
        put16(o, 5, t.length);
        System.arraycopy(t, 0, o, 7, t.length);
        o[71] = 15;
        o[72] = (byte) volume;
        put16(o, 73, a.length);
        System.arraycopy(a, 0, o, 75, a.length);
        return frame(F_MUSIC, o);
    }

    private static void put16(byte[] o, int at, int v) { v = Math.max(0, Math.min(0xffff, v)); o[at] = (byte) v; o[at + 1] = (byte) (v >> 8); }

    /* ---------- időjárás ---------- */
    static final class Weather {
        String city = "";
        int code, temp, max, min, humidity, uv;          // code: az óra ikonkódja
        int[] sun = new int[4];                          // napkelte óra, perc, napnyugta óra, perc
        int[][] days = new int[0][];                     // {ikon, max, min}, holnaptól
    }

    static byte[] weatherOn() { return b(3, 0x2d, ON, 0, 0, 0); }

    static byte[] weather(Weather w, Calendar now) {
        byte[] name = utf(w.city, 29), o = new byte[201 + name.length];
        int h = now.get(Calendar.HOUR_OF_DAY), mins = h * 60 + now.get(Calendar.MINUTE);
        boolean day = mins >= w.sun[0] * 60 + w.sun[1] && mins < w.sun[2] * 60 + w.sun[3];
        int icon = day ? w.code : w.code == 1 ? 11 : w.code == 2 ? 12 : w.code;
        System.arraycopy(b(3, now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH), h, now.get(Calendar.MINUTE), now.get(Calendar.SECOND),
                (now.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1, icon, w.temp + 100, w.max + 100, w.min + 100), 0, o, 0, 11);
        o[15] = (byte) w.humidity;
        o[16] = (byte) w.uv;
        System.arraycopy(b(1, 0x30, 7, name.length, 1), 0, o, 18, 5);
        for (int at : new int[]{32, 115}) for (int i = 0; i < 4; i++) o[at + i] = (byte) w.sun[i];
        for (int at : new int[]{180, 119}) for (int i = 0; i < 5 && i < w.days.length; i++) {
            o[at + 3 * i] = (byte) w.days[i][0];
            o[at + 3 * i + 1] = (byte) (w.days[i][1] + 100);
            o[at + 3 * i + 2] = (byte) (w.days[i][2] + 100);
        }
        o[112] = o[15];
        o[113] = o[16];
        o[114] = 1;
        o[150] = (byte) name.length;
        System.arraycopy(name, 0, o, 151, name.length);
        System.arraycopy(name, 0, o, 201, name.length);
        return frame(F_WEATHER, o);
    }

    /** WMO-kód (Open-Meteo) az óra ikonjaira. */
    static int icon(int wmo) {
        if (wmo <= 1) return 1;
        if (wmo == 2) return 2;
        if (wmo == 3) return 3;
        if (wmo <= 48) return 17;
        if (wmo <= 57 || wmo == 80 || wmo == 81) return 6;
        if (wmo == 61 || wmo == 63) return 4;
        if (wmo == 66 || wmo == 67) return 8;
        if (wmo >= 71 && wmo <= 77 || wmo == 85 || wmo == 86) return 7;
        return 5;
    }

    /* ---------- egészségadatok ---------- */
    interface Sink {
        void put(String kind, long sec, int value);
        void night(long from, long to);
        void workout(long start, long seconds, int sport, int steps, int kcal, int meters, int avg, int max);
    }

    static final int[] TYPES = {0x08, 0x03, 0x09, 0x01, 0x02, 0x11, 0x0e};
    static final int[] TODAY = {1, 1, 0, 1, 1, 1, 0};

    static byte[] healthTypes() { byte[] o = new byte[100]; for (int i = 0; i < TYPES.length; i++) o[5 * i] = (byte) TYPES[i]; return frame(F_HEALTH_TYPES, o); }

    static byte[] health(boolean close, int i) { return frame(F_HEALTH, b(close ? 1 : 0, TYPES[i], TODAY[i], 0, 0)); }

    /** Visszaadja, hány adatbájt jött, vagy -1-et, ha a csomag hiányos. */
    static int readHealth(byte[] p, TimeZone zone, Sink out) {
        if (p.length < 14) return -1;
        int type = u8(p, 1), head = u16(p, 7), size = u16(p, 9) | u16(p, 11) << 16, at = 14 + head;
        if (size < 0 || at + size > p.length) return -1;
        if (size == 0) return 0;
        byte[] h = Arrays.copyOfRange(p, 14, at), d = Arrays.copyOfRange(p, at, at + size);
        switch (type) {
            case 0x08: {
                long day = date(h, 1, 0, zone);
                int step = u8(h, 7) * 60;
                if (step == 0) break;
                for (int i = 0, k = 0; i + 10 <= d.length; i += 10, k++) {
                    long t = day + (long) k * step;
                    if (u16(d, i + 1) > 0) out.put("steps", t, u16(d, i + 1));
                    if (u16(d, i + 6) > 0) out.put("dist", t, u16(d, i + 6));
                    if (u16(d, i + 8) > 0) out.put("kcal", t, u16(d, i + 8));
                }
                break;
            }
            case 0x03: series(d, date(h, 0, 0, zone) + u16(h, 4) + ((long) u8(h, 6) << 16), 1, "hr", out); break;
            case 0x01: series(d, date(h, 0, 0, zone) + u16(h, 4) * 60L, 60, "spo2", out); break;
            case 0x02: series(d, date(h, 0, 0, zone) + u16(h, 4) * 60L, 60, "stress", out); break;
            case 0x11: series(d, date(h, 0, 0, zone) + u16(h, 4) * 60L, 60, "hrv", out); break;
            case 0x09: {
                long t = date(h, 2, 2, zone), from = t, to = t;
                for (int i = 0; i + 2 <= d.length; i += 2) to += u8(d, i + 1) * 60L;
                out.night(from, to);
                for (int i = 0; i + 2 <= d.length; i += 2) { out.put("sleep", t, u8(d, i) * 1000 + u8(d, i + 1)); t += u8(d, i + 1) * 60L; }
                break;
            }
            case 0x0e:
                if (h.length >= 118) {
                    long local = date(h, 1, 3, zone), len = u32(h, 102) - date(h, 1, 3, TimeZone.getTimeZone("UTC"));
                    if (len <= 0 || len > 86400) len = u32(h, 21);
                    out.workout(local, len, u8(h, 0), (int) u32(h, 17), (int) u32(h, 25), (int) u32(h, 29), u8(h, 33), u8(h, 34));
                }
                break;
            default:
        }
        return size;
    }

    private static void series(byte[] d, long t, int unit, String kind, Sink out) {
        for (int i = 0; i + 2 <= d.length; i += 2) {
            int step = u8(d, i), v = u8(d, i + 1);
            t += (long) step * unit;
            if (step != 0xff && v > 0 && v < 0xff) out.put(kind, t, v);
        }
    }

    /** parts: 0 = csak nap, 2 = óra és perc, 3 = másodperc is. */
    private static long date(byte[] h, int at, int parts, TimeZone zone) {
        Calendar c = Calendar.getInstance(zone);
        c.clear();
        c.set(u16(h, at), u8(h, at + 2) - 1, u8(h, at + 3), parts > 0 ? u8(h, at + 4) : 0, parts > 1 ? u8(h, at + 5) : 0, parts > 2 ? u8(h, at + 6) : 0);
        return c.getTimeInMillis() / 1000;
    }
}
