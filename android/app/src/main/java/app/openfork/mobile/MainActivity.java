package app.openfork.mobile;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Two panes sharing the screen: the OpenFork web UI ("Chat", rendered with a desktop
 * layout) and the agent's persistent browser ("Navegador"). Both stay alive underneath
 * each other so the agent can keep working on the browser while you chat.
 */
public class MainActivity extends Activity implements Engine.Listener {
    private Prefs prefs;
    private Engine engine;
    private HostServer host;
    private WebView chat;
    private LinearLayout pageBrowser;
    private FrameLayout container;
    private EditText urlBar;
    private Button btnChat, btnBrowser, btnTabs;
    private TextView dot;
    private boolean browserFront = false;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            boolean ok = host.isConnected();
            dot.setTextColor(ok ? Color.rgb(46, 160, 67) : Color.rgb(215, 58, 73));
            h.postDelayed(this, 2000);
        }
    };

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        engine = Engine.get(this);
        host = HostServer.get(this);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        startForegroundService(new Intent(this, BrowserService.class));
        engine.attach(container);
        engine.setListener(this);
        chat.loadUrl(prefs.serverUrl());
        showChat();
        h.post(poll);
    }

    @SuppressLint({"SetJavaScriptEnabled", "ClickableViewAccessibility"})
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);

        // ---- top bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(30, 30, 34));
        btnChat = barButton("Chat");
        btnBrowser = barButton("Navegador");
        btnChat.setOnClickListener(v -> {
            if (!browserFront) {
                chat.reload();
            }
            showChat();
        });
        btnBrowser.setOnClickListener(v -> showBrowser());
        dot = new TextView(this);
        dot.setText("●");
        dot.setTextSize(18);
        dot.setPadding(dp(10), 0, dp(10), 0);
        dot.setOnClickListener(v -> Toast.makeText(this, "Navegador para el agente: " + host.statusText()
                + (host.lastError().isEmpty() ? "" : "\n" + host.lastError()), Toast.LENGTH_LONG).show());
        Button less = barButton("A−");
        Button more = barButton("A+");
        Button cfg = barButton("⚙");
        less.setOnClickListener(v -> changeWidth(100));   // wider layout = smaller UI
        more.setOnClickListener(v -> changeWidth(-100));  // narrower layout = bigger UI
        cfg.setOnClickListener(v -> showSettings());
        bar.addView(btnChat, new LinearLayout.LayoutParams(0, dp(48), 1f));
        bar.addView(btnBrowser, new LinearLayout.LayoutParams(0, dp(48), 1.4f));
        bar.addView(dot, new LinearLayout.LayoutParams(-2, dp(48)));
        bar.addView(less, new LinearLayout.LayoutParams(dp(44), dp(48)));
        bar.addView(more, new LinearLayout.LayoutParams(dp(44), dp(48)));
        bar.addView(cfg, new LinearLayout.LayoutParams(dp(44), dp(48)));
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        // ---- body: browser pane under, chat on top
        FrameLayout body = new FrameLayout(this);
        pageBrowser = new LinearLayout(this);
        pageBrowser.setOrientation(LinearLayout.VERTICAL);
        pageBrowser.setBackgroundColor(Color.WHITE);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        Button back = barButton("◀"), fwd = barButton("▶"), reload = barButton("⟳"), plus = barButton("＋");
        btnTabs = barButton("▾");
        for (Button x : new Button[]{back, fwd, reload}) {
            x.setTextColor(Color.BLACK);
            nav.addView(x, new LinearLayout.LayoutParams(dp(52), dp(48)));
        }
        View spacer = new View(this);
        nav.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        plus.setTextColor(Color.BLACK);
        btnTabs.setTextColor(Color.BLACK);
        nav.addView(plus, new LinearLayout.LayoutParams(dp(52), dp(48)));
        nav.addView(btnTabs, new LinearLayout.LayoutParams(dp(64), dp(48)));
        pageBrowser.addView(nav, new LinearLayout.LayoutParams(-1, -2));

        urlBar = new EditText(this);
        urlBar.setSingleLine(true);
        urlBar.setHint("Escribe una dirección o busca");
        urlBar.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlBar.setImeOptions(EditorInfo.IME_ACTION_GO);
        urlBar.setTextSize(15);
        urlBar.setOnEditorActionListener((v, actionId, e) -> {
            goToUrl(urlBar.getText().toString());
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            imm.hideSoftInputFromWindow(urlBar.getWindowToken(), 0);
            return true;
        });
        pageBrowser.addView(urlBar, new LinearLayout.LayoutParams(-1, dp(48)));

        container = new FrameLayout(this);
        container.setBackgroundColor(Color.WHITE);
        pageBrowser.addView(container, new LinearLayout.LayoutParams(-1, 0, 1f));

        back.setOnClickListener(v -> {
            Engine.Tab t = engine.activeTab();
            if (t != null && t.wv.canGoBack()) t.wv.goBack();
        });
        fwd.setOnClickListener(v -> {
            Engine.Tab t = engine.activeTab();
            if (t != null && t.wv.canGoForward()) t.wv.goForward();
        });
        reload.setOnClickListener(v -> {
            Engine.Tab t = engine.activeTab();
            if (t != null) t.wv.reload();
        });
        plus.setOnClickListener(v -> engine.humanNewTab("https://www.google.com"));
        btnTabs.setOnClickListener(v -> showTabsMenu());

        chat = new WebView(this);
        chat.setBackgroundColor(Color.WHITE);
        WebSettings s = chat.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        CookieManager.getInstance().setAcceptCookie(true);
        chat.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String url, Bitmap f) {
                applyWidth();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                applyWidth();
                CookieManager.getInstance().flush();
            }

            @Override
            public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler, String hostName, String realm) {
                if (!prefs.password().isEmpty()) handler.proceed(prefs.username(), prefs.password());
                else handler.cancel();
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) {
                    String html = "<html><body style='font-family:sans-serif;padding:24px'><h2>No se pudo abrir el server</h2>"
                            + "<p>" + prefs.serverUrl() + "</p>"
                            + "<p>Arranca OpenFork en Termux y toca <b>Chat</b> para reintentar.</p></body></html>";
                    v.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
                }
            }
        });
        chat.setWebChromeClient(new WebChromeClient());

        body.addView(pageBrowser, new FrameLayout.LayoutParams(-1, -1));
        body.addView(chat, new FrameLayout.LayoutParams(-1, -1));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
    }

    private Button barButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(4), 0, dp(4), 0);
        return b;
    }

    private void showChat() {
        browserFront = false;
        chat.bringToFront();
        btnChat.setTextColor(Color.rgb(120, 200, 255));
        btnBrowser.setTextColor(Color.WHITE);
        chat.requestFocus();
    }

    private void showBrowser() {
        browserFront = true;
        pageBrowser.bringToFront();
        btnBrowser.setTextColor(Color.rgb(120, 200, 255));
        btnChat.setTextColor(Color.WHITE);
        if (engine.tabList().isEmpty()) engine.humanNewTab("https://www.google.com");
        onTabsChanged();
    }

    private void applyWidth() {
        int w = prefs.designWidth();
        String js = "(function(){var m=document.querySelector('meta[name=viewport]');if(!m){m=document.createElement('meta');"
                + "m.name='viewport';(document.head||document.documentElement).appendChild(m);}"
                + "m.setAttribute('content','width=" + w + ", initial-scale=1');})()";
        chat.evaluateJavascript(js, null);
    }

    private void changeWidth(int delta) {
        int w = Math.max(600, Math.min(1400, prefs.designWidth() + delta));
        prefs.setDesignWidth(w);
        applyWidth();
        Toast.makeText(this, "Ancho de diseño: " + w, Toast.LENGTH_SHORT).show();
    }

    private void goToUrl(String input) {
        String u = input.trim();
        if (u.isEmpty()) return;
        if (!u.contains("://")) {
            if (u.contains(" ") || !u.contains(".")) u = "https://www.google.com/search?q=" + android.net.Uri.encode(u);
            else u = "https://" + u;
        }
        String low = u.toLowerCase();
        if (!(low.startsWith("http://") || low.startsWith("https://"))) return;
        engine.humanNavigate(u);
    }

    private void showTabsMenu() {
        PopupMenu m = new PopupMenu(this, btnTabs);
        final List<Engine.Tab> tabs = engine.tabList();
        for (int i = 0; i < tabs.size(); i++) {
            Engine.Tab t = tabs.get(i);
            boolean agent = t.owner != null && !"user".equals(t.owner.optString("kind"));
            String title = t.title.isEmpty() ? t.url : t.title;
            if (title.length() > 36) title = title.substring(0, 36) + "…";
            m.getMenu().add(0, i, i, (agent ? "🤖 " : "👤 ") + title);
        }
        final int closeId = 1000;
        m.getMenu().add(1, closeId, closeId, "✕ Cerrar pestaña actual");
        m.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == closeId) {
                Engine.Tab a = engine.activeTab();
                if (a != null) engine.humanClose(a);
            } else if (item.getItemId() < tabs.size()) {
                engine.activateUi(tabs.get(item.getItemId()));
            }
            return true;
        });
        m.show();
    }

    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText url = new EditText(this);
        url.setHint("URL del server (http://127.0.0.1:4097)");
        url.setText(prefs.serverUrl());
        url.setSingleLine(true);
        final EditText user = new EditText(this);
        user.setHint("Usuario (opencode)");
        user.setText(prefs.username());
        user.setSingleLine(true);
        final EditText pass = new EditText(this);
        pass.setHint("Contraseña del server (vacía si no usa)");
        pass.setText(prefs.password());
        pass.setSingleLine(true);
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(url);
        box.addView(user);
        box.addView(pass);
        new AlertDialog.Builder(this)
                .setTitle("Server de OpenFork")
                .setView(box)
                .setPositiveButton("Guardar", (d, w) -> {
                    prefs.saveServer(url.getText().toString(), user.getText().toString(), pass.getText().toString());
                    host.kick();
                    chat.loadUrl(prefs.serverUrl());
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    @Override
    public void onTabsChanged() {
        Engine.Tab a = engine.activeTab();
        btnTabs.setText("▾" + engine.tabList().size());
        if (a != null && !urlBar.hasFocus()) urlBar.setText(a.url);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (browserFront) {
            Engine.Tab t = engine.activeTab();
            if (t != null && t.wv.canGoBack()) {
                t.wv.goBack();
                return;
            }
            showChat();
            return;
        }
        if (chat.canGoBack()) {
            chat.goBack();
            return;
        }
        moveTaskToBack(true);
    }

    @Override
    protected void onPause() {
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacks(poll);
        engine.setListener(null);
        engine.detach();
        chat.destroy();
        super.onDestroy();
    }
}
