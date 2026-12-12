package com.atelier.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Atelier en APK.
 *
 * La page est le projet ~/atelier (meme HTML, memes scripts), servie sous
 * l'origine https appassets.androidplatform.net — celle que Chromium fait
 * confiance dans WebView. Trois ajouts natifs, chacun isole et testable :
 *   - NativeFs : espace de fichiers prive, expose par le pont AtelierNative ;
 *   - ProxyServer : CORS + streaming sans exiger de configurer le serveur LLM ;
 *   - LogServer : etat lisible depuis Termux (curl 127.0.0.1:8797/_state).
 *
 * Aucune permission runtime : aucun selftest ne demande de tap. Le choix de
 * fichier passe par le selecteur systeme (onShowFileChooser).
 */
public class MainActivity extends Activity {

    private static final String TAG = "atelier";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/assets/";
    private static final int JOURNAL_PORT = 8797;
    private static final int JOURNAL_PORT_MAX = 8806;
    private static final int REQ_FILES = 1001;
    private static final String VERSION = "1.0.0";

    private static final Map<String, String> MIME = new HashMap<String, String>();
    static {
        MIME.put("html", "text/html");
        MIME.put("js", "text/javascript");
        MIME.put("mjs", "text/javascript");
        MIME.put("css", "text/css");
        MIME.put("json", "application/json");
        MIME.put("wasm", "application/wasm");
        MIME.put("svg", "image/svg+xml");
        MIME.put("png", "image/png");
        MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg");
        MIME.put("webp", "image/webp");
        MIME.put("ico", "image/x-icon");
        MIME.put("md", "text/markdown");
        MIME.put("txt", "text/plain");
    }

    private WebView web;
    private NativeFs fs;
    private ProxyServer proxy;
    private LogServer logs;
    private ValueCallback<Uri[]> fileCallback;
    private String token;
    private int journalPort = 0;
    private boolean selftest = false;
    private boolean selftestInjected = false;

    private final List<String> journal =
            Collections.synchronizedList(new ArrayList<String>());

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        fs = new NativeFs(new File(getFilesDir(), "workspace"));
        try {
            if (fs.seedWelcomeIfEmpty()) journalAdd("espace: bienvenue.md cree");
        } catch (Throwable t) {
            journalAdd("espace: seed impossible " + t);
        }

        token = randomToken();
        try {
            proxy = new ProxyServer(0, token, 300000, new ProxyServer.Listener() {
                public void log(String line) {
                    journalAdd(line);
                }
            });
            proxy.start();
        } catch (IOException e) {
            proxy = null;
            journalAdd("proxy: demarrage impossible " + e.getMessage());
        }

        startLogServer();
        journalAdd("atelier " + VERSION + " demarre");
        journalAdd("workspace: " + fs.root().getAbsolutePath());

        if (state != null) selftest = state.getBoolean("selftest", false);
        else selftest = getIntent().getBooleanExtra("selftest", false);
        if (selftest) journalAdd("selftest: demande");

        FrameLayout root = new FrameLayout(this);
        web = new WebView(this);
        web.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        web.setBackgroundColor(0xFF16151D);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setAllowContentAccess(true);
        s.setGeolocationEnabled(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // L'origine de la page est https, les serveurs LLM locaux sont en http.
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setWebViewClient(new Assets());
        web.setWebChromeClient(new Chrome());
        web.addJavascriptInterface(new Bridge(), "AtelierNative");
        root.addView(web);
        setContentView(root);

        journalAdd("webview " + WebView.getCurrentWebViewPackage());
        web.loadUrl(selftest ? BASE + "?selftest=1" : BASE);
    }

    private void startLogServer() {
        LogServer.Source source = new LogServer.Source() {
            public String journal() {
                return journalText();
            }

            public String state() {
                return stateText();
            }
        };
        for (int port = JOURNAL_PORT; port <= JOURNAL_PORT_MAX; port++) {
            try {
                logs = new LogServer(port, source);
                journalPort = logs.port();
                logs.start();
                return;
            } catch (IOException e) {
                logs = null;
            }
        }
        journalAdd("journal: aucun port libre entre " + JOURNAL_PORT + " et " + JOURNAL_PORT_MAX);
    }

    void journalAdd(String line) {
        synchronized (journal) {
            journal.add(line);
            while (journal.size() > 500) journal.remove(0);
        }
        android.util.Log.i(TAG, line);
    }

    private String journalText() {
        synchronized (journal) {
            StringBuilder b = new StringBuilder();
            for (String line : journal) b.append(line).append('\n');
            return b.toString();
        }
    }

    private String stateText() {
        return "app=atelier version=" + VERSION
                + " journal=" + journalPort
                + " proxy=" + (proxy != null ? proxy.port() : 0)
                + " selftest=" + selftest
                + " workspace=" + fs.root().getAbsolutePath();
    }

    private static String randomToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder b = new StringBuilder(32);
        for (byte v : bytes) b.append(String.format(Locale.US, "%02x", v & 0xff));
        return b.toString();
    }

    /** Sert assets/** sous appassets.androidplatform.net. */
    private class Assets extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri uri = req.getUrl();
            if (uri == null || !HOST.equals(uri.getHost())) return null;
            String asset = assetPathFor(uri.getPath());
            if (asset == null) return notFound();
            try {
                InputStream in = getAssets().open(asset);
                return new WebResourceResponse(mime(asset), "utf-8", in);
            } catch (IOException e) {
                return notFound();
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            journalAdd("page chargee: " + url);
            maybeRunSelftest();
        }

        @Override
        public void onReceivedError(WebView view, int code, String description, String failingUrl) {
            journalAdd("page erreur " + code + " " + description + " " + failingUrl);
        }
    }

    private void maybeRunSelftest() {
        if (!selftest || selftestInjected || web == null) return;
        selftestInjected = true;
        String js = "(function(){var s=document.createElement('script');"
                + "s.src='native/selftest.js?'+Date.now();"
                + "document.body.appendChild(s);})();";
        web.evaluateJavascript(js, null);
        journalAdd("selftest: script injecte");
    }

    /**
     * Chemin d'URL -> chemin sous assets/, ou null si refuse.
     * Statique et pur : teste par tests/AssetsTest.java.
     */
    static String assetPathFor(String path) {
        if (path == null || path.equals("/") || path.equals("/assets")) path = "/assets/index.html";
        if (path.startsWith("/assets/")) path = path.substring("/assets".length());
        else if (path.startsWith("/")) return null;
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        String asset = path.startsWith("/") ? path.substring(1) : path;
        if (asset.isEmpty() || asset.contains("..")) return null;
        String lower = asset.toLowerCase(Locale.US);
        if (lower.contains("%2e") || lower.contains("%2f")) return null;
        return asset;
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                new HashMap<String, String>(), null);
    }

    static String mime(String asset) {
        int dot = asset.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String m = MIME.get(asset.substring(dot + 1).toLowerCase(Locale.US));
        return m != null ? m : "application/octet-stream";
    }

    private class Chrome extends WebChromeClient {
        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            journalAdd("console " + m.messageLevel() + ": " + m.message()
                    + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            String type = "*/*";
            if (params != null) {
                String[] accept = params.getAcceptTypes();
                if (accept != null && accept.length == 1 && accept[0] != null) {
                    String a = accept[0].split(",")[0].trim();
                    if (a.indexOf('/') > 0) type = a;
                }
            }
            intent.setType(type);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                startActivityForResult(Intent.createChooser(intent, "Choisir des fichiers"), REQ_FILES);
                journalAdd("filechooser: ouvert type=" + type);
                return true;
            } catch (Exception e) {
                fileCallback = null;
                journalAdd("filechooser: echec " + e);
                callback.onReceiveValue(null);
                return false;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_FILES) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (fileCallback == null) return;
        List<Uri> uris = new ArrayList<Uri>();
        if (resultCode == RESULT_OK && data != null) {
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri uri = clip.getItemAt(i).getUri();
                    if (uri != null) uris.add(uri);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
        }
        journalAdd("filechooser: " + uris.size() + " fichier(s)");
        fileCallback.onReceiveValue(uris.isEmpty() ? null : uris.toArray(new Uri[0]));
        fileCallback = null;
    }

    /** Pont JS. Les chemins sont confines par NativeFs, pas par la page. */
    public class Bridge {
        @JavascriptInterface
        public String workspaceName() {
            return "Espace Atelier";
        }

        @JavascriptInterface
        public String list() {
            try {
                return fs.list();
            } catch (Throwable t) {
                journalAdd("fs list: " + t);
                return "{\"files\":[],\"dirs\":[],\"truncated\":false}";
            }
        }

        @JavascriptInterface
        public String readText(String path, int max) {
            try {
                return fs.readText(path, max);
            } catch (Throwable t) {
                journalAdd("fs read: " + t);
                return null;
            }
        }

        @JavascriptInterface
        public boolean writeText(String path, String text) {
            try {
                boolean ok = fs.writeText(path, text);
                journalAdd("fs write " + path + " -> " + ok);
                return ok;
            } catch (Throwable t) {
                journalAdd("fs write: " + t);
                return false;
            }
        }

        @JavascriptInterface
        public boolean mkdir(String path) {
            try {
                boolean ok = fs.mkdir(path);
                journalAdd("fs mkdir " + path + " -> " + ok);
                return ok;
            } catch (Throwable t) {
                journalAdd("fs mkdir: " + t);
                return false;
            }
        }

        @JavascriptInterface
        public boolean exists(String path) {
            try {
                return fs.exists(path);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean remove(String path) {
            try {
                return fs.remove(path);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public String saveDownload(String name, String mime, String base64) {
            try {
                String safe = NativeFs.safeDownloadName(name);
                if (base64 == null || base64.length() > 48 * 1024 * 1024) return "";
                byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
                if (bytes == null || bytes.length == 0) return "";
                boolean ok = Downloads.write(MainActivity.this, safe,
                        mime == null || mime.isEmpty() ? "application/octet-stream" : mime, bytes);
                journalAdd("download " + safe + " (" + bytes.length + " o) -> " + ok);
                return ok ? safe : "";
            } catch (Throwable t) {
                journalAdd("download: " + t);
                return "";
            }
        }

        @JavascriptInterface
        public String proxyBase() {
            return proxy != null ? proxy.baseUrl() : "";
        }

        @JavascriptInterface
        public String info() {
            String webview = String.valueOf(WebView.getCurrentWebViewPackage());
            return "{\"version\":" + NativeFs.jsonString(VERSION)
                    + ",\"journalPort\":" + journalPort
                    + ",\"proxyPort\":" + (proxy != null ? proxy.port() : 0)
                    + ",\"workspace\":" + NativeFs.jsonString(fs.root().getAbsolutePath())
                    + ",\"webview\":" + NativeFs.jsonString(webview)
                    + ",\"selftest\":" + selftest + "}";
        }

        @JavascriptInterface
        public void report(String text) {
            if (text == null) return;
            for (String line : text.split("\n")) {
                // VERDICT= doit rester en debut de ligne : LogServer._state le cherche tel quel.
                if (line.startsWith("VERDICT=")) journalAdd(line);
                else journalAdd("[page] " + line);
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("selftest", selftest);
    }

    @Override
    protected void onDestroy() {
        if (proxy != null) proxy.close();
        if (logs != null) logs.close();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
