package com.hydrox420.pyquest;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * PyQuest: one full-screen WebView running the game from the app's own assets.
 * Pages are served from https://appassets.androidplatform.net/assets/ so the game
 * gets a real https origin (saved progress, Web Workers), and Python (Pyodide) is
 * served from the app too when the build bundled it, so it works offline.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String BASE = "https://" + HOST + "/assets/";
    private static final String PAGE = "pyquest/index.html";
    private static final int BLUE = 0xFF2F6AA0;

    private FrameLayout root;
    private WebView web;
    private boolean pyodideBundled;
    private float insetTop, insetBottom, insetLeft, insetRight;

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
            public void onPageFinished(WebView view, String url) {
                pushInsets();
            }
        });

        if (state == null || web.restoreState(state) == null) {
            web.loadUrl(BASE + PAGE);
        }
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

    /** The game page, with a tiny config script added at the top of <head>. */
    private byte[] pageWithConfig() throws IOException {
        String html = new String(readAll(getAssets().open(PAGE)), StandardCharsets.UTF_8);
        String cfg = "<script>window.PYQUEST_STANDALONE=true;"
                + (pyodideBundled ? "window.PYQUEST_PYODIDE_URL='" + BASE + "pyodide/';" : "")
                + "</script>";
        int i = html.indexOf("<head>");
        if (i >= 0) html = html.substring(0, i + 6) + cfg + html.substring(i + 6);
        return html.getBytes(StandardCharsets.UTF_8);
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
