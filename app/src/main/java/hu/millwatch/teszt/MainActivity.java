package hu.millwatch.teszt;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** A felület az app.html. Ez az osztály köti össze az óraszolgáltatással, és ez keres új órát. */
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private Runnable afterPermission;
    private final Runnable changed = () -> js("changed");

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        adapter = ((BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setTextZoom(100);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.addJavascriptInterface(new Bridge(), "MWNative");
        setContentView(web);
        web.loadUrl("file:///android_asset/app.html");
        WatchService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        WatchService.screen = () -> { ui.removeCallbacks(changed); ui.postDelayed(changed, 60); };
        if (WatchService.live == null) WatchService.start(this); else WatchService.live.sync();
        changed.run();
    }

    @Override
    protected void onPause() { WatchService.screen = null; super.onPause(); }

    @Override
    protected void onDestroy() { stopScan(); web.destroy(); super.onDestroy(); }

    @Override
    public void onBackPressed() { web.evaluateJavascript("mw.back()", r -> { if (!"true".equals(r)) moveTaskToBack(true); }); }

    private void js(String fn, Object... args) {
        StringBuilder s = new StringBuilder("window.mw&&mw.").append(fn).append('(');
        for (int i = 0; i < args.length; i++) s.append(i > 0 ? "," : "").append(args[i] instanceof String ? JSONObject.quote((String) args[i]) : String.valueOf(args[i]));
        String call = s.append(')').toString();
        ui.post(() -> { if (!isDestroyed()) web.evaluateJavascript(call, null); });
    }

    /* ---------- engedélyek ---------- */
    private void withBluetooth(Runnable action) {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) { need.add(Manifest.permission.BLUETOOTH_SCAN); need.add(Manifest.permission.BLUETOOTH_CONNECT); }
        else need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        boolean ok = true;
        for (String p : need) ok &= checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
        if (!ok) {
            if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS);
            afterPermission = action;
            requestPermissions(need.toArray(new String[0]), 1);
        } else if (adapter == null || !adapter.isEnabled()) {
            js("scanError", "off");
            if (adapter != null) startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
        } else action.run();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        Runnable action = afterPermission;
        afterPermission = null;
        boolean ok = results.length > 0;
        for (int i = 0; i < results.length; i++) if (!Manifest.permission.POST_NOTIFICATIONS.equals(names[i])) ok &= results[i] == PackageManager.PERMISSION_GRANTED;
        if (!ok) js("scanError", "perm"); else if (action != null) withBluetooth(action);
    }

    /* ---------- óra keresése ---------- */
    private final ScanCallback found = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            ScanRecord rec = r.getScanRecord();
            String name = rec != null && rec.getDeviceName() != null ? rec.getDeviceName() : r.getDevice().getName();
            boolean svc = rec != null && rec.getServiceUuids() != null && rec.getServiceUuids().contains(new ParcelUuid(WatchService.SVC));
            js("found", r.getDevice().getAddress(), name == null ? "" : name, svc, r.getRssi());
        }

        @Override
        public void onScanFailed(int error) { js("scanError", "fail"); }
    };

    private void startScan() {
        stopScan();
        for (BluetoothDevice d : ((BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE)).getConnectedDevices(BluetoothProfile.GATT))
            js("found", d.getAddress(), d.getName() == null ? "" : d.getName(), false, -30);
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { js("scanError", "off"); return; }
        scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), found);
    }

    private void stopScan() {
        try { if (scanner != null && adapter.isEnabled()) scanner.stopScan(found); } catch (RuntimeException ignored) { }
        scanner = null;
    }

    private void go(Intent i) { try { startActivity(i); } catch (RuntimeException e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); } }

    /* ---------- amit a felület hívhat ---------- */
    private class Bridge {
        /** Adatkérés: azonnal válaszol. */
        @JavascriptInterface
        public String get(String what, int n) {
            try {
                Store s = Store.get(MainActivity.this);
                switch (what) {
                    case "state": return WatchService.state(MainActivity.this).toString();
                    case "day": return s.dayJson(n).toString();
                    case "days": return s.daysJson(n).toString();
                    case "log": return WatchService.live == null ? "" : WatchService.live.diary();
                    default: return "null";
                }
            } catch (JSONException | RuntimeException e) { return "null"; }
        }

        @JavascriptInterface
        public void set(String key, int value) {
            ui.post(() -> { Store.get(MainActivity.this).set(key, value); if (WatchService.live != null) WatchService.live.apply(key); changed.run(); });
        }

        /** Művelet. */
        @JavascriptInterface
        public void run(String what, String a, String b, String c) { ui.post(() -> exec(what, a, b, c)); }
    }

    private void exec(String what, String a, String b, String c) {
        WatchService w = WatchService.live;
        Store s = Store.get(this);
        switch (what) {
            case "qr":
                GmsBarcodeScanning.getClient(this, new GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()).startScan()
                        .addOnSuccessListener(x -> js("qr", x.getRawValue() == null ? "" : x.getRawValue()))
                        .addOnCanceledListener(() -> js("qrError", "cancel"))
                        .addOnFailureListener(e -> js("qrError", String.valueOf(e.getMessage())));
                break;
            case "find": withBluetooth(this::startScan); break;
            case "stopFind": stopScan(); break;
            case "pair": stopScan(); withBluetooth(() -> WatchService.pair(this, a, b, c)); break;
            case "forget": WatchService.forget(this); break;
            case "retry": if (w != null) w.connect(false); else withBluetooth(() -> WatchService.start(this)); break;
            case "sync": if (w != null) w.sync(); break;
            case "findWatch": if (w != null) w.send(Proto.findWatch()); break;
            case "stopRing": if (w != null) w.phone.stopRing(); break;
            case "test": if (w != null) w.notice(7, getPackageName(), "MillWatch", "Működik!", "Árvíztűrő tükörfúrógép. Ő és ű is jól látszik?"); break;
            case "face": if (w != null) w.showFace(a); break;
            case "calls": if (w != null) w.pairCalls(); break;
            case "alarms": try { if (w != null) w.setAlarms(new JSONArray(a)); } catch (JSONException ignored) { } break;
            case "app":
                try { JSONObject all = new JSONObject(s.str("apps")); all.getJSONObject(a).put("on", "1".equals(b)); s.set("apps", all.toString()); } catch (JSONException ignored) { }
                changed.run();
                break;
            case "city": s.set("city", a); s.set("cityAt", ""); s.set("weather", ""); s.set("cityBad", 0); if (w != null) w.weather(true); changed.run(); break;
            case "listener": go(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); break;
            case "appInfo": go(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); break;
            case "battery": go(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); break;
            case "copy": ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("MillWatch", a)); break;
            case "tick": web.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); break;
            case "bars": {
                int color = Color.parseColor(a);
                getWindow().setStatusBarColor(color);
                getWindow().setNavigationBarColor(Color.parseColor(b));
                web.setBackgroundColor(color);
                getWindow().getDecorView().setSystemUiVisibility("1".equals(c) ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
                break;
            }
            default:
        }
    }
}
