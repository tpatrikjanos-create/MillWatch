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
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.UUID;

/** A felület az index.html, ez az osztály adja alá a QR-olvasót és a Bluetootht. */
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private static UUID uuid(String s) { return UUID.fromString("0000" + s + "-0000-1000-8000-00805f9b34fb"); }
    private static final UUID SVC = uuid("0af0"), WRITE = uuid("0af6"), CCCD = uuid("2902");
    private static final UUID[] NOTIFY = {uuid("0af7"), uuid("0af2")};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private WebView web;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writer;
    private boolean ready, writing;
    private int nextNotify;
    private Runnable afterPermission;
    private final Runnable timeout = () -> finishConnect("TIMEOUT");

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        adapter = ((BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter();
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "MWNative");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        stopScan();
        close();
        web.destroy();
        super.onDestroy();
    }

    private void js(String fn, Object... args) {
        StringBuilder s = new StringBuilder("mw.").append(fn).append('(');
        for (int i = 0; i < args.length; i++) {
            if (i > 0) s.append(',');
            s.append(args[i] instanceof String ? JSONObject.quote((String) args[i]) : String.valueOf(args[i]));
        }
        String call = s.append(')').toString();
        ui.post(() -> { if (!isDestroyed()) web.evaluateJavascript(call, null); });
    }

    /* ---------- engedélyek ---------- */
    private void withBluetooth(Runnable action) {
        String[] need = Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        for (String p : need) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                afterPermission = action;
                requestPermissions(need, 1);
                return;
            }
        }
        if (adapter == null || !adapter.isEnabled()) {
            js("scanError", "off");
            if (adapter != null) startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        action.run();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        Runnable action = afterPermission;
        afterPermission = null;
        for (int r : results) if (r != PackageManager.PERMISSION_GRANTED) { js("scanError", "perm"); return; }
        if (results.length == 0) { js("scanError", "perm"); return; }
        if (action != null) withBluetooth(action);
    }

    /* ---------- keresés ---------- */
    private final ScanCallback found = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            ScanRecord rec = r.getScanRecord();
            String name = rec != null && rec.getDeviceName() != null ? rec.getDeviceName() : r.getDevice().getName();
            boolean svc = rec != null && rec.getServiceUuids() != null && rec.getServiceUuids().contains(new ParcelUuid(SVC));
            js("found", r.getDevice().getAddress(), name == null ? "" : name, svc, r.getRssi());
        }

        @Override
        public void onScanFailed(int error) { js("scanError", "fail" + error); }
    };

    private void startScan() {
        stopScan();
        // Amit egy másik app már fog, az nem hirdeti magát, de innen így is elérhető
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        for (BluetoothDevice d : bm.getConnectedDevices(BluetoothProfile.GATT))
            js("found", d.getAddress(), d.getName() == null ? "" : d.getName(), false, -30);
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { js("scanError", "off"); return; }
        scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), found);
    }

    private void stopScan() {
        try { if (scanner != null && adapter.isEnabled()) scanner.stopScan(found); } catch (RuntimeException ignored) { }
        scanner = null;
    }

    /* ---------- kapcsolat ---------- */
    private void open(String mac) {
        stopScan();
        close();
        BluetoothDevice d;
        try { d = adapter.getRemoteDevice(mac); } catch (IllegalArgumentException e) { js("connected", "BADMAC"); return; }
        ui.postDelayed(timeout, 25000);
        gatt = d.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
    }

    private void close() {
        ui.removeCallbacks(timeout);
        ready = false;
        writing = false;
        writer = null;
        queue.clear();
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }
    }

    /** Üres hiba: kész, írható. Egy csatlakozásra egyszer válaszol. */
    private void finishConnect(String error) {
        if (gatt == null || ready) return;
        if (error.isEmpty()) { ui.removeCallbacks(timeout); ready = true; } else close();
        js("connected", error);
    }

    private void enableNext(BluetoothGatt g) {
        BluetoothGattService s = g.getService(SVC);
        while (nextNotify < NOTIFY.length) {
            BluetoothGattCharacteristic c = s.getCharacteristic(NOTIFY[nextNotify++]);
            if (c == null) continue;
            g.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor d = c.getDescriptor(CCCD);
            if (d == null) continue;
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (g.writeDescriptor(d)) return;
        }
        finishConnect("");
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        /** A Bluetooth-szálról a főszálra, és csak az aktuális kapcsolat eseményei számítanak. */
        private void on(BluetoothGatt g, Runnable r) { ui.post(() -> { if (g == gatt) r.run(); }); }

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            on(g, () -> {
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(247)) g.discoverServices();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    if (ready) { close(); js("gone"); } else finishConnect("GATT" + status);
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            on(g, () -> { if (!ready && writer == null) g.discoverServices(); });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            on(g, () -> {
                if (ready || writer != null) return;
                BluetoothGattService s = g.getService(SVC);
                writer = s == null ? null : s.getCharacteristic(WRITE);
                if (writer == null) { finishConnect("NOSVC"); return; }
                nextNotify = 0;
                enableNext(g);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            on(g, () -> { if (!ready) enableNext(g); });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            on(g, () -> { writing = false; pump(); });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v == null) return;
            StringBuilder s = new StringBuilder();
            for (byte b : v) s.append(String.format("%02x", b));
            on(g, () -> js("data", s.toString()));
        }
    };

    private void pump() {
        if (writing || !ready || queue.isEmpty()) return;
        boolean quick = (writer.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        writer.setWriteType(quick ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        writer.setValue(queue.peek());
        if (gatt.writeCharacteristic(writer)) { writing = true; queue.poll(); }
        else ui.postDelayed(this::pump, 60);
    }

    /* ---------- amit a felület hívhat ---------- */
    private class Bridge {
        @JavascriptInterface
        public void scanQr() {
            ui.post(() -> GmsBarcodeScanning.getClient(MainActivity.this,
                            new GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build())
                    .startScan()
                    .addOnSuccessListener(b -> js("qr", b.getRawValue() == null ? "" : b.getRawValue()))
                    .addOnCanceledListener(() -> js("qrError", "cancel"))
                    .addOnFailureListener(e -> js("qrError", String.valueOf(e.getMessage()))));
        }

        @JavascriptInterface
        public void find() { ui.post(() -> withBluetooth(MainActivity.this::startScan)); }

        @JavascriptInterface
        public void stopFind() { ui.post(MainActivity.this::stopScan); }

        @JavascriptInterface
        public void connect(String mac) { ui.post(() -> withBluetooth(() -> open(mac))); }

        @JavascriptInterface
        public void disconnect() { ui.post(MainActivity.this::close); }

        @JavascriptInterface
        public void write(String hex) {
            byte[] b = new byte[hex.length() / 2];
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
            ui.post(() -> { if (ready) { queue.add(b); pump(); } });
        }

        @JavascriptInterface
        public void copy(String text) {
            ui.post(() -> ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("MillWatch", text)));
        }
    }
}
