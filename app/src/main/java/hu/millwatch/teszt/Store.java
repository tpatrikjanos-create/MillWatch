package hu.millwatch.teszt;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Calendar;

/** Minden mérés a telefonon marad, ebben az adatbázisban. */
final class Store extends SQLiteOpenHelper implements Proto.Sink {
    private static Store one;
    final SharedPreferences prefs;

    static synchronized Store get(Context c) { if (one == null) one = new Store(c.getApplicationContext()); return one; }

    private Store(Context c) {
        super(c, "millwatch.db", null, 1);
        prefs = c.getSharedPreferences("millwatch", Context.MODE_PRIVATE);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE s(k TEXT,t INTEGER,v INTEGER,PRIMARY KEY(k,t)) WITHOUT ROWID");
        db.execSQL("CREATE TABLE w(t INTEGER PRIMARY KEY,sec INTEGER,sport INTEGER,steps INTEGER,kcal INTEGER,m INTEGER,avg INTEGER,max INTEGER)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int from, int to) { }

    /** Egy csomag mérései egyetlen tranzakcióban mennek be. */
    int read(byte[] packet) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int n = Proto.readHealth(packet, java.util.TimeZone.getDefault(), this);
            db.setTransactionSuccessful();
            return n;
        } finally { db.endTransaction(); }
    }

    @Override
    public void put(String k, long t, int v) { getWritableDatabase().execSQL("INSERT OR REPLACE INTO s VALUES(?,?,?)", new Object[]{k, t, v}); }

    @Override
    public void night(long from, long to) { getWritableDatabase().execSQL("DELETE FROM s WHERE k='sleep' AND t>=? AND t<?", new Object[]{from, to}); }

    @Override
    public void workout(long t, long sec, int sport, int steps, int kcal, int m, int avg, int max) {
        ContentValues c = new ContentValues();
        c.put("t", t); c.put("sec", sec); c.put("sport", sport); c.put("steps", steps); c.put("kcal", kcal); c.put("m", m); c.put("avg", avg); c.put("max", max);
        getWritableDatabase().insertWithOnConflict("w", null, c, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private JSONArray rows(String sql, Object... args) {
        String[] a = new String[args.length];
        for (int i = 0; i < a.length; i++) a[i] = String.valueOf(args[i]);
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(sql, a)) {
            while (c.moveToNext()) {
                JSONArray r = new JSONArray();
                for (int i = 0; i < c.getColumnCount(); i++) r.put(c.getLong(i));
                out.put(r);
            }
        }
        return out;
    }

    private static long[] day(int back) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.DAY_OF_YEAR, -back);
        long from = c.getTimeInMillis() / 1000;
        c.add(Calendar.DAY_OF_YEAR, 1);
        return new long[]{from, c.getTimeInMillis() / 1000};
    }

    /** Egy nap minden mérése. Az alvás az előző este hattól számít. */
    JSONObject dayJson(int back) throws JSONException {
        long[] d = day(back);
        JSONObject o = new JSONObject().put("from", d[0]).put("to", d[1]);
        String list = "SELECT t,v FROM s WHERE k=? AND t>=? AND t<? ORDER BY t";
        for (String k : new String[]{"steps", "dist", "kcal", "spo2", "stress", "hrv"}) o.put(k, rows(list, k, d[0], d[1]));
        o.put("hr", rows("SELECT t/300*300,ROUND(AVG(v)),MIN(v),MAX(v) FROM s WHERE k='hr' AND t>=? AND t<? GROUP BY t/300 ORDER BY t", d[0], d[1]));
        o.put("last", rows("SELECT t,v FROM s WHERE k='hr' AND t>=? AND t<? ORDER BY t DESC LIMIT 1", d[0], d[1]));
        o.put("sleep", rows("SELECT t,v/1000,v%1000 FROM s WHERE k='sleep' AND t>=? AND t<? ORDER BY t", d[0] - 21600, d[0] + 64800));
        o.put("work", rows("SELECT t,sec,sport,steps,kcal,m,avg,max FROM w WHERE t>=? AND t<? ORDER BY t", d[0], d[1]));
        return o;
    }

    /** Napok összesítve, a legrégebbitől máig: kezdet, lépés, alvás percben, átlagpulzus, stressz, véroxigén. */
    JSONArray daysJson(int n) {
        JSONArray out = new JSONArray();
        for (int i = n - 1; i >= 0; i--) {
            long[] d = day(i);
            JSONArray r = new JSONArray().put(d[0]);
            r.put(sum("SELECT SUM(v) FROM s WHERE k='steps' AND t>=? AND t<?", d[0], d[1]));
            r.put(sum("SELECT SUM(v%1000) FROM s WHERE k='sleep' AND v/1000>1 AND t>=? AND t<?", d[0] - 21600, d[0] + 64800));
            for (String k : new String[]{"hr", "stress", "spo2"}) r.put(sum("SELECT ROUND(AVG(v)) FROM s WHERE k='" + k + "' AND t>=? AND t<?", d[0], d[1]));
            out.put(r);
        }
        return out;
    }

    private long sum(String sql, long a, long b) {
        try (Cursor c = getReadableDatabase().rawQuery(sql, new String[]{"" + a, "" + b})) { return c.moveToFirst() ? c.getLong(0) : 0; }
    }

    int stepsToday() { long[] d = day(0); return (int) sum("SELECT SUM(v) FROM s WHERE k='steps' AND t>=? AND t<?", d[0], d[1]); }

    /* ---------- beállítások ---------- */
    int num(String k, int def) { return prefs.getInt(k, def); }
    boolean on(String k, boolean def) { return prefs.getInt(k, def ? 1 : 0) != 0; }
    String str(String k) { return prefs.getString(k, ""); }
    void set(String k, int v) { prefs.edit().putInt(k, v).apply(); }
    void set(String k, String v) { prefs.edit().putString(k, v).apply(); }
}
