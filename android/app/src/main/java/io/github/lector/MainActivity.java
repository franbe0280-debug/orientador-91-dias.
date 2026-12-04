package io.github.lector;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Lector: la app web empaquetada, con la voz nativa de Android (TextToSpeech) conectada a la página. */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/assets/www/index.html";
    private static final int PICK = 41;

    private WebView web;
    private ValueCallback<Uri[]> fileCb;
    private TextToSpeech tts;
    private volatile boolean ready = false;
    private final List<Runnable> waiting = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setSupportMultipleWindows(false);
        s.setTextZoom(100);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException e) { /* nada que abra el enlace */ }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/epub+zip", "application/pdf", "text/plain", "text/html", "application/octet-stream"});
                try {
                    startActivityForResult(Intent.createChooser(i, "Elige un libro"), PICK);
                } catch (ActivityNotFoundException e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new Bridge(), "LectorTTS");

        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) return;
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { emit(id, "start", "0", "0"); }
                @Override public void onDone(String id) { emit(id, "end", "0", "0"); }
                @Override public void onError(String id) { emit(id, "error", "'synthesis-failed'", "0"); }
                @Override public void onError(String id, int code) { emit(id, "error", "'synthesis-failed'", "0"); }
                @Override public void onStop(String id, boolean interrupted) { /* cancelado desde la página */ }
                @Override public void onRangeStart(String id, int start, int end, int frame) {
                    emit(id, "word", String.valueOf(start), String.valueOf(end - start));
                }
            });
            ready = true;
            synchronized (waiting) { for (Runnable r : waiting) r.run(); waiting.clear(); }
            emit("", "voices", JSONObject.quote(voicesJson()), "0");
        });

        if (state != null) web.restoreState(state);
        else web.loadUrl(START);
    }

    private void emit(String id, String type, String a, String b) {
        final String js = "window.__ttsEvent&&window.__ttsEvent(" + JSONObject.quote(id) + "," + JSONObject.quote(type) + "," + a + "," + b + ")";
        web.post(() -> web.evaluateJavascript(js, null));
    }

    private String voicesJson() {
        JSONArray arr = new JSONArray();
        try {
            Set<Voice> vs = tts.getVoices();
            if (vs != null) for (Voice v : vs) {
                if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                JSONObject o = new JSONObject();
                o.put("id", v.getName());
                o.put("lang", v.getLocale().toLanguageTag());
                o.put("net", v.isNetworkConnectionRequired());
                o.put("q", v.getQuality());
                arr.put(o);
            }
        } catch (Exception e) { /* sin voces */ }
        return arr.toString();
    }

    private void whenReady(Runnable r) {
        if (ready) { r.run(); return; }
        synchronized (waiting) { waiting.add(r); }
    }

    class Bridge {
        @JavascriptInterface public String voices() { return ready ? voicesJson() : "[]"; }

        @JavascriptInterface public void speak(String id, String text, String voice, String lang, float rate, float pitch) {
            whenReady(() -> {
                boolean set = false;
                if (voice != null && !voice.isEmpty() && tts.getVoices() != null) {
                    for (Voice v : tts.getVoices()) if (v.getName().equals(voice)) { tts.setVoice(v); set = true; break; }
                }
                if (!set && lang != null && !lang.isEmpty()) tts.setLanguage(Locale.forLanguageTag(lang));
                tts.setSpeechRate(rate);
                tts.setPitch(pitch);
                Bundle p = new Bundle();
                p.putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id);
                tts.speak(text, TextToSpeech.QUEUE_ADD, p, id);
            });
        }

        @JavascriptInterface public void stop() { if (ready) tts.stop(); }

        @JavascriptInterface public void keepOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface public void ttsSettings() {
            runOnUiThread(() -> {
                try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); }
                catch (Exception e) { /* ajustes no disponibles */ }
            });
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != PICK || fileCb == null) return;
        Uri[] out = null;
        if (res == RESULT_OK && data != null && data.getData() != null) out = new Uri[]{data.getData()};
        fileCb.onReceiveValue(out);
        fileCb = null;
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onDestroy() {
        if (tts != null) { tts.stop(); tts.shutdown(); }
        web.destroy();
        super.onDestroy();
    }
}
