package com.hydrox420.pyquest;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PyQuest: one full-screen WebView running the game from the app's own assets.
 * Pages are served from https://appassets.androidplatform.net/assets/ so the game
 * gets a real https origin (saved progress, Web Workers), and Python (Pyodide) is
 * served from the app too when the build bundled it, so it works offline.
 *
 * Updates: on launch the app fetches the newest game page from GitHub and uses it
 * when its pyquest-version is higher than the bundled one (no reinstall needed),
 * and checks GitHub Releases for a newer APK, which installs with one tap.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/assets/";
    private static final String PAGE = "pyquest/index.html";
    private static final int BLUE = 0xFF2F6AA0;
    private static final String REPO = "hydrox420/PyQuest-Android";
    private static final String RAW_PAGE =
            "https://raw.githubusercontent.com/" + REPO + "/main/app/src/main/assets/" + PAGE;
    private static final String LATEST_RELEASE = "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final String ACTION_INSTALL_STATUS = "com.hydrox420.pyquest.INSTALL_STATUS";
    private static final Pattern VERSION_TAG = Pattern.compile("name=\"pyquest-version\" content=\"(\\d+)\"");

    private FrameLayout root;
    private WebView web;
    private boolean pyodideBundled;
    private float insetTop, insetBottom, insetLeft, insetRight;

    private boolean pageReady;
    private final List<String> pendingJs = new ArrayList<>();
    private volatile int servedVersion;
    private volatile String apkUrl;
    private volatile boolean installing;
    private boolean waitingForInstallPermission;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        pyodideBundled = assetExists("pyodide", "pyodide.js");

        root = new FrameLayout(this);
        root.setBackgroundColor(BLUE);
        web = new WebView(this);
        web.setBackgroundColor(BLUE);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        setUpSystemBars();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "PyQuestNative");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                return serve(req.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                pageReady = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                pushInsets();
                for (String js : pendingJs) web.evaluateJavascript(js, null);
                pendingJs.clear();
            }
        });

        if (state == null || web.restoreState(state) == null) {
            web.loadUrl(BASE + PAGE);
        }
        handleInstallStatus(getIntent());
        servedVersion = pageVersionOnDisk();
        checkForUpdates(false);
    }

    // ---- System bars -------------------------------------------------------

    private boolean isNight() {
        int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    private void setUpSystemBars() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            edgeToEdge(w);
            return;
        }
        // Android 8 to 10: classic bars, coloured to match the game.
        w.setStatusBarColor(BLUE);
        w.setNavigationBarColor(isNight() ? 0xFF0F141A : Color.WHITE);
        if (!isNight() && Build.VERSION.SDK_INT >= 27) {
            View d = w.getDecorView();
            d.setSystemUiVisibility(d.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    /** Android 11+: draw behind the bars and tell the page how much room they take. */
    @TargetApi(30)
    private void edgeToEdge(Window w) {
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setStatusBarContrastEnforced(false);
        w.setNavigationBarContrastEnforced(false);
        WindowInsetsController c = w.getInsetsController();
        if (c != null) {
            int both = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            // Light icons on the blue top bar; dark icons over the white tab bar in light mode.
            c.setSystemBarsAppearance(isNight() ? 0 : WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS, both);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> applyInsets(v, insets));
    }

    @TargetApi(30)
    private WindowInsets applyInsets(View v, WindowInsets insets) {
        android.graphics.Insets bars = insets.getInsets(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
        v.setPadding(0, 0, 0, ime); // keyboard open: the page shrinks to sit above it
        float d = getResources().getDisplayMetrics().density;
        insetTop = bars.top / d;
        insetLeft = bars.left / d;
        insetRight = bars.right / d;
        insetBottom = ime > 0 ? 0 : bars.bottom / d;
        pushInsets();
        return WindowInsets.CONSUMED;
    }

    private void pushInsets() {
        if (web == null) return;
        String js = "(function(s){s.setProperty('--sat','" + px(insetTop) + "');"
                + "s.setProperty('--sab','" + px(insetBottom) + "');"
                + "s.setProperty('--sal','" + px(insetLeft) + "');"
                + "s.setProperty('--sar','" + px(insetRight) + "');})(document.documentElement.style)";
        web.evaluateJavascript(js, null);
    }

    private static String px(float v) {
        return String.format(Locale.US, "%.1fpx", v);
    }

    // ---- Serving the game from the app --------------------------------------

    private WebResourceResponse serve(Uri u) {
        if (!HOST.equals(u.getHost())) return null; // anything else (fonts) goes to the network
        String path = u.getPath();
        if (path == null || !path.startsWith("/assets/")) return notFound();
        String asset = path.substring("/assets/".length());
        try {
            InputStream in = PAGE.equals(asset)
                    ? new ByteArrayInputStream(pageWithConfig())
                    : getAssets().open(asset);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            headers.put("Access-Control-Allow-Origin", "*");
            String mime = mime(asset);
            boolean text = mime.startsWith("text/") || mime.endsWith("javascript") || mime.endsWith("json");
            return new WebResourceResponse(mime, text ? "utf-8" : null, 200, "OK", headers, in);
        } catch (IOException e) {
            return notFound();
        }
    }

    /** The game page (bundled, or a newer one downloaded from GitHub), with a tiny config script added. */
    private byte[] pageWithConfig() throws IOException {
        String html = new String(readAll(getAssets().open(PAGE)), StandardCharsets.UTF_8);
        int version = versionOf(html);
        File saved = savedPage();
        if (saved.exists()) {
            try {
                String newer = new String(readAll(new java.io.FileInputStream(saved)), StandardCharsets.UTF_8);
                int v = versionOf(newer);
                if (v > version) {
                    html = newer;
                    version = v;
                }
            } catch (IOException ignored) {
            }
        }
        servedVersion = version;
        String cfg = "<script>window.PYQUEST_STANDALONE=true;"
                + (pyodideBundled ? "window.PYQUEST_PYODIDE_URL='" + BASE + "pyodide/';" : "")
                + "</script>";
        int i = html.indexOf("<head>");
        if (i >= 0) html = html.substring(0, i + 6) + cfg + html.substring(i + 6);
        return html.getBytes(StandardCharsets.UTF_8);
    }

    // ---- Updates -----------------------------------------------------------------

    private File savedPage() {
        return new File(getFilesDir(), "pyquest-page.html");
    }

    /** The highest game-page version this phone already has (bundled or downloaded). */
    private int pageVersionOnDisk() {
        int v = 0;
        try {
            v = versionOf(new String(readAll(getAssets().open(PAGE)), StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
        File saved = savedPage();
        if (saved.exists()) {
            try {
                v = Math.max(v, versionOf(new String(readAll(new java.io.FileInputStream(saved)), StandardCharsets.UTF_8)));
            } catch (IOException ignored) {
            }
        }
        return v;
    }

    private static int versionOf(String html) {
        Matcher m = VERSION_TAG.matcher(html);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private long installedVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }

    private String installedVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** Runs JavaScript in the game now, or as soon as the page has loaded. */
    private void notifyPage(String js) {
        runOnUiThread(() -> {
            if (web == null) return;
            if (pageReady) web.evaluateJavascript(js, null);
            else pendingJs.add(js);
        });
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "PyQuest-Android");
        c.setRequestProperty("Accept", "application/vnd.github+json");
        return c;
    }

    private static String httpGet(String url, int maxBytes) throws IOException {
        HttpURLConnection c = open(url);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            byte[] all = readAll(c.getInputStream());
            if (all.length > maxBytes) throw new IOException("too big");
            return new String(all, StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    /** Looks for a newer game page and a newer app on GitHub, in the background. */
    private void checkForUpdates(boolean manual) {
        new Thread(() -> {
            boolean found = false;
            try {
                String html = httpGet(RAW_PAGE, 4_000_000);
                int v = versionOf(html);
                if (v > servedVersion && html.length() > 20000 && html.contains("pyquestBack")) {
                    try (FileOutputStream out = new FileOutputStream(savedPage())) {
                        out.write(html.getBytes(StandardCharsets.UTF_8));
                    }
                    found = true;
                    notifyPage("window.pyquestUpdateReady&&pyquestUpdateReady()");
                }
            } catch (Exception ignored) {
            }
            try {
                JSONObject release = new JSONObject(httpGet(LATEST_RELEASE, 2_000_000));
                String tag = release.optString("tag_name", "");
                int dot = tag.lastIndexOf('.');
                long latest = dot >= 0 ? Long.parseLong(tag.substring(dot + 1)) : 0;
                JSONArray assets = release.optJSONArray("assets");
                String url = null;
                for (int i = 0; assets != null && i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url");
                }
                if (latest > installedVersionCode() && url != null && url.startsWith("https://github.com/" + REPO + "/")) {
                    apkUrl = url;
                    found = true;
                    notifyPage("window.pyquestAppUpdate&&pyquestAppUpdate(" + latest + ")");
                }
            } catch (Exception ignored) {
            }
            if (manual && !found) notifyPage("window.pyquestUpToDate&&pyquestUpToDate()");
        }).start();
    }

    private void startInstall() {
        if (apkUrl == null) {
            checkForUpdates(true);
            return;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            waitingForInstallPermission = true;
            notifyPage("window.pyquestUpdateNote&&pyquestUpdateNote('Turn on Allow from this source for PyQuest, then come back.')");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
            return;
        }
        downloadAndInstall();
    }

    /** Streams the new APK into an Android install session; Android then asks to confirm. */
    private void downloadAndInstall() {
        if (installing || apkUrl == null) return;
        installing = true;
        final String url = apkUrl;
        new Thread(() -> {
            PackageInstaller.Session session = null;
            try {
                PackageInstaller installer = getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params =
                        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(getPackageName());
                session = installer.openSession(installer.createSession(params));
                HttpURLConnection c = open(url);
                long total = c.getContentLengthLong();
                try (InputStream in = new BufferedInputStream(c.getInputStream());
                     OutputStream out = session.openWrite("PyQuest.apk", 0, total > 0 ? total : -1)) {
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int lastStep = -1, n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct / 5 != lastStep) {
                                lastStep = pct / 5;
                                notifyPage("window.pyquestUpdateProgress&&pyquestUpdateProgress(" + pct + ")");
                            }
                        }
                    }
                    session.fsync(out);
                } finally {
                    c.disconnect();
                }
                Intent status = new Intent(this, MainActivity.class).setAction(ACTION_INSTALL_STATUS);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pi = PendingIntent.getActivity(this, 1, status, flags);
                session.commit(pi.getIntentSender());
                session.close();
                session = null;
            } catch (Exception e) {
                if (session != null) session.abandon();
                notifyPage("window.pyquestUpdateError&&pyquestUpdateError()");
            } finally {
                installing = false;
            }
        }).start();
    }

    @SuppressWarnings("deprecation")
    private void handleInstallStatus(Intent intent) {
        if (intent == null || !ACTION_INSTALL_STATUS.equals(intent.getAction())) return;
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    startActivity(confirm);
                } catch (Exception e) {
                    notifyPage("window.pyquestUpdateError&&pyquestUpdateError()");
                }
            }
        } else if (status != PackageInstaller.STATUS_SUCCESS) {
            notifyPage("window.pyquestUpdateError&&pyquestUpdateError()");
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleInstallStatus(intent);
    }

    /** What the game page can ask the app to do. */
    private class Bridge {
        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(MainActivity.this::startInstall);
        }

        @JavascriptInterface
        public void checkForUpdates() {
            MainActivity.this.checkForUpdates(true);
        }

        @JavascriptInterface
        public String appVersion() {
            return installedVersionName();
        }
    }

    private static String mime(String p) {
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "application/javascript";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".zip")) return "application/zip";
        if (p.endsWith(".css")) return "text/css";
        return "application/octet-stream";
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    private boolean assetExists(String dir, String name) {
        try {
            String[] list = getAssets().list(dir);
            if (list == null) return false;
            for (String f : list) if (f.equals(name)) return true;
        } catch (IOException ignored) {
        }
        return false;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream src = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    // ---- Lifecycle -----------------------------------------------------------

    /** Back: close the reward sheet, then return to the trail, then leave the app. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("window.pyquestBack?pyquestBack():false", handled -> {
            if (!"true".equals(handled)) super.onBackPressed();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        if (waitingForInstallPermission && getPackageManager().canRequestPackageInstalls()) {
            waitingForInstallPermission = false;
            downloadAndInstall();
        }
    }

    @Override
    protected void onPause() {
        web.onPause();
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
