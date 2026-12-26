package hu.millwatch.teszt;

import android.content.ComponentName;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.VibrationEffect;
import android.os.Vibrator;

import java.util.Arrays;
import java.util.List;

/** Ami a telefonon történik az óra kérésére: csörgés és zenevezérlés. */
@SuppressWarnings("deprecation")
final class Phone {
    interface Out { void send(byte[] command); void changed(); }

    private final Context app;
    private final Handler ui;
    private final Out out;
    private final AudioManager audio;
    private MediaPlayer ring;
    private int oldVolume = -1;
    private final Runnable quiet = this::stopRing;

    private MediaSessionManager sessions;
    private MediaController media;
    private byte[] lastInfo;
    private boolean open;

    Phone(Context c, Handler ui, Out out) {
        app = c;
        this.ui = ui;
        this.out = out;
        audio = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    /* ---------- telefonkereső ---------- */
    boolean ringing() { return ring != null; }

    void startRing() {
        if (ring != null) return;
        try {
            MediaPlayer p = new MediaPlayer();
            p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
            p.setDataSource(app, RingtoneManager.getActualDefaultRingtoneUri(app, RingtoneManager.TYPE_RINGTONE));
            p.setLooping(true);
            p.prepare();
            oldVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM);
            audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            p.start();
            ring = p;
        } catch (Exception e) { ring = new MediaPlayer(); }
        Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) v.vibrate(VibrationEffect.createWaveform(new long[]{0, 600, 400}, 0));
        ui.postDelayed(quiet, 60000);
        out.changed();
    }

    void stopRing() {
        ui.removeCallbacks(quiet);
        if (ring == null) return;
        ring.release();
        ring = null;
        if (oldVolume >= 0) audio.setStreamVolume(AudioManager.STREAM_ALARM, oldVolume, 0);
        oldVolume = -1;
        Vibrator v = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) v.cancel();
        out.changed();
    }

    /* ---------- zene: csak akkor megy, ha az értesítés-hozzáférés be van kapcsolva ---------- */
    private final MediaSessionManager.OnActiveSessionsChangedListener list = this::pick;
    private final MediaController.Callback events = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata m) { show(); }
        @Override public void onPlaybackStateChanged(PlaybackState s) { show(); }
    };

    void startMedia() {
        stopMedia();
        try {
            ComponentName me = new ComponentName(app, NotifyService.class);
            sessions = (MediaSessionManager) app.getSystemService(Context.MEDIA_SESSION_SERVICE);
            sessions.addOnActiveSessionsChangedListener(list, me, ui);
            pick(sessions.getActiveSessions(me));
        } catch (SecurityException e) { sessions = null; }
    }

    void stopMedia() {
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(list);
        if (media != null) media.unregisterCallback(events);
        sessions = null;
        media = null;
        lastInfo = null;
        open = false;
    }

    private void pick(List<MediaController> all) {
        if (media != null) media.unregisterCallback(events);
        media = all == null || all.isEmpty() ? null : all.get(0);
        if (all != null) for (MediaController c : all) if (playing(c)) { media = c; break; }
        if (media != null) media.registerCallback(events, ui);
        show();
    }

    private static boolean playing(MediaController c) { return c.getPlaybackState() != null && c.getPlaybackState().getState() == PlaybackState.STATE_PLAYING; }

    /** Újracsatlakozás után az óra mindent újra megkap. */
    void refresh() { lastInfo = null; open = false; show(); }

    private int volume() { return Math.round(15f * audio.getStreamVolume(AudioManager.STREAM_MUSIC) / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)); }

    private void show() {
        MediaMetadata m = media == null ? null : media.getMetadata();
        PlaybackState s = media == null ? null : media.getPlaybackState();
        String title = m == null || s == null ? null : m.getString(MediaMetadata.METADATA_KEY_TITLE);
        byte[] info = Proto.music(title, m == null ? "" : m.getString(MediaMetadata.METADATA_KEY_ARTIST), s != null && s.getState() == PlaybackState.STATE_PLAYING,
                s == null ? 0 : (int) (s.getPosition() / 1000), m == null ? 0 : (int) (m.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000), volume());
        byte[] body = Proto.parse(info).body;   // a sorszám mindig más, csak a tartalom számít
        if (Arrays.equals(body, lastInfo) || title == null && !open) return;
        lastInfo = body;
        if ((title != null) != open) { open = title != null; out.send(Proto.b(6, 1, open ? 0 : 1, 0, 0, 0)); }
        out.send(info);
    }

    void key(int code, int value) {
        if (code == 0x0f) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(value * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 100f), 0);
            return;
        }
        if (media == null) return;
        MediaController.TransportControls t = media.getTransportControls();
        if (code == 1) t.play();
        else if (code == 2) t.pause();
        else if (code == 4) t.skipToPrevious();
        else if (code == 5) t.skipToNext();
    }
}
