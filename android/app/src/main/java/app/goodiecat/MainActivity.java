package app.goodiecat;

import android.Manifest;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.net.http.SslError;
import android.os.Environment;
import android.text.InputType;
import android.view.View;
import android.view.WindowInsetsController;
import android.webkit.HttpAuthHandler;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.WebViewDatabase;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.util.Locale;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    // matches Goodiecat's default background so the system bar areas blend in
    static final int BACKGROUND = 0xFF0F1014;
    static final String SETUP_PAGE = "file:///android_asset/setup.html";

    WebView web;
    SwipeRefreshLayout swipe;
    boolean failed;
    Server server;
    // the address that currently answers: the home one, or the remote one when away
    String base = "";
    // assets/dashboard.js: settings gear + service panel, injected per page
    String dashboardJs;
    // one of dashboard.js's panels is showing, so Back should close it
    volatile boolean sheetOpen;
    // the bridge only acts for the dashboard and the setup page, never for a
    // service's own page opened inside the app
    volatile boolean trustedPage;
    // a service page was opened with "Open" (in the app), so its own links
    // stay in the app too until we're back on the dashboard
    boolean serviceInApp;
    // a service page asked for a file (e.g. adding a .torrent in qBittorrent)
    ValueCallback<Uri[]> filePicked;
    static final int PICK_FILE = 2;
    FrameLayout root;
    // a video shown full screen, and how to tell the page it's closed
    View fullscreen;
    WebChromeClient.CustomViewCallback fullscreenDone;
    // after (re)connecting, the dashboard becomes the start of the history so
    // Back never returns to the setup or error page
    boolean clearHistoryNext;
    boolean resumed;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        server = Server.load(this);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        // show services' own pages the way the phone's browser does: pages
        // without a mobile layout fit the screen instead of overflowing, pinch
        // zoom works, and the system font size doesn't blow up dense UIs
        web.getSettings().setUseWideViewPort(true);
        web.getSettings().setLoadWithOverviewMode(true);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        web.getSettings().setTextZoom(100);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        // file uploads and the alert / confirm boxes services use
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePicked != null) filePicked.onReceiveValue(null);
                filePicked = callback;
                try {
                    startActivityForResult(params.createIntent(), PICK_FILE);
                } catch (Exception e) {
                    filePicked = null;
                    return false;
                }
                return true;
            }

            // a service's video player going full screen (Jellyfin, Plex, ...)
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (fullscreen != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                fullscreen = view;
                fullscreenDone = callback;
                root.addView(view, new FrameLayout.LayoutParams(-1, -1));
                if (Build.VERSION.SDK_INT >= 30) {
                    getWindow().getInsetsController().hide(WindowInsets.Type.systemBars());
                    getWindow().getInsetsController().setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }

            @Override
            public void onHideCustomView() {
                exitFullscreen();
            }
        });
        web.addJavascriptInterface(new Bridge(), "GoodiecatApp");
        dashboardJs = readAsset("dashboard.js");
        // files a service offers (an exported .torrent, a document, a backup)
        web.setDownloadListener(this::download);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri url = req.getUrl();
                String scheme = url.getScheme() == null ? "" : url.getScheme().toLowerCase();
                // magnet:, mailto:, tel:, intent: ... go to whichever app handles them
                if (!scheme.equals("http") && !scheme.equals("https")) {
                    openInBrowser(url);
                    return true;
                }
                if (isDashboard(url.toString())) return false;
                boolean ours = server.ownsHost(url.getHost());
                // A redirect belongs to a page the app already chose to show here
                // (a reverse proxy's login, a service sending you to its start
                // page), and a service opened in the app keeps its own pages here
                if (req.isRedirect() || (serviceInApp && (ours || sameHost(url, view.getUrl())))) {
                    Uri reachable = viaWorkingAddress(url);
                    if (reachable.equals(url)) return false;
                    view.loadUrl(reachable.toString());
                    return true;
                }
                // a service link tapped outside the panel, and everything else
                // (GitHub, IMDb, ...) opens in the browser
                openInBrowser(ours ? viaWorkingAddress(url) : url);
                return true;
            }

            @Override
            public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
                if (clearHistoryNext && isDashboard(url)) {
                    clearHistoryNext = false;
                    view.clearHistory();
                }
                boolean setup = url.startsWith(SETUP_PAGE);
                trustedPage = isDashboard(url) || setup;
                // any other page shown in the app is a service's (or its login)
                serviceInApp = !trustedPage;
                // pull-to-refresh fights the inner scrolling of the services' own
                // pages, so keep it to the dashboard, setup and error pages
                swipe.setEnabled(failed || trustedPage);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                swipe.setRefreshing(false);
                if (isDashboard(url)) view.evaluateJavascript(dashboardJs, null);
                matchPageColors();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (!req.isForMainFrame()) return;
                showError(false);
            }

            // https with a certificate the phone doesn't trust (self-signed, or
            // the user's own CA not installed on the phone): never load it anyway
            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                Toast.makeText(MainActivity.this, "Blocked " + Uri.parse(error.getUrl()).getHost()
                        + ": its certificate isn't trusted by this phone", Toast.LENGTH_LONG).show();
            }

            // services (or a proxy in front of them) that ask for a username and password
            @Override
            public void onReceivedHttpAuthRequest(WebView view, HttpAuthHandler handler, String host, String realm) {
                askLogin(handler, host, realm);
            }
        });

        swipe = new SwipeRefreshLayout(this);
        swipe.addView(web);
        // only pull to refresh when the page itself is scrolled to the top
        swipe.setOnChildScrollUpCallback((parent, child) -> web.getScrollY() > 0);
        swipe.setOnRefreshListener(() -> {
            if (failed) connect();
            else web.reload();
        });
        swipe.setBackgroundColor(BACKGROUND);
        web.setBackgroundColor(BACKGROUND);
        // Android 15+ draws apps edge-to-edge; keep the page clear of the status
        // bar, nav bar, notch and keyboard instead of sliding under them
        if (Build.VERSION.SDK_INT >= 30) {
            swipe.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        root = new FrameLayout(this);
        root.addView(swipe);
        setContentView(root);
        // Android 16 stops calling onBackPressed for apps targeting it
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        getWindow().getDecorView().setBackgroundColor(BACKGROUND);

        if (openConnectLink(getIntent())) return;
        if (!server.isConfigured()) {
            showSetup();
            return;
        }
        // always reconnect: the working address may have changed since last time
        connect();

        // background check that alerts when a container goes down; a failure
        // here must never stop the dashboard itself from opening
        applyAlertSettings();
        // also check right away, so opening the app refreshes the alerts
        new Thread(() -> {
            try {
                StatusJob.check(getApplicationContext());
            } catch (Exception ignored) {
            }
        }).start();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        openConnectLink(intent);
    }

    // goodiecat://connect?address=…&token=…, from the code the installer shows.
    // Any web page could hold such a link, so it's asked about first.
    boolean openConnectLink(Intent intent) {
        Uri link = intent == null ? null : intent.getData();
        if (link == null || !"goodiecat".equals(link.getScheme()) || !"connect".equals(link.getHost())) return false;
        // not again when the screen is rebuilt or the app reopened from recents
        intent.setData(null);
        String address = Server.normalize(String.valueOf(link.getQueryParameter("address")));
        String host = Server.host(address);
        if (host == null || host.isEmpty() || !(address.startsWith("http://") || address.startsWith("https://"))) return false;
        String token = link.getQueryParameter("token");
        if (!server.isConfigured()) showSetup();
        else if (base.isEmpty()) connect();
        new AlertDialog.Builder(this)
                .setTitle("Connect to your Goodiecat?")
                .setMessage("At " + address.replaceFirst("^https?://", "")
                        + (server.isConfigured() ? ". It takes the place of the one this app uses now." : ". Only say yes if you scanned its code yourself."))
                .setPositiveButton("Connect", (d, w) -> tryServer(address, "", token == null ? "" : token))
                .setNegativeButton("Not now", null)
                .show();
        return true;
    }

    boolean isDashboard(String url) {
        if (url == null || base.isEmpty()) return false;
        // scheme and host aren't case-sensitive
        String u = url.toLowerCase(Locale.ROOT);
        String b = base.toLowerCase(Locale.ROOT);
        return u.equals(b) || u.startsWith(b + "/");
    }

    static boolean sameHost(Uri a, String b) {
        if (b == null || a.getHost() == null) return false;
        return a.getHost().equalsIgnoreCase(Uri.parse(b).getHost());
    }

    void exitFullscreen() {
        if (fullscreen == null) return;
        root.removeView(fullscreen);
        fullscreen = null;
        if (fullscreenDone != null) fullscreenDone.onCustomViewHidden();
        fullscreenDone = null;
        if (Build.VERSION.SDK_INT >= 30) getWindow().getInsetsController().show(WindowInsets.Type.systemBars());
    }

    // The bars' area takes the page's own background, and their icons turn dark
    // on light pages, so light themes and services don't get a black frame
    void matchPageColors() {
        web.evaluateJavascript("(function(){var d=document.body&&getComputedStyle(document.body).backgroundColor;"
                + "if(!d||d==='rgba(0, 0, 0, 0)'||d==='transparent')d=getComputedStyle(document.documentElement).backgroundColor;"
                + "return d||''})()", value -> {
            int color = parseCssColor(value);
            if (color == 0) color = web.getUrl() != null && web.getUrl().startsWith("http") && !isDashboard(web.getUrl())
                    ? 0xFFFFFFFF : BACKGROUND; // a page with no background is white
            swipe.setBackgroundColor(color);
            root.setBackgroundColor(color);
            if (Build.VERSION.SDK_INT >= 30) {
                double lum = 0.299 * ((color >> 16) & 0xFF) + 0.587 * ((color >> 8) & 0xFF) + 0.114 * (color & 0xFF);
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                getWindow().getInsetsController().setSystemBarsAppearance(lum > 150 ? light : 0, light);
            }
        });
    }

    // "\"rgb(15, 16, 20)\"" -> 0xFF0F1014; 0 when transparent or unreadable
    static int parseCssColor(String js) {
        if (js == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)(?:,\\s*([\\d.]+))?\\)").matcher(js);
        if (!m.find()) return 0;
        if (m.group(4) != null && Double.parseDouble(m.group(4)) < 0.5) return 0;
        return 0xFF000000 | Integer.parseInt(m.group(1)) << 16 | Integer.parseInt(m.group(2)) << 8 | Integer.parseInt(m.group(3));
    }

    // hand a file a service offers to Android's download manager, with the
    // page's login cookies so protected downloads work too
    void download(String url, String userAgent, String disposition, String mime, long length) {
        try {
            Uri uri = Uri.parse(url);
            String name = URLUtil.guessFileName(url, disposition, mime);
            DownloadManager.Request req = new DownloadManager.Request(uri)
                    .setMimeType(mime)
                    .addRequestHeader("User-Agent", userAgent)
                    .setTitle(name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) req.addRequestHeader("Cookie", cookies);
            getSystemService(DownloadManager.class).enqueue(req);
            Toast.makeText(this, "Downloading " + name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            // blob: and data: links, or no download manager: let the browser try
            openInBrowser(Uri.parse(url));
        }
    }

    // a username / password box for http logins; remembered per site
    void askLogin(HttpAuthHandler handler, String host, String realm) {
        WebViewDatabase db = WebViewDatabase.getInstance(this);
        String[] saved = db.getHttpAuthUsernamePassword(host, realm);
        if (handler.useHttpAuthUsernamePassword() && saved != null && saved.length == 2 && saved[0] != null) {
            handler.proceed(saved[0], saved[1]);
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        EditText user = new EditText(this);
        user.setHint("Username");
        user.setSingleLine();
        EditText pass = new EditText(this);
        pass.setHint("Password");
        pass.setSingleLine();
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(user);
        box.addView(pass);
        new AlertDialog.Builder(this)
                .setTitle("Sign in to " + host)
                .setMessage(realm == null || realm.isEmpty() ? null : realm)
                .setView(box)
                .setPositiveButton("Sign in", (d, w) -> {
                    db.setHttpAuthUsernamePassword(host, realm, user.getText().toString(), pass.getText().toString());
                    handler.proceed(user.getText().toString(), pass.getText().toString());
                })
                .setNegativeButton("Cancel", (d, w) -> handler.cancel())
                .setOnCancelListener(d -> handler.cancel())
                .show();
    }

    // called from assets/dashboard.js and assets/setup.html, which draw their
    // own UI in the page
    class Bridge {
        @JavascriptInterface
        public String getAlertSettings() {
            if (!trustedPage) return "{}";
            SharedPreferences prefs = getSharedPreferences(StatusJob.PREFS, MODE_PRIVATE);
            return "{\"down\":" + StatusJob.alertDown(prefs) + ",\"up\":" + StatusJob.alertUp(prefs) + "}";
        }

        @JavascriptInterface
        public void setAlertSettings(boolean down, boolean up) {
            if (!trustedPage) return;
            getSharedPreferences(StatusJob.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(StatusJob.KEY_ALERT_DOWN, down)
                    .putBoolean(StatusJob.KEY_ALERT_UP, up)
                    .apply();
            runOnUiThread(MainActivity.this::applyAlertSettings);
        }

        // without a token the panel still opens pages, it just can't control
        @JavascriptInterface
        public boolean canControl() {
            return trustedPage && !server.token.isEmpty();
        }

        @JavascriptInterface
        public void control(String name, String image, String action) {
            if (!trustedPage) return;
            runOnUiThread(() -> controlContainer(name, image, action));
        }

        // the service panel's "Open" (in the app) and "Open in browser"
        @JavascriptInterface
        public void openService(String url, boolean inApp) {
            if (!trustedPage) return;
            runOnUiThread(() -> {
                Uri target = viaWorkingAddress(Uri.parse(url));
                if (inApp) {
                    serviceInApp = true;
                    web.loadUrl(target.toString());
                } else {
                    openInBrowser(target);
                }
            });
        }

        @JavascriptInterface
        public void sheetOpen(boolean open) {
            sheetOpen = open;
        }

        @JavascriptInterface
        public String serverLabel() {
            return trustedPage ? base : "";
        }

        @JavascriptInterface
        public void openServerSettings() {
            if (!trustedPage) return;
            runOnUiThread(MainActivity.this::showSetup);
        }

        @JavascriptInterface
        public String getServer() {
            if (!trustedPage) return "{}";
            try {
                return new JSONObject()
                        .put("home", server.home)
                        .put("remote", server.remote)
                        .put("hasToken", !server.token.isEmpty())
                        .toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        // from the setup page: check the address answers, then save and open it
        @JavascriptInterface
        public void saveServer(String home, String remote, String token, boolean keepToken) {
            if (!trustedPage) return;
            tryServer(home, remote, keepToken ? server.token : token);
        }

        // the setup page looks for Goodiecat on this Wi-Fi: each one found is
        // told to it as it answers, then that the search is over
        @JavascriptInterface
        public void find() {
            if (!trustedPage) return;
            Finder old = finder;
            if (old != null) old.stopped = true;
            Finder f = new Finder();
            finder = f;
            new Thread(() -> {
                f.search(Server.port(server.home), server.token, x -> runOnUiThread(() -> {
                    if (finder == f) web.evaluateJavascript("window.setupFound && setupFound("
                            + JSONObject.quote(x.base) + "," + JSONObject.quote(x.name) + ")", null);
                }));
                runOnUiThread(() -> {
                    if (finder == f) web.evaluateJavascript("window.setupSearched && setupSearched()", null);
                });
            }).start();
        }
    }

    Finder finder;

    // checks the address answers, then saves and opens it
    void tryServer(String home, String remote, String token) {
            String h = Server.normalize(home);
            String r = Server.normalize(remote);
            String t = token;
            new Thread(() -> {
                Server.Probe homeP = h.isEmpty() ? new Server.Probe(null, false) : Server.probe(h, 3000);
                Server.Probe remoteP = r.isEmpty() ? new Server.Probe(null, false) : Server.probe(r, 6000);
                runOnUiThread(() -> {
                    if (h.isEmpty()) {
                        setupResult(false, "Enter your Goodiecat address");
                    } else if (homeP.base == null && remoteP.base == null) {
                        setupResult(false, homeP.certProblem || remoteP.certProblem
                                ? "Goodiecat answered, but its https certificate isn't trusted by this phone. "
                                  + "Install your certificate authority on the phone, or use http:// at home."
                                : "Couldn't reach Goodiecat at that address. Check the address and port, "
                                  + "and that the phone is on the same network (or VPN).");
                    } else {
                        // keep the address it really answers on (http -> https etc.)
                        String home2 = homeP.base != null ? homeP.base : h;
                        String remote2 = remoteP.base != null ? remoteP.base : r;
                        // alerts remember which containers were up; that's per server
                        if (!home2.equalsIgnoreCase(server.home)) {
                            getSharedPreferences(StatusJob.PREFS, MODE_PRIVATE).edit()
                                    .remove("up").remove("down").apply();
                        }
                        if (finder != null) finder.stopped = true;
                        Server.save(MainActivity.this, home2, remote2, t);
                        server = Server.load(MainActivity.this);
                        applyAlertSettings();
                        connect();
                    }
                });
            }).start();
    }

    // Dashboard links usually use the home address; swap in whichever one works
    // right now (same machine and ports, e.g. over Tailscale)
    Uri viaWorkingAddress(Uri url) {
        String want = Server.host(base);
        if (!server.ownsHost(url.getHost()) || want.isEmpty() || want.equalsIgnoreCase(url.getHost())) return url;
        String port = url.getPort() > 0 ? ":" + url.getPort() : "";
        return url.buildUpon().encodedAuthority(want + port).build();
    }

    void openInBrowser(Uri url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (Exception e) {
            Toast.makeText(this, "No browser to open " + url.getHost(), Toast.LENGTH_LONG).show();
        }
    }

    void setupResult(boolean ok, String message) {
        if (web.getUrl() == null || !web.getUrl().startsWith(SETUP_PAGE)) {
            if (!ok) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            return;
        }
        web.evaluateJavascript("window.setupResult && setupResult(" + ok + "," + JSONObject.quote(message) + ")", null);
    }

    void showSetup() {
        failed = false;
        web.loadUrl(SETUP_PAGE);
    }

    String readAsset(String file) {
        try (InputStream in = getAssets().open(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    // the page's own toast when it's the dashboard, Android's otherwise
    void toast(String message, boolean ok) {
        if (isDashboard(web.getUrl())) {
            web.evaluateJavascript("window.gcToast && gcToast(" + JSONObject.quote(message) + "," + ok + ")", null);
        } else {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
    }

    // start / stop / restart a container through Goodiecat (service panel)
    void controlContainer(String name, String image, String action) {
        String verb = action.equals("stop") ? "Stopping" : action.equals("start") ? "Starting" : "Restarting";
        toast(verb + " " + name + "…", true);
        String target = base;
        String token = server.token;
        new Thread(() -> {
            String result;
            boolean ok = false;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        target + "/api/goodiecat/containers/" + action).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(40000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty(Server.TOKEN_HEADER, token);
                JSONObject body = new JSONObject().put("name", name).put("image", image);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.toString().getBytes("UTF-8"));
                }
                int code = c.getResponseCode();
                InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                if (in != null) {
                    byte[] b = new byte[4096];
                    for (int n; (n = in.read(b)) > 0; ) buf.write(b, 0, n);
                }
                c.disconnect();
                JSONObject res = new JSONObject(buf.toString("UTF-8"));
                ok = res.optBoolean("ok");
                result = ok
                        ? name + (action.equals("stop") ? " stopped" : action.equals("start") ? " started" : " restarted")
                        : "Couldn't " + action + " " + name + ": " + res.optString("error");
            } catch (Exception e) {
                result = "Couldn't reach Goodiecat to " + action + " " + name;
            }
            String message = result;
            boolean success = ok;
            runOnUiThread(() -> {
                toast(message, success);
                // show the new state now rather than at the next widget refresh
                // (after a moment, so the toast is seen first)
                if (success) web.postDelayed(() -> {
                    if (isDashboard(web.getUrl())) web.reload();
                }, 1800);
            });
        }).start();
    }

    // background checks only run while at least one alert is switched on
    void applyAlertSettings() {
        SharedPreferences prefs = getSharedPreferences(StatusJob.PREFS, MODE_PRIVATE);
        boolean any = server.isConfigured() && (StatusJob.alertDown(prefs) || StatusJob.alertUp(prefs));
        // a failure here must never stop the dashboard itself from opening
        try {
            if (any) StatusJob.schedule(this);
            else StatusJob.cancel(this);
        } catch (RuntimeException ignored) {
        }
        if (any && Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    // picks whichever address answers, off the main thread
    void connect() {
        swipe.setRefreshing(true);
        new Thread(() -> {
            Server.Probe first = server.reachableBase();
            // the home address stopped answering: the router may have given the
            // computer a new one, so it's looked for on this Wi-Fi
            String moved = first.base == null ? findAgain() : null;
            Server.Probe found = moved != null ? new Server.Probe(moved, false) : first;
            if (first.base != null && !first.base.equals(server.home) && first.base.equals(server.remote)) {
                // open through the remote address already; at home, learn the new one quietly
                new Thread(this::findAgain).start();
            }
            runOnUiThread(() -> {
                if (found.base == null) {
                    showError(found.certProblem);
                    return;
                }
                failed = false;
                base = found.base;
                clearHistoryNext = true;
                web.loadUrl(base + "/");
            });
        }).start();
    }

    // Looks for this same Goodiecat at a new address on the Wi-Fi; when it's
    // there (it knows the app token), that's its home address from now on.
    // One that can't prove it is left for the person to pick in the settings.
    String findAgain() {
        Server s = server;
        if (s.token.isEmpty() || !Server.isHomeAddress(s.home)) return null;
        Finder f = new Finder();
        String[] at = {null};
        f.search(Server.port(s.home), s.token, x -> {
            if (!x.proven) return;
            at[0] = x.base;
            f.stopped = true;
        });
        if (at[0] == null || at[0].equals(s.home)) return at[0];
        runOnUiThread(() -> {
            // (not when another server was set up meanwhile)
            if (!server.home.equals(s.home)) return;
            Server.save(this, at[0], s.remote, s.token);
            server = Server.load(this);
        });
        return at[0];
    }

    // Coming back to the app after leaving home (or arriving home): if the
    // address in use stopped answering, switch to the one that does
    @Override
    protected void onResume() {
        super.onResume();
        if (!resumed) {
            resumed = true;
            return;
        }
        if (!server.isConfigured() || server.bases().size() < 2) return;
        String url = web.getUrl();
        if (!failed && (url == null || !isDashboard(url))) return;
        String current = base;
        new Thread(() -> {
            if (!failed && !current.isEmpty() && Server.reachable(current, 1500)) return;
            Server.Probe found = server.reachableBase();
            if (found.base == null || (found.base.equals(current) && !failed)) return;
            runOnUiThread(this::connect);
        }).start();
    }

    void showError(boolean certProblem) {
        failed = true;
        swipe.setRefreshing(false);
        String remoteHint = certProblem
                ? "It answered, but its https certificate isn't trusted by this phone. Install your certificate "
                  + "authority on the phone (Settings, Security, Encryption &amp; credentials), or use http:// at home."
                : server.remote.isEmpty()
                ? "Away from home? Add a remote address (for example over Tailscale) in the server settings."
                : "Away from home? Make sure your VPN or Tailscale is on.";
        web.loadDataWithBaseURL(SETUP_PAGE, "<body style='background:#0f1014;color:#d6d9e0;font:17px sans-serif;padding:28px;line-height:1.5'>"
                + "<h2 style='margin:0 0 12px'>Can't reach Goodiecat</h2>"
                + "<p>Tried " + escape(String.join(" and ", server.bases())) + ".</p>"
                + "<p>" + remoteHint + "</p><p>Pull down to try again.</p>"
                + "<p><a style='display:inline-block;margin-top:8px;padding:12px 20px;border-radius:14px;background:#a78bfa;color:#160f2b;font-weight:600;text-decoration:none' href='#' "
                + "onclick='GoodiecatApp.openServerSettings();return false'>Look for it</a></p></body>",
                "text/html", "utf-8", null);
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == PICK_FILE && filePicked != null) {
            filePicked.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
            filePicked = null;
            return;
        }
        super.onActivityResult(request, result, data);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // keep service logins (cookies) across app restarts
        CookieManager.getInstance().flush();
    }

    // Back from a service's page goes straight to the dashboard, however many
    // pages (or redirects) the service added to the history
    boolean backToDashboard() {
        String url = web.getUrl();
        if (failed || base.isEmpty() || url == null || isDashboard(url) || url.startsWith(SETUP_PAGE)) return false;
        WebBackForwardList history = web.copyBackForwardList();
        for (int i = history.getCurrentIndex() - 1; i >= 0; i--) {
            if (isDashboard(history.getItemAtIndex(i).getUrl())) {
                web.goBackOrForward(i - history.getCurrentIndex());
                return true;
            }
        }
        web.loadUrl(base + "/");
        return true;
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    // Back closes an open panel, then steps back through pages, then exits
    void handleBack() {
        if (fullscreen != null) {
            exitFullscreen();
        } else if (sheetOpen) {
            sheetOpen = false;
            web.evaluateJavascript("window.gcCloseSheet && gcCloseSheet()", null);
        } else if (backToDashboard()) {
            serviceInApp = false;
        } else if (!failed && web.canGoBack()) {
            web.goBack();
        } else if (server.isConfigured() && web.getUrl() != null && web.getUrl().startsWith(SETUP_PAGE) && !base.isEmpty()) {
            web.loadUrl(base + "/");
        } else {
            finish();
        }
    }
}
