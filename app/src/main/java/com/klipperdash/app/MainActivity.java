package com.klipperdash.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Environment;
import android.provider.Settings;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * The whole UI lives in app/src/main/assets/index.html.
 * This activity only hosts it in a WebView and adds a few native helpers
 * (window.KlipperBridge in JavaScript).
 */
public class MainActivity extends Activity {

    private WebView web;
    private FrameLayout root;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);                 // localStorage: printers, theme, language
        s.setMediaPlaybackRequiresUserGesture(false); // camera starts without a tap
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);  // lets the page talk to Moonraker without CORS setup
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.setBackgroundColor(Color.parseColor("#111214"));
        web.addJavascriptInterface(new Bridge(), "KlipperBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                openExternal(u.toString()); // links (e.g. Ko-fi) open in the browser
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }

            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreenView != null) { callback.onCustomViewHidden(); return; }
                fullscreenView = view;
                fullscreenCallback = callback;
                root.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                setSystemBarsHidden(true);
            }

            @Override
            public void onHideCustomView() {
                if (fullscreenView == null) return;
                root.removeView(fullscreenView);
                fullscreenView = null;
                if (fullscreenCallback != null) fullscreenCallback.onCustomViewHidden();
                fullscreenCallback = null;
                setSystemBarsHidden(false);
            }
        });

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onPause() {
        web.evaluateJavascript("window.appPause && appPause()", null); // free the camera stream
        super.onPause();
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingApk != null && canInstall()) { Uri u = pendingApk; pendingApk = null; openInstaller(u); }
        web.onResume();
        web.evaluateJavascript("window.appResume && appResume()", null); // reconnect camera right away
    }

    @Override
    protected void onDestroy() {
        if (downloadDone != null) try { unregisterReceiver(downloadDone); } catch (Exception ignored) { }
        web.destroy();
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (fullscreenView != null) {
            web.getWebChromeClient().onHideCustomView();
            return;
        }
        // Let the page close an open sheet/menu first; leave the app only if it did nothing.
        web.evaluateJavascript("window.appBack ? appBack() : false", result -> {
            if (!"true".equals(result)) finish();
        });
    }

    private void openExternal(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Exception ignored) { }
    }

    @SuppressWarnings("deprecation")
    private void setSystemBarsHidden(boolean hidden) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c == null) return;
            if (hidden) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            } else c.show(WindowInsets.Type.systemBars());
        } else {
            w.getDecorView().setSystemUiVisibility(hidden
                    ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    : 0);
        }
    }

    @SuppressWarnings("deprecation")
    private void applyBarColor(int color, boolean lightBars) {
        Window w = getWindow();
        w.setStatusBarColor(color);
        w.setNavigationBarColor(color);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(lightBars ? mask : 0, mask);
            }
        } else {
            View d = w.getDecorView();
            int f = d.getSystemUiVisibility();
            f = lightBars ? (f | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) : (f & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
            d.setSystemUiVisibility(f);
        }
        web.setBackgroundColor(color);
    }

    /** Available in JavaScript as window.KlipperBridge */
    // ---- in-app update: download the APK with DownloadManager, then open Android's installer ----
    private long updateDownloadId = -1;
    private Uri pendingApk;          // downloaded APK waiting for the "install unknown apps" permission
    private BroadcastReceiver downloadDone;

    private boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    private void openInstaller(Uri apk) {
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(apk, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(i); } catch (Exception e) { toastJs("Could not open the installer"); }
    }

    private void toastJs(String msg) {
        runOnUiThread(() -> web.evaluateJavascript("window.toast&&toast(" + org.json.JSONObject.quote(msg) + ")", null));
    }

    @SuppressLint({"UnspecifiedRegisterReceiverFlag", "WrongConstant"})
    private void downloadUpdate(String url, String fileName) {
        DownloadManager dm = getSystemService(DownloadManager.class);
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, fileName);
        updateDownloadId = dm.enqueue(r);
        if (downloadDone == null) {
            downloadDone = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent in) {
                    long id = in.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                    if (id != updateDownloadId) return;
                    Uri apk = dm.getUriForDownloadedFile(id);
                    if (apk == null) { toastJs("Download failed"); return; }
                    if (canInstall()) openInstaller(apk);
                    else { // one-time: allow this app to install updates
                        pendingApk = apk;
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
                    }
                }
            };
            IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(downloadDone, f, Context.RECEIVER_EXPORTED);
            else registerReceiver(downloadDone, f);
        }
    }

    private class Bridge {
        @JavascriptInterface
        public String lang() { return Locale.getDefault().toLanguageTag(); }

        /** Installed app version (versionName), for the in-app update check. */
        @JavascriptInterface
        public String version() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
            catch (Exception e) { return "0"; }
        }

        @JavascriptInterface
        public void openUrl(String url) { runOnUiThread(() -> openExternal(url)); }

        /** Downloads the update APK and opens the system installer when done. */
        @JavascriptInterface
        public void downloadUpdate(String url, String fileName) {
            runOnUiThread(() -> {
                try { MainActivity.this.downloadUpdate(url, fileName); }
                catch (Exception e) { openExternal(url); } // fallback: browser
            });
        }

        /** Printers + notification settings for the background service. */
        @JavascriptInterface
        public void saveConfig(String json) {
            getSharedPreferences(PrinterMonitorService.PREFS, MODE_PRIVATE).edit().putString("json", json).apply();
            runOnUiThread(() -> PrinterMonitorService.sync(MainActivity.this));
        }

        @JavascriptInterface
        public void requestNotifPermission() {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
            }
        }

        @JavascriptInterface
        public void testNotif(int index) {
            new Thread(() -> {
                try {
                    JSONObject cfg = PrinterMonitorService.loadConfig(MainActivity.this);
                    JSONArray ps = cfg.getJSONArray("printers");
                    JSONObject p = ps.getJSONObject(Math.min(index, ps.length() - 1));
                    PrinterMonitorService.post(MainActivity.this, p, p.optString("name") + " – Test",
                            "#test", true);
                } catch (Exception ignored) { }
            }).start();
        }

        @JavascriptInterface
        public void setBarColor(String hex, boolean light) {
            runOnUiThread(() -> {
                try { applyBarColor(Color.parseColor(hex), light); } catch (Exception ignored) { }
            });
        }
    }
}
