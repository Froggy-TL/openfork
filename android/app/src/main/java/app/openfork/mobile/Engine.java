package app.openfork.mobile;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Browser engine: owns the persistent WebView tabs and executes the OpenFork
 * browser-protocol operations (open, snapshot, click, ...) on them.
 *
 * Cookies, localStorage and IndexedDB live in the app's WebView profile, so logins
 * made by the human or by the agent persist between runs.
 */
final class Engine {
    static final String WINDOW_ID = "android-main";
    private static final int MAX_TABS = 8;
    private static final int MAX_ELEMENTS = 400;

    private static Engine instance;

    static synchronized Engine get(Context c) {
        if (instance == null) instance = new Engine(c.getApplicationContext());
        return instance;
    }

    /** One browser tab. */
    static final class Tab {
        String id;
        WebView wv;
        volatile String url = "about:blank";
        volatile String title = "";
        volatile String state = "Idle";
        volatile JSONObject owner;
        volatile int snapVersion = 0;
    }

    private static final class Req {
        String requestId;
        String tabId;
        JSONObject owner;
        long timeoutMs = 60000;
    }

    interface Listener {
        void onTabsChanged();
    }

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Tab> tabs = new CopyOnWriteArrayList<>();
    private final AtomicInteger tabSeq = new AtomicInteger(0);
    private final ConcurrentHashMap<String, CompletableFuture<String[]>> pending = new ConcurrentHashMap<>();
    private final String common;
    private final String chromeVersion;
    private volatile String activeId = null;
    private volatile Listener listener;
    private FrameLayout container; // UI thread only

    private Engine(Context c) {
        ctx = c;
        common = asset("common.js");
        String ua = WebSettings.getDefaultUserAgent(c);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Chrome/([0-9.]+)").matcher(ua);
        chromeVersion = m.find() ? m.group(1) : "124.0.0.0";
        CookieManager.getInstance().setAcceptCookie(true);
    }

    // ---------------------------------------------------------------- UI glue

    void setListener(Listener l) {
        listener = l;
    }

    private void changed() {
        Listener l = listener;
        if (l != null) ui.post(l::onTabsChanged);
    }

    /** Called by the activity when its browser pane exists. */
    void attach(FrameLayout c) {
        container = c;
        for (Tab t : tabs) {
            if (t.wv.getParent() != null) ((android.view.ViewGroup) t.wv.getParent()).removeView(t.wv);
            c.addView(t.wv, new FrameLayout.LayoutParams(-1, -1));
        }
        applyVisibility();
    }

    /** Called when the activity goes away: tabs stay alive, just detached. */
    void detach() {
        if (container != null) {
            for (Tab t : tabs) container.removeView(t.wv);
        }
        container = null;
    }

    List<Tab> tabList() {
        return tabs;
    }

    Tab activeTab() {
        return find(activeId);
    }

    private void applyVisibility() {
        for (Tab t : tabs) t.wv.setVisibility(t.id.equals(activeId) ? View.VISIBLE : View.INVISIBLE);
    }

    /** UI-thread: make a tab the visible one. */
    void activateUi(Tab t) {
        activeId = t.id;
        applyVisibility();
        t.wv.onResume();
        changed();
    }

    /** Human opened a URL from the address bar (creates a tab if there is none). */
    void humanNavigate(String url) {
        Tab t = activeTab();
        if (t == null) {
            t = createTabUi(obj("kind", "user"));
        }
        t.state = "Loading";
        t.wv.loadUrl(url);
    }

    void humanNewTab(String url) {
        Tab t = createTabUi(obj("kind", "user"));
        t.state = "Loading";
        t.wv.loadUrl(url);
    }

    void humanClose(Tab t) {
        destroyTabUi(t);
    }

    // ------------------------------------------------------------ tab plumbing

    private Tab find(String id) {
        if (id == null) return null;
        for (Tab t : tabs) if (t.id.equals(id)) return t;
        return null;
    }

    private String userAgent() {
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chromeVersion + " Safari/537.36";
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private Tab createTabUi(JSONObject owner) {
        while (tabs.size() >= MAX_TABS) destroyTabUi(tabs.get(0));
        final Tab t = new Tab();
        t.id = "tab-" + tabSeq.incrementAndGet();
        t.owner = owner;
        WebView wv = new WebView(ctx);
        t.wv = wv;
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setUserAgentString(userAgent());
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        wv.addJavascriptInterface(new Bridge(), "__ofBridge");
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView v, String u, Bitmap f) {
                t.state = "Loading";
                t.url = u;
                changed();
            }

            @Override
            public void onPageFinished(WebView v, String u) {
                if (!"LoadFailed".equals(t.state)) t.state = "Success";
                t.url = u;
                String ti = v.getTitle();
                t.title = ti == null ? "" : ti;
                CookieManager.getInstance().flush();
                changed();
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                if (r.isForMainFrame()) t.state = "LoadFailed";
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String sch = r.getUrl().getScheme();
                return !(sch != null && (sch.equals("http") || sch.equals("https") || sch.equals("about") || sch.equals("blob")));
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                t.state = "LoadFailed";
                changed();
                return true;
            }
        });
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onReceivedTitle(WebView v, String title) {
                t.title = title == null ? "" : title;
                changed();
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.deny();
            }
        });
        tabs.add(t);
        if (container != null) {
            container.addView(wv, new FrameLayout.LayoutParams(-1, -1));
        } else {
            wv.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY));
            wv.layout(0, 0, 1080, 1920);
        }
        activateUi(t);
        return t;
    }

    private void destroyTabUi(Tab t) {
        tabs.remove(t);
        if (container != null) container.removeView(t.wv);
        t.wv.stopLoading();
        t.wv.destroy();
        if (t.id.equals(activeId)) {
            activeId = null;
            if (!tabs.isEmpty()) activateUi(tabs.get(tabs.size() - 1));
        }
        changed();
    }

    /** Receives results from scripts that may await promises. */
    private final class Bridge {
        @JavascriptInterface
        public void done(String id, boolean ok, String json, String type) {
            CompletableFuture<String[]> f = pending.remove(id);
            if (f != null) f.complete(new String[]{ok ? "1" : "0", json, type});
        }
    }

    // ----------------------------------------------------------------- helpers

    private String asset(String name) {
        try (InputStream in = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } catch (Exception e) {
            throw new IllegalStateException("Missing asset " + name, e);
        }
    }

    static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    private static String str(JSONObject o, String k) {
        return (o != null && o.has(k) && !o.isNull(k)) ? o.optString(k) : null;
    }

    private static void sleep(long ms) throws BrowserException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("BrowserControlInterrupted", "Interrupted", false);
        }
    }

    private <T> T onUi(Callable<T> c, long timeoutMs) throws BrowserException {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return c.call();
            } catch (BrowserException e) {
                throw e;
            } catch (Exception e) {
                throw new BrowserException("BrowserOperationFailed", String.valueOf(e), false);
            }
        }
        FutureTask<T> ft = new FutureTask<>(c);
        ui.post(ft);
        try {
            return ft.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new BrowserException("BrowserTimeout", "The app UI thread did not respond", true);
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof BrowserException) throw (BrowserException) t;
            throw new BrowserException("BrowserOperationFailed", String.valueOf(t), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("BrowserControlInterrupted", "Interrupted", false);
        }
    }

    private String evalRaw(final Tab t, final String js, long timeoutMs) throws BrowserException {
        final CompletableFuture<String> f = new CompletableFuture<>();
        ui.post(() -> {
            try {
                t.wv.evaluateJavascript(js, f::complete);
            } catch (Throwable e) {
                f.completeExceptionally(e);
            }
        });
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new BrowserException("BrowserTimeout", "The page did not answer in time", true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("BrowserControlInterrupted", "Interrupted", false);
        } catch (ExecutionException e) {
            throw new BrowserException("BrowserOperationFailed", String.valueOf(e.getCause()), false);
        }
    }

    /** Runs one of the asset scripts inside the tab and returns the JSON object it produced. */
    private JSONObject script(Tab t, String asset, String params, String args, long timeoutMs) throws BrowserException {
        String js = "(function(" + params + "){" + common + "\n" + asset(asset) + "\n})(" + args + ")";
        String raw = evalRaw(t, js, timeoutMs);
        try {
            Object v = new JSONTokener(raw == null ? "null" : raw).nextValue();
            if (v instanceof String) return new JSONObject((String) v);
        } catch (JSONException ignored) {
        }
        throw new BrowserException("BrowserOperationFailed", "The page returned an unexpected result", true);
    }

    private static BrowserException fromScript(JSONObject r) {
        return new BrowserException(r.optString("tag", "BrowserOperationFailed"), r.optString("message", "Operation failed"), false);
    }

    private JSONObject info(Tab t) {
        try {
            JSONObject i = script(t, "vpinfo.js", "", "", 5000);
            t.url = i.optString("u", t.url);
            t.title = i.optString("t", t.title);
            return i;
        } catch (BrowserException e) {
            return new JSONObject();
        }
    }

    private static JSONObject viewportOf(JSONObject i) {
        return obj("width", i.optDouble("w", 0), "height", i.optDouble("h", 0), "dpr", i.optDouble("dpr", 1),
                "scrollX", i.optDouble("sx", 0), "scrollY", i.optDouble("sy", 0));
    }

    private static String normalizeUrl(String u) throws BrowserException {
        if (u == null || u.trim().isEmpty()) throw new BrowserException("BrowserInvalidSelector", "url is required", false);
        u = u.trim();
        String low = u.toLowerCase();
        if (low.startsWith("http://") || low.startsWith("https://") || low.equals("about:blank")) return u;
        if (low.startsWith("javascript:") || low.startsWith("file:") || low.startsWith("content:")
                || low.startsWith("intent:") || low.startsWith("data:") || low.contains("://")) {
            throw new BrowserException("BrowserPermissionDenied", "Blocked URL scheme", false);
        }
        return "https://" + u;
    }

    private static long timeoutFor(JSONObject in, Req r, long def) {
        long to = in.has("timeoutMs") ? in.optLong("timeoutMs", def) : def;
        long cap = Math.max(1000, r.timeoutMs - 1500);
        return Math.max(500, Math.min(to, cap));
    }

    private void load(final Tab t, final String url, long timeoutMs) throws BrowserException {
        t.state = "Loading";
        ui.post(() -> t.wv.loadUrl(url));
        long end = SystemClock.uptimeMillis() + timeoutMs;
        sleep(150);
        while ("Loading".equals(t.state) && SystemClock.uptimeMillis() < end) sleep(100);
    }

    private Tab pick(Req r, JSONObject in) throws BrowserException {
        String id = r.tabId != null ? r.tabId : str(in, "tabId");
        if (id != null) {
            Tab t = find(id);
            if (t == null) throw new BrowserException("BrowserTabNotFound", "Tab " + id + " does not exist", false);
            return t;
        }
        Tab a = activeTab();
        if (a == null) throw new BrowserException("BrowserTabNotFound", "There are no open tabs. Use open first.", false);
        return a;
    }

    private boolean isAttached(final Tab t) throws BrowserException {
        return onUi(() -> t.wv.isAttachedToWindow() && t.wv.getWidth() > 0 && t.wv.getHeight() > 0, 3000);
    }

    private static JSONObject ownerOf(JSONObject req) {
        String sid = str(req, "sessionId");
        if (sid != null && !sid.isEmpty()) return obj("kind", "agent", "sessionId", sid);
        JSONObject p = req.optJSONObject("principal");
        if (p != null) {
            if ("session".equals(p.optString("kind"))) return obj("kind", "agent", "sessionId", p.optString("sessionId"));
            if ("external".equals(p.optString("kind"))) return obj("kind", "external", "principalId", p.optString("principalId"));
        }
        return obj("kind", "user");
    }

    // ------------------------------------------------------------- entry point

    String execute(String body) {
        long t0 = SystemClock.uptimeMillis();
        String requestId = "";
        try {
            JSONObject req = new JSONObject(body);
            requestId = req.optString("requestId", "");
            String wid = str(req, "windowId");
            if (wid != null && !WINDOW_ID.equals(wid)) {
                throw new BrowserException("BrowserOperationFailed", "windowId " + wid + " does not match this host (" + WINDOW_ID + ")", false);
            }
            JSONObject op = req.getJSONObject("operation");
            String name = op.getString("name");
            JSONObject in = op.optJSONObject("input");
            if (in == null) in = new JSONObject();
            Req r = new Req();
            r.requestId = requestId;
            r.tabId = str(req, "tabId");
            r.owner = ownerOf(req);
            r.timeoutMs = req.optLong("timeoutMs", 60000);
            JSONObject result = dispatch(name, in, r);
            return obj("ok", true, "requestId", requestId, "result", result, "elapsedMs", SystemClock.uptimeMillis() - t0).toString();
        } catch (BrowserException e) {
            return error(requestId, t0, e.tag, e.getMessage(), e.retryable);
        } catch (JSONException e) {
            return error(requestId, t0, "BrowserOperationFailed", "Bad request: " + e.getMessage(), false);
        } catch (Throwable e) {
            return error(requestId, t0, "BrowserOperationFailed", String.valueOf(e), false);
        }
    }

    private static String error(String requestId, long t0, String tag, String msg, boolean retryable) {
        return obj("ok", false, "requestId", requestId,
                "error", obj("tag", tag, "message", msg == null ? tag : msg, "retryable", retryable),
                "elapsedMs", SystemClock.uptimeMillis() - t0).toString();
    }

    private JSONObject dispatch(String name, JSONObject in, Req r) throws Exception {
        switch (name) {
            case "status": return opStatus();
            case "open": return opOpen(in, r);
            case "navigate": return opNavigate(in, r);
            case "snapshot": return opSnapshot(in, r);
            case "screenshot": return opScreenshot(in, r);
            case "click": return opClick(in, r);
            case "type": return opType(in, r);
            case "press": return opPress(in, r);
            case "scroll": return opScroll(in, r);
            case "evaluate": return opEvaluate(in, r);
            case "wait_for": return opWaitFor(in, r);
            case "close": return opClose(in, r);
            case "claim": return opSetOwner(in, r, r.owner, "claimed");
            case "release": return opSetOwner(in, r, obj("kind", "user"), "released");
            case "set_tab_owner": return opSetOwner(in, r, in.optJSONObject("owner"), "assigned");
            case "resize": return opResize(in, r);
            case "set_appearance": {
                String a = in.optString("appearance", "system");
                return obj("appearance", a, "effective", "dark".equals(a) ? "dark" : "light");
            }
            default:
                throw new BrowserException("BrowserUnsupportedOperation", "Operation '" + name + "' is not supported by the Android host yet", false);
        }
    }

    // -------------------------------------------------------------- operations

    private JSONObject tabInfo(Tab t) {
        return obj("tabId", t.id, "url", t.url, "title", t.title, "active", t.id.equals(activeId), "owner", t.owner, "muted", false);
    }

    private JSONObject opStatus() throws BrowserException {
        JSONArray arr = new JSONArray();
        for (Tab t : tabs) arr.put(tabInfo(t));
        Tab a = activeTab();
        JSONObject guest = obj("windowId", WINDOW_ID, "state", a != null ? "attached" : "detached");
        try {
            if (a != null) {
                JSONObject i = info(a);
                guest.put("activeTab", obj("tabId", a.id, "url", a.url, "title", a.title, "readyState", a.state, "viewport", viewportOf(i)));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        JSONObject status = obj("connected", true, "guest", guest, "appearance", "system", "recording", obj("active", false));
        return obj("status", status, "tabs", arr);
    }

    private JSONObject opOpen(JSONObject in, Req r) throws BrowserException {
        String url = normalizeUrl(str(in, "url"));
        long to = timeoutFor(in, r, 30000);
        Tab t = null;
        String tid = str(in, "tabId");
        if (tid == null) tid = r.tabId;
        if (tid != null) {
            t = find(tid);
            if (t == null) throw new BrowserException("BrowserTabNotFound", "Tab " + tid + " does not exist", false);
            final Tab ft = t;
            onUi(() -> {
                activateUi(ft);
                return null;
            }, 3000);
        } else {
            final JSONObject owner = r.owner;
            t = onUi(() -> createTabUi(owner), 10000);
        }
        load(t, url, to);
        JSONObject i = info(t);
        return obj("opened", obj("tabId", t.id, "url", t.url, "title", t.title, "readyState", t.state,
                "viewport", viewportOf(i), "owner", t.owner, "lane", "webview"));
    }

    private JSONObject opNavigate(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        String url = normalizeUrl(str(in, "url"));
        load(t, url, timeoutFor(in, r, 30000));
        JSONObject i = info(t);
        return obj("navigated", obj("tabId", t.id, "url", t.url, "title", t.title, "readyState", t.state, "viewport", viewportOf(i)));
    }

    private JSONObject opSnapshot(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        int ver = ++t.snapVersion;
        boolean hidden = in.optBoolean("includeHidden", false);
        JSONObject s = script(t, "snapshot.js", "ver,includeHidden,maxEls", ver + "," + hidden + "," + MAX_ELEMENTS, timeoutFor(in, r, 20000));
        try {
            JSONObject snap = obj("tabId", t.id, "url", s.optString("url", t.url), "snapshotVersion", ver,
                    "tree", s.getJSONArray("tree"), "elements", s.getJSONArray("elements"), "text", s.optString("text", ""),
                    "truncated", s.optBoolean("truncated", false), "count", s.optInt("count", 0), "viewport", s.getJSONObject("viewport"));
            t.url = s.optString("url", t.url);
            t.title = s.optString("title", t.title);
            return obj("snapshot", snap);
        } catch (JSONException e) {
            throw new BrowserException("BrowserOperationFailed", "Bad snapshot: " + e.getMessage(), false);
        }
    }

    private JSONObject opScreenshot(JSONObject in, Req r) throws BrowserException {
        final Tab t = pick(r, in);
        onUi(() -> {
            activateUi(t);
            return null;
        }, 3000);
        if (!isAttached(t)) {
            throw new BrowserException("BrowserNotAttached", "The browser is not on screen. Open the OpenFork app (Navegador tab) so the page can be captured.", true);
        }
        sleep(150);
        final boolean png = "png".equals(in.optString("format", "jpeg"));
        final int quality = Math.max(1, Math.min(100, in.optInt("quality", 70)));
        final byte[][] bytes = new byte[1][];
        final int[] dims = new int[2];
        onUi(() -> {
            int w = t.wv.getWidth(), h = t.wv.getHeight();
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            t.wv.draw(new Canvas(b));
            Bitmap out = b;
            if (w > 1280) {
                int nh = Math.round(h * (1280f / w));
                out = Bitmap.createScaledBitmap(b, 1280, nh, true);
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, quality, bo);
            dims[0] = out.getWidth();
            dims[1] = out.getHeight();
            bytes[0] = bo.toByteArray();
            return null;
        }, 15000);
        JSONObject i = info(t);
        return obj("screenshot", obj("tabId", t.id, "url", t.url, "title", t.title, "mime", png ? "image/png" : "image/jpeg",
                "data", Base64.encodeToString(bytes[0], Base64.NO_WRAP), "width", dims[0], "height", dims[1],
                "viewport", viewportOf(i), "capturedAt", System.currentTimeMillis()));
    }

    /** Resolves a ref/locator target to page coordinates. Coords targets pass straight through. */
    private JSONObject resolve(Tab t, JSONObject target, boolean scroll, long to) throws BrowserException {
        if (target.has("ref") || target.has("type")) {
            JSONObject res = script(t, "resolve.js", "target,doScroll", target + "," + scroll, to);
            if (!res.optBoolean("ok", false)) throw fromScript(res);
            return res;
        }
        if (target.has("x") && target.has("y")) {
            int x = (int) Math.round(target.optDouble("x")), y = (int) Math.round(target.optDouble("y"));
            return obj("ok", true, "coords", true, "center", obj("x", x, "y", y));
        }
        throw new BrowserException("BrowserInvalidSelector", "Unsupported target", false);
    }

    private static JSONObject resolvedTarget(JSONObject target, JSONObject res) {
        JSONObject o = new JSONObject();
        try {
            if (target.has("ref")) {
                o.put("kind", "ref").put("ref", target.optString("ref")).put("snapshotVersion", target.optInt("snapshotVersion"));
            } else if (target.has("type")) {
                o.put("kind", "locator").put("locator", target);
            } else {
                o.put("kind", "coords");
            }
            if (res.has("rect")) o.put("rect", res.get("rect"));
            if (res.has("center")) o.put("center", res.get("center"));
            if (res.has("role")) o.put("role", res.get("role"));
            if (res.has("name")) o.put("name", res.get("name"));
            if (res.has("tag")) o.put("tagName", res.get("tag"));
            if (res.has("state")) o.put("state", res.get("state"));
            if (res.has("selector")) o.put("selector", res.get("selector"));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    private void touch(final Tab t, final int action, final long downTime, final float x, final float y) throws BrowserException {
        onUi(() -> {
            MotionEvent e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try {
                t.wv.dispatchTouchEvent(e);
            } finally {
                e.recycle();
            }
            return null;
        }, 3000);
    }

    /** Taps at viewport CSS coordinates. Native touch when on screen, DOM events otherwise. */
    private void tap(Tab t, double cx, double cy) throws BrowserException {
        if (isAttached(t)) {
            JSONObject v = script(t, "vpinfo.js", "", "", 5000);
            final int vw = onUi(() -> t.wv.getWidth(), 2000);
            final int vh = onUi(() -> t.wv.getHeight(), 2000);
            double ratio = vw / Math.max(1.0, v.optDouble("vw", v.optDouble("w", vw)));
            float px = (float) ((cx - v.optDouble("ox", 0)) * ratio);
            float py = (float) ((cy - v.optDouble("oy", 0)) * ratio);
            if (px < 0 || py < 0 || px > vw || py > vh) {
                throw new BrowserException("BrowserOperationFailed", "The target is outside the visible viewport. Scroll first.", false);
            }
            onUi(() -> {
                t.wv.requestFocus();
                return null;
            }, 2000);
            long down = SystemClock.uptimeMillis();
            touch(t, MotionEvent.ACTION_DOWN, down, px, py);
            sleep(45);
            touch(t, MotionEvent.ACTION_UP, down, px, py);
        } else {
            String js = "(function(x,y){var e=document.elementFromPoint(x,y);if(!e)return 'false';"
                    + "var o={bubbles:true,cancelable:true,clientX:x,clientY:y,view:window};"
                    + "e.dispatchEvent(new MouseEvent('mousedown',o));e.dispatchEvent(new MouseEvent('mouseup',o));"
                    + "if(e.focus)e.focus();e.click();return 'true';})(" + cx + "," + cy + ")";
            evalRaw(t, js, 5000);
        }
    }

    private JSONObject opClick(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject target = in.optJSONObject("target");
        if (target == null) throw new BrowserException("BrowserInvalidSelector", "target is required", false);
        String button = in.optString("button", "left");
        if (!"left".equals(button)) throw new BrowserException("BrowserUnsupportedOperation", "Only left clicks are supported on Android", false);
        long to = timeoutFor(in, r, 15000);
        JSONObject res = resolve(t, target, in.optBoolean("scrollIntoView", true), to);
        JSONObject c = res.optJSONObject("center");
        int count = Math.max(1, in.optInt("clickCount", 1));
        for (int i = 0; i < count; i++) {
            tap(t, c.optDouble("x"), c.optDouble("y"));
            if (i < count - 1) sleep(70);
        }
        sleep(250);
        JSONObject inf = info(t);
        return obj("clicked", obj("target", resolvedTarget(target, res), "coords", obj("x", c.optInt("x"), "y", c.optInt("y")),
                "clickCount", count, "afterUrl", inf.optString("u", t.url), "afterTitle", inf.optString("t", t.title)));
    }

    private JSONObject opType(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject target = in.optJSONObject("target");
        long to = timeoutFor(in, r, 15000);
        JSONObject res = null;
        if (target != null) {
            res = resolve(t, target, true, to);
            JSONObject c = res.optJSONObject("center");
            tap(t, c.optDouble("x"), c.optDouble("y"));
            sleep(150);
        }
        String text = in.optString("text", "");
        boolean clear = in.optBoolean("clear", false);
        JSONObject out = script(t, "typetext.js", "text,clear", JSONObject.quote(text) + "," + clear, to);
        if (!out.optBoolean("ok", false)) throw fromScript(out);
        boolean submit = in.optBoolean("submit", false);
        if (submit) keyPress(t, "Enter");
        JSONObject typed = obj("value", out.optString("value", ""),
                "caret", obj("selectionStart", out.optInt("selectionStart", 0), "selectionEnd", out.optInt("selectionEnd", 0)),
                "submitted", submit);
        try {
            if (target != null && res != null) typed.put("target", resolvedTarget(target, res));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return obj("typed", typed);
    }

    private static int keyCode(String k) {
        switch (k.toLowerCase()) {
            case "enter": case "return": return KeyEvent.KEYCODE_ENTER;
            case "tab": return KeyEvent.KEYCODE_TAB;
            case "backspace": return KeyEvent.KEYCODE_DEL;
            case "delete": return KeyEvent.KEYCODE_FORWARD_DEL;
            case "escape": case "esc": return KeyEvent.KEYCODE_ESCAPE;
            case "arrowup": case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "arrowdown": case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "arrowleft": case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "arrowright": case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "home": return KeyEvent.KEYCODE_MOVE_HOME;
            case "end": return KeyEvent.KEYCODE_MOVE_END;
            case "pageup": return KeyEvent.KEYCODE_PAGE_UP;
            case "pagedown": return KeyEvent.KEYCODE_PAGE_DOWN;
            case "space": case " ": return KeyEvent.KEYCODE_SPACE;
            default:
                if (k.length() == 1) {
                    char ch = Character.toLowerCase(k.charAt(0));
                    if (ch >= 'a' && ch <= 'z') return KeyEvent.KEYCODE_A + (ch - 'a');
                    if (ch >= '0' && ch <= '9') return KeyEvent.KEYCODE_0 + (ch - '0');
                }
                return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    private void keyPress(final Tab t, String combo) throws BrowserException {
        String[] parts = combo.split("\\+");
        int meta = 0;
        for (int i = 0; i < parts.length - 1; i++) {
            switch (parts[i].toLowerCase()) {
                case "ctrl": case "control": meta |= KeyEvent.META_CTRL_ON; break;
                case "shift": meta |= KeyEvent.META_SHIFT_ON; break;
                case "alt": meta |= KeyEvent.META_ALT_ON; break;
                case "meta": case "cmd": case "command": meta |= KeyEvent.META_META_ON; break;
                default: break;
            }
        }
        String key = parts[parts.length - 1];
        if (combo.equals("+")) key = "+";
        final int code = keyCode(key);
        if (code == KeyEvent.KEYCODE_UNKNOWN) throw new BrowserException("BrowserOperationFailed", "Unsupported key: " + combo, false);
        final int fmeta = meta;
        onUi(() -> {
            t.wv.requestFocus();
            long now = SystemClock.uptimeMillis();
            t.wv.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, fmeta));
            t.wv.dispatchKeyEvent(new KeyEvent(now, now + 30, KeyEvent.ACTION_UP, code, 0, fmeta));
            return null;
        }, 3000);
        sleep(120);
    }

    private JSONObject opPress(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject target = in.optJSONObject("target");
        JSONObject res = null;
        if (target != null) {
            res = resolve(t, target, true, timeoutFor(in, r, 15000));
            JSONObject c = res.optJSONObject("center");
            tap(t, c.optDouble("x"), c.optDouble("y"));
            sleep(120);
        }
        String key = in.optString("key", "");
        keyPress(t, key);
        JSONObject pressed = obj("key", key, "repeat", false, "modifiers", new JSONArray());
        try {
            if (target != null && res != null) pressed.put("target", resolvedTarget(target, res));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return obj("pressed", pressed);
    }

    private JSONObject opScroll(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject target = in.optJSONObject("target");
        JSONObject delta = in.optJSONObject("delta");
        String to = str(in, "to");
        int dx = delta != null ? delta.optInt("x", 0) : 0;
        int dy = delta != null ? delta.optInt("y", 0) : 0;
        String args = (target != null ? target.toString() : "null") + "," + (to != null ? JSONObject.quote(to) : "null") + "," + dx + "," + dy;
        JSONObject out = script(t, "scroll.js", "target,to,dx,dy", args, timeoutFor(in, r, 10000));
        if (!out.optBoolean("ok", false)) throw fromScript(out);
        sleep(120);
        JSONObject vpt = out.optJSONObject("viewport");
        JSONObject i = info(t);
        JSONObject scrolled = obj("viewport", viewportOf(i), "scrollX", i.optDouble("sx", 0), "scrollY", i.optDouble("sy", 0));
        try {
            JSONObject ti = out.optJSONObject("target");
            if (target != null && ti != null) scrolled.put("target", resolvedTarget(target, ti));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return obj("scrolled", scrolled);
    }

    private JSONObject opEvaluate(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        String src = in.optString("script", "");
        JSONArray args = in.optJSONArray("args");
        boolean aw = in.optBoolean("awaitPromise", true);
        long to = timeoutFor(in, r, 15000);
        long maxBytes = in.optLong("maxResultBytes", 65536);
        String tpl = asset("evaluate.js");
        String argsJs = args == null ? "[]" : args.toString();
        // 1) Inline mode: the script is an expression (CSP-safe, no eval).
        String[] res = runEval(t, tpl.replace("__BODY__", "(\n" + src + "\n)"), argsJs, aw, 1500);
        // 2) Statement mode: evaluate through eval() (may be blocked by strict page CSP).
        if (res == null) {
            String body = "(0, eval)(" + JSONObject.quote(src) + ")";
            res = runEval(t, tpl.replace("__BODY__", body), argsJs, aw, to);
        }
        if (res == null) throw new BrowserException("BrowserTimeout", "The script did not finish in time", true);
        JSONObject ev = new JSONObject();
        try {
            if ("1".equals(res[0])) {
                String json = res[1] == null ? "null" : res[1];
                boolean trunc = json.length() > maxBytes;
                if (trunc) {
                    ev.put("result", json.substring(0, (int) maxBytes));
                } else {
                    ev.put("result", new JSONTokener(json).nextValue());
                }
                ev.put("type", res[2]).put("truncated", trunc);
            } else {
                ev.put("result", JSONObject.NULL).put("type", "error").put("truncated", false).put("error", res[1]);
            }
        } catch (JSONException e) {
            throw new BrowserException("BrowserOperationFailed", "Could not encode the script result", false);
        }
        return obj("evaluated", ev);
    }

    private String[] runEval(Tab t, String body, String argsJs, boolean aw, long waitMs) throws BrowserException {
        String id = UUID.randomUUID().toString();
        CompletableFuture<String[]> f = new CompletableFuture<>();
        pending.put(id, f);
        String js = "(function(){var __id=" + JSONObject.quote(id) + ",__args=" + argsJs + ",__aw=" + aw + ";" + body + "})()";
        try {
            evalRaw(t, js, 5000);
            return f.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("BrowserControlInterrupted", "Interrupted", false);
        } catch (ExecutionException e) {
            throw new BrowserException("BrowserOperationFailed", String.valueOf(e.getCause()), false);
        } finally {
            pending.remove(id);
        }
    }

    private JSONObject opWaitFor(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject cond = in.optJSONObject("condition");
        JSONObject target = in.optJSONObject("target");
        String state = in.optString("state", "visible");
        long to = timeoutFor(in, r, 15000);
        long end = SystemClock.uptimeMillis() + to;
        String args = (cond != null ? cond.toString() : "null") + "," + (target != null ? target.toString() : "null") + "," + JSONObject.quote(state);
        while (true) {
            JSONObject out = script(t, "check.js", "cond,target,state", args, 8000);
            if (out.optBoolean("ok", false)) {
                JSONObject at = obj("time", System.currentTimeMillis(), "url", out.optString("url", t.url), "title", out.optString("title", t.title));
                JSONObject waited = obj("satisfied", true, "at", at);
                try {
                    if (cond != null) waited.put("condition", cond);
                    if (target != null) waited.put("target", resolvedTarget(target, new JSONObject()));
                    JSONObject el = out.optJSONObject("element");
                    if (el != null && target != null) waited.put("element", resolvedTarget(target, el));
                } catch (JSONException e) {
                    throw new IllegalStateException(e);
                }
                return obj("waited", waited);
            }
            if (SystemClock.uptimeMillis() >= end) throw new BrowserException("BrowserTimeout", "The condition was not met in " + to + " ms", true);
            sleep(250);
        }
    }

    private JSONObject opClose(JSONObject in, Req r) throws BrowserException {
        final Tab t = pick(r, in);
        final boolean wasActive = t.id.equals(activeId);
        onUi(() -> {
            destroyTabUi(t);
            return null;
        }, 5000);
        return obj("closed", obj("tabId", t.id, "wasActive", wasActive, "guestsRemaining", tabs.size()));
    }

    private JSONObject opSetOwner(JSONObject in, Req r, JSONObject owner, String key) throws BrowserException {
        String id = str(in, "tabId");
        if (id == null) id = r.tabId;
        Tab t = id != null ? find(id) : activeTab();
        if (t == null) throw new BrowserException("BrowserTabNotFound", "Tab not found", false);
        if (owner == null) owner = obj("kind", "user");
        t.owner = owner;
        changed();
        return obj(key, obj("tabId", t.id, "owner", owner));
    }

    private JSONObject opResize(JSONObject in, Req r) throws BrowserException {
        Tab t = pick(r, in);
        JSONObject i = info(t);
        return obj("resized", obj("width", in.optDouble("width", 0), "height", in.optDouble("height", 0), "dpr", i.optDouble("dpr", 1),
                "actualWidth", i.optDouble("w", 0), "actualHeight", i.optDouble("h", 0)));
    }
}
