package io.github.lector;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lee el libro en segundo plano: tiene la voz (TextToSpeech), la cola de frases y la posición,
 * así la lectura sigue aunque se use otra app o se apague la pantalla.
 */
public class ReaderService extends Service implements TextToSpeech.OnInitListener, AudioManager.OnAudioFocusChangeListener {
    interface Ui {
        void onReaderEvent(String type, String json);
        void onServiceReady();
    }

    static ReaderService instance;
    static Ui ui;

    private static final String CH = "lectura";
    private static final int NID = 7;
    static final String A_TOGGLE = "lector.TOGGLE", A_STOP = "lector.STOP";
    private static final Pattern END = Pattern.compile("[.!?…]+[»”\"’')\\]]*(?:\\s+|$)");
    private static final Pattern MID = Pattern.compile("[,;:—]\\s+");
    private static final int AHEAD = 4;

    private final Handler h = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    boolean ready = false;

    String bookId = "", title = "";
    private String[] paras = new String[0];
    private final Map<Integer, List<int[]>> segCache = new HashMap<>();

    private int gen = 0, curP = 0, curC = 0, qP = 0, qC = 0, queued = 0;
    boolean playing = false;
    private boolean exhausted = false, transientLoss = false;
    private String voice = "", lang = "es";
    private float rate = 1f, pitch = 1f;
    private long lastSave = 0;

    private PowerManager.WakeLock wl;
    private AudioManager am;
    private AudioFocusRequest afr;
    private AudioAttributes attrs;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lector:lectura");
        wl.setReferenceCounted(false);
        attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH, "Lectura en voz alta", NotificationManager.IMPORTANCE_LOW);
            c.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(c);
        }
        tts = new TextToSpeech(this, this);
    }

    @Override
    public void onInit(int status) {
        h.post(() -> {
            if (status == TextToSpeech.SUCCESS) {
                tts.setAudioAttributes(attrs);
                tts.setOnUtteranceProgressListener(listener);
                ready = true;
            }
            if (ui != null) ui.onServiceReady();
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if (A_TOGGLE.equals(a)) { if (playing) pause(true); else resume(); }
        else if (A_STOP.equals(a)) stopAll();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onDestroy() {
        instance = null;
        playing = false;
        if (tts != null) { tts.stop(); tts.shutdown(); }
        if (wl.isHeld()) wl.release();
        abandonFocus();
        getSystemService(NotificationManager.class).cancel(NID);
        super.onDestroy();
    }

    /* ---------- datos para la página ---------- */
    String voicesJson() {
        JSONArray arr = new JSONArray();
        try {
            Set<Voice> vs = ready ? tts.getVoices() : null;
            if (vs != null) for (Voice v : vs) {
                if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                JSONObject o = new JSONObject();
                o.put("id", v.getName());
                o.put("lang", v.getLocale().toLanguageTag());
                o.put("net", v.isNetworkConnectionRequired());
                arr.put(o);
            }
        } catch (Exception e) { /* sin voces */ }
        return arr.toString();
    }

    String nowPlaying() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", bookId); o.put("p", curP); o.put("c", curC); o.put("playing", playing);
            return o.toString();
        } catch (Exception e) { return "null"; }
    }

    static String savedPos(Context cx, String id) {
        String v = cx.getSharedPreferences("pos", MODE_PRIVATE).getString(id, null);
        if (v == null) return "null";
        String[] a = v.split(",");
        return "{\"p\":" + a[0] + ",\"c\":" + a[1] + ",\"t\":" + a[2] + "}";
    }

    void setBook(String id, String t, String[] p) {
        if (id.equals(bookId) && playing) return;
        if (playing) pause(false);
        bookId = id; title = t; paras = p; segCache.clear();
        curP = 0; curC = 0;
    }

    /* ---------- lectura ---------- */
    void play(int p, int c, String v, String l, float r, float pi) {
        if (!ready || paras.length == 0) return;
        voice = v; lang = l; rate = r; pitch = pi;
        transientLoss = false;
        start(p, c);
    }

    private void start(int p, int c) {
        gen++;
        tts.stop();
        boolean set = false;
        if (voice != null && !voice.isEmpty() && tts.getVoices() != null) {
            for (Voice x : tts.getVoices()) if (x.getName().equals(voice)) { tts.setVoice(x); set = true; break; }
        }
        if (!set && lang != null && !lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
        tts.setSpeechRate(rate);
        tts.setPitch(pitch);
        curP = qP = Math.max(0, Math.min(p, paras.length - 1));
        curC = qC = Math.max(0, c);
        queued = 0; exhausted = false;
        requestFocus();
        playing = true;
        wl.acquire(8 * 60 * 60 * 1000L);
        foreground(true);
        fill();
        if (queued == 0) finished();
    }

    void resume() { if (ready && paras.length > 0) start(curP, curC); emitState(); }

    void pause(boolean tellUi) {
        gen++;
        if (ready) tts.stop();
        boolean was = playing;
        playing = false;
        save(true);
        if (wl.isHeld()) wl.release();
        if (was) foreground(false);
        if (tellUi) emitState();
    }

    void preview(String text, String v, String l, float r, float pi) {
        if (!ready) return;
        if (playing) pause(true);
        boolean set = false;
        if (tts.getVoices() != null) for (Voice x : tts.getVoices()) if (x.getName().equals(v)) { tts.setVoice(x); set = true; break; }
        if (!set && l != null && !l.isEmpty()) tts.setLanguage(Locale.forLanguageTag(l));
        tts.setSpeechRate(r); tts.setPitch(pi);
        Bundle b = new Bundle();
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, b, "preview");
    }

    private void stopAll() {
        pause(true);
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE); else stopForeground(true);
        getSystemService(NotificationManager.class).cancel(NID);
        abandonFocus();
        if (ui == null) stopSelf();
    }

    private void finished() {
        playing = false;
        save(true);
        if (wl.isHeld()) wl.release();
        foreground(false);
        emit("end", "{\"id\":" + JSONObject.quote(bookId) + "}");
    }

    private void fill() {
        while (queued < AHEAD && !exhausted) {
            Object[] seg = nextSeg();
            if (seg == null) { exhausted = true; break; }
            String id = gen + ":" + seg[0] + ":" + seg[1];
            Bundle b = new Bundle();
            b.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id);
            tts.speak((String) seg[2], TextToSpeech.QUEUE_ADD, b, id);
            queued++;
        }
    }

    private Object[] nextSeg() {
        while (qP < paras.length) {
            String t = paras[qP];
            if (qC >= t.length() || t.substring(qC).trim().isEmpty()) { qP++; qC = 0; continue; }
            int b = t.length();
            for (int[] s : segs(qP)) if (qC < s[1]) { b = s[1]; break; }
            Object[] r = new Object[]{qP, qC, t.substring(qC, b)};
            qC = b;
            return r;
        }
        return null;
    }

    private List<int[]> segs(int p) {
        List<int[]> out = segCache.get(p);
        if (out != null) return out;
        String t = paras[p];
        out = new ArrayList<>();
        Matcher m = END.matcher(t);
        int a = 0;
        while (m.find()) {
            int b = m.end();
            if (b > a) { add(out, t, a, b); a = b; }
        }
        if (a < t.length()) add(out, t, a, t.length());
        if (out.isEmpty()) out.add(new int[]{0, t.length()});
        if (segCache.size() > 50) segCache.clear();
        segCache.put(p, out);
        return out;
    }

    private static void add(List<int[]> out, String t, int a, int b) {
        while (b - a > 260) {
            int cut = -1;
            Matcher m = MID.matcher(t);
            m.region(a + 120, b);
            if (m.find()) cut = m.end();
            if (cut < 0 || cut >= b) { int sp = t.indexOf(' ', a + 200); cut = (sp > 0 && sp < b) ? sp + 1 : -1; }
            if (cut < 0) break;
            out.add(new int[]{a, cut});
            a = cut;
        }
        out.add(new int[]{a, b});
    }

    private int[] parse(String id) {
        if (id == null) return null;
        String[] a = id.split(":");
        if (a.length != 3) return null;
        try { return new int[]{Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2])}; }
        catch (NumberFormatException e) { return null; }
    }

    private final UtteranceProgressListener listener = new UtteranceProgressListener() {
        @Override public void onStart(String id) {
            h.post(() -> { int[] u = parse(id); if (u == null || u[0] != gen) return; curP = u[1]; curC = u[2]; word(); });
        }
        @Override public void onRangeStart(String id, int start, int end, int frame) {
            h.post(() -> { int[] u = parse(id); if (u == null || u[0] != gen) return; curP = u[1]; curC = u[2] + start; word(); });
        }
        @Override public void onDone(String id) { h.post(() -> done(id)); }
        @Override public void onError(String id) { h.post(() -> done(id)); }
        @Override public void onError(String id, int code) { h.post(() -> done(id)); }
        @Override public void onStop(String id, boolean interrupted) { }
    };

    private void done(String id) {
        int[] u = parse(id);
        if (u == null || u[0] != gen || !playing) return;
        queued--;
        fill();
        if (queued <= 0 && exhausted) finished();
    }

    private void word() {
        emit("word", "{\"id\":" + JSONObject.quote(bookId) + ",\"p\":" + curP + ",\"c\":" + curC + "}");
        save(false);
    }

    private void save(boolean now) {
        long t = System.currentTimeMillis();
        if (bookId.isEmpty() || (!now && t - lastSave < 2000)) return;
        lastSave = t;
        SharedPreferences sp = getSharedPreferences("pos", MODE_PRIVATE);
        sp.edit().putString(bookId, curP + "," + curC + "," + t).apply();
    }

    private void emitState() {
        emit("state", "{\"id\":" + JSONObject.quote(bookId) + ",\"playing\":" + playing + ",\"p\":" + curP + ",\"c\":" + curC + "}");
    }

    private void emit(String type, String json) { if (ui != null) ui.onReaderEvent(type, json); }

    /* ---------- notificación y primer plano ---------- */
    private PendingIntent action(String a, int code) {
        return PendingIntent.getService(this, code, new Intent(this, ReaderService.class).setAction(a),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification notification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int pc = paras.length > 1 ? Math.round(curP * 100f / (paras.length - 1)) : 0;
        b.setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title.isEmpty() ? "Lector" : title)
                .setContentText((playing ? "Leyendo en voz alta" : "En pausa") + " · " + pc + "%")
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setOngoing(playing)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play),
                        playing ? "Pausa" : "Reanudar", action(A_TOGGLE, 1)).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        "Detener", action(A_STOP, 2)).build())
                .setStyle(new Notification.MediaStyle().setShowActionsInCompactView(0, 1));
        return b.build();
    }

    private void foreground(boolean on) {
        Notification n = notification();
        if (on) {
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(NID, n);
            } catch (Exception e) {
                getSystemService(NotificationManager.class).notify(NID, n);
            }
        } else {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_DETACH); else stopForeground(false);
            getSystemService(NotificationManager.class).notify(NID, n);
        }
    }

    /* ---------- llamadas y otras apps de audio ---------- */
    private void requestFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (afr == null) afr = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs).setOnAudioFocusChangeListener(this, h).build();
            am.requestAudioFocus(afr);
        } else {
            am.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void abandonFocus() {
        if (am == null) return;
        if (Build.VERSION.SDK_INT >= 26) { if (afr != null) am.abandonAudioFocusRequest(afr); }
        else am.abandonAudioFocus(this);
    }

    @Override
    public void onAudioFocusChange(int fc) {
        h.post(() -> {
            if (fc == AudioManager.AUDIOFOCUS_LOSS) {
                transientLoss = false;
                if (playing) pause(true);
            } else if (fc == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || fc == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                if (playing) { pause(true); transientLoss = true; }
            } else if (fc == AudioManager.AUDIOFOCUS_GAIN && transientLoss) {
                transientLoss = false;
                resume();
            }
        });
    }
}
