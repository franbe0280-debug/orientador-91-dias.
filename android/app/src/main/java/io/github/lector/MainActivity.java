package io.github.lector;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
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

/** Lector: la app web empaquetada. La voz y la lectura viven en ReaderService para seguir en segundo plano. */
public class MainActivity extends Activity implements ReaderService.Ui {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/assets/www/index.html";
    private static final int PICK = 41;

    private WebView web;
    private ValueCallback<Uri[]> fileCb;
    private final List<Runnable> pending = new ArrayList<>();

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
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (ActivityNotFoundException e) { /* nada lo abre */ }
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

        ReaderService.ui = this;
        startService(new Intent(this, ReaderService.class));

        if (state != null) web.restoreState(state);
        else web.loadUrl(START);

        ReaderService rs = ReaderService.instance;
        if (rs != null && rs.ready) onServiceReady();
    }

    /* ---------- eventos del servicio hacia la página ---------- */
    @Override
    public void onReaderEvent(String type, String json) {
        js("window.__lectorEvt&&window.__lectorEvt(" + JSONObject.quote(type) + "," + json + ")");
    }

    @Override
    public void onServiceReady() {
        runOnUiThread(() -> {
            List<Runnable> run;
            synchronized (pending) { run = new ArrayList<>(pending); pending.clear(); }
            for (Runnable r : run) r.run();
            ReaderService rs = ReaderService.instance;
            if (rs != null) js("window.__ttsEvent&&window.__ttsEvent('','voices'," + JSONObject.quote(rs.voicesJson()) + ",0)");
        });
    }

    private void js(String code) { web.post(() -> web.evaluateJavascript(code, null)); }

    /** Ejecuta en el hilo principal cuando el servicio y la voz están listos. */
    private void svc(Runnable r) {
        runOnUiThread(() -> {
            ReaderService rs = ReaderService.instance;
            if (rs != null && rs.ready) r.run();
            else synchronized (pending) { pending.add(r); }
        });
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        SharedPreferences sp = getSharedPreferences("app", MODE_PRIVATE);
        if (sp.getBoolean("askedNotif", false)) return;
        sp.edit().putBoolean("askedNotif", true).apply();
        runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5));
    }

    class Bridge {
        @JavascriptInterface public String voices() {
            ReaderService rs = ReaderService.instance;
            return rs != null ? rs.voicesJson() : "[]";
        }

        @JavascriptInterface public boolean hasBook(String id) {
            ReaderService rs = ReaderService.instance;
            return rs != null && id.equals(rs.bookId);
        }

        @JavascriptInterface public void setBook(String id, String title, String json) {
            final String[] paras;
            try {
                JSONArray a = new JSONArray(json);
                paras = new String[a.length()];
                for (int i = 0; i < a.length(); i++) paras[i] = a.getString(i);
            } catch (Exception e) { return; }
            runOnUiThread(() -> {
                if (ReaderService.instance == null) startService(new Intent(MainActivity.this, ReaderService.class));
            });
            svc(() -> ReaderService.instance.setBook(id, title, paras));
        }

        @JavascriptInterface public void read(int p, int c, String voice, String lang, float rate, float pitch) {
            askNotifications();
            runOnUiThread(() -> {
                if (ReaderService.instance == null) startService(new Intent(MainActivity.this, ReaderService.class));
            });
            svc(() -> ReaderService.instance.play(p, c, voice, lang, rate, pitch));
        }

        @JavascriptInterface public void stop() {
            runOnUiThread(() -> { ReaderService rs = ReaderService.instance; if (rs != null) rs.pause(false); });
        }

        @JavascriptInterface public void speak(String id, String text, String voice, String lang, float rate, float pitch) {
            svc(() -> ReaderService.instance.preview(text, voice, lang, rate, pitch));
        }

        @JavascriptInterface public String nowPlaying() {
            ReaderService rs = ReaderService.instance;
            return rs != null ? rs.nowPlaying() : "null";
        }

        @JavascriptInterface public String getPos(String id) { return ReaderService.savedPos(MainActivity.this, id); }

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
    protected void onResume() {
        super.onResume();
        ReaderService.ui = this;
        js("window.__lectorSync&&window.__lectorSync()");
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else moveTaskToBack(true); // salir sin cortar la lectura
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onDestroy() {
        if (ReaderService.ui == this) ReaderService.ui = null;
        ReaderService rs = ReaderService.instance;
        if (rs != null && !rs.playing) rs.stopSelf();
        web.destroy();
        super.onDestroy();
    }
}
