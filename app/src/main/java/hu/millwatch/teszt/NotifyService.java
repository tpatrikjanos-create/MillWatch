package hu.millwatch.teszt;

import android.app.Notification;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.PowerManager;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/** A telefon értesítéseit adja tovább az órának. A szövegüket nem tárolja. */
public class NotifyService extends NotificationListenerService {
    static NotifyService live;
    private final Map<String, String> sent = new HashMap<>();

    @Override
    public void onListenerConnected() { live = this; WatchService w = WatchService.live; if (w != null) { w.phone.startMedia(); w.push(); } }

    @Override
    public void onListenerDisconnected() { live = null; WatchService w = WatchService.live; if (w != null) { w.phone.stopMedia(); w.push(); } }

    private static String s(CharSequence c) { return c == null ? "" : c.toString().trim(); }

    @Override
    public void onNotificationPosted(StatusBarNotification n) {
        Notification o = n.getNotification();
        String pkg = n.getPackageName();
        if (pkg.equals(getPackageName()) || (o.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        Bundle x = o.extras;
        boolean call = Notification.CATEGORY_CALL.equals(o.category);
        if (call ? x.getInt("android.callType", o.fullScreenIntent != null ? 1 : 0) != 1 : n.isOngoing()) return;
        String title = s(x.getCharSequence(Notification.EXTRA_TITLE));
        String text = s(x.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (text.isEmpty()) text = s(x.getCharSequence(Notification.EXTRA_TEXT));
        if (title.isEmpty() && text.isEmpty()) return;

        Store store = Store.get(this);
        String label = label(pkg);
        boolean allowed = seen(store, pkg, label);
        if (!allowed || !store.on("notify", true)) return;
        if (!call && store.on("onlyDark", false) && ((PowerManager) getSystemService(POWER_SERVICE)).isInteractive()) return;
        if (!call && (o.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0 && sent.containsKey(n.getKey())) return;
        String now = title + '\n' + text;
        if (now.equals(sent.put(n.getKey(), now))) return;
        WatchService w = WatchService.live;
        if (w == null) return;
        if (call) w.incoming(n.getKey().hashCode(), title.isEmpty() ? text : title);
        else w.notice(n.getKey().hashCode(), pkg, label, title, text);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification n) { sent.remove(n.getKey()); }

    private String label(String pkg) {
        try { PackageManager p = getPackageManager(); return p.getApplicationLabel(p.getApplicationInfo(pkg, 0)).toString(); }
        catch (PackageManager.NameNotFoundException e) { return pkg.substring(pkg.lastIndexOf('.') + 1); }
    }

    /** Feljegyzi az appot, hogy a felületen ki lehessen kapcsolni. Igaz, ha jöhet tőle értesítés. */
    private static boolean seen(Store store, String pkg, String label) {
        try {
            String raw = store.str("apps");
            JSONObject all = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
            JSONObject a = all.optJSONObject(pkg);
            if (a != null) return a.optBoolean("on", true);
            store.set("apps", all.put(pkg, new JSONObject().put("name", label).put("on", true)).toString());
        } catch (JSONException ignored) { }
        return true;
    }
}
