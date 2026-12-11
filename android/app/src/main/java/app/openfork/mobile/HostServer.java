package app.openfork.mobile;

import android.content.Context;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Loopback HTTP listener + registration loop. Speaks the OpenFork browser-host
 * protocol (v3): registers OUT with POST {server}/api/browser/host/hello and answers
 * the broker's POST /v1/browser/request calls (Bearer callbackToken).
 */
final class HostServer {
    private static final int PROTOCOL_VERSION = 3;
    private static final int BASE_PORT = 4180;
    private static final long[] BACKOFF = {1000, 2000, 4000, 8000, 15000, 30000};

    private static HostServer instance;

    static synchronized HostServer get(Context c) {
        if (instance == null) instance = new HostServer(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Prefs prefs;
    private final Engine engine;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, Future<String>> inflight = new ConcurrentHashMap<>();
    private final String token;
    private final long epoch = System.currentTimeMillis() / 1000;
    private volatile boolean running = false;
    private volatile boolean connected = false;
    private volatile String lastError = "";
    private volatile int port = 0;
    private ServerSocket server;
    private Thread acceptThread;
    private Thread helloThread;

    private HostServer(Context c) {
        ctx = c;
        prefs = new Prefs(c);
        engine = Engine.get(c);
        byte[] b = new byte[24];
        new SecureRandom().nextBytes(b);
        token = Base64.encodeToString(b, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    boolean isConnected() {
        return connected;
    }

    String statusText() {
        if (!running) return "detenido";
        if (connected) return "conectado";
        return lastError.isEmpty() ? "conectando…" : "sin server";
    }

    String lastError() {
        return lastError;
    }

    /** Re-register right now (e.g. after the user changed the server URL). */
    void kick() {
        Thread t = helloThread;
        if (t != null) t.interrupt();
    }

    synchronized void start() {
        if (running) return;
        try {
            for (int p = BASE_PORT; p < BASE_PORT + 20 && server == null; p++) {
                try {
                    server = new ServerSocket(p, 50, InetAddress.getByName("127.0.0.1"));
                    port = p;
                } catch (java.io.IOException ignored) {
                }
            }
            if (server == null) {
                lastError = "No hay puerto libre para el host";
                return;
            }
        } catch (Exception e) {
            lastError = String.valueOf(e);
            return;
        }
        running = true;
        acceptThread = new Thread(this::acceptLoop, "of-host-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        helloThread = new Thread(this::helloLoop, "of-host-hello");
        helloThread.setDaemon(true);
        helloThread.start();
    }

    synchronized void stop() {
        running = false;
        connected = false;
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        server = null;
        if (helloThread != null) helloThread.interrupt();
    }

    // ------------------------------------------------------------ registration

    private void helloLoop() {
        int attempt = 0;
        while (running) {
            long wait;
            if (registerOnce()) {
                connected = true;
                attempt = 0;
                wait = 30000;
            } else {
                connected = false;
                wait = BACKOFF[Math.min(attempt++, BACKOFF.length - 1)];
            }
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                attempt = 0;
            }
        }
    }

    private boolean registerOnce() {
        try {
            Engine.Tab a = engine.activeTab();
            JSONObject guest = Engine.obj("attached", true,
                    "activeTabId", a != null ? a.id : JSONObject.NULL,
                    "url", a != null ? a.url : JSONObject.NULL);
            JSONObject caps = Engine.obj("maxSnapshotBytes", 262144, "maxResultBytes", 65536,
                    "supportedAppearances", new org.json.JSONArray().put("system").put("light").put("dark"),
                    "supportsRecording", false, "cdp", false);
            JSONObject reg = Engine.obj("protocolVersion", PROTOCOL_VERSION, "hostId", prefs.hostId(), "hostEpoch", epoch,
                    "connectionId", token, "windowId", Engine.WINDOW_ID, "capabilities", caps, "guest", guest,
                    "callbackUrl", "http://127.0.0.1:" + port, "callbackToken", token);
            HttpURLConnection c = (HttpURLConnection) new URL(prefs.serverUrl() + "/api/browser/host/hello").openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(10000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            String pw = prefs.password();
            if (!pw.isEmpty()) {
                String cred = prefs.username() + ":" + pw;
                c.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(cred.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            }
            byte[] out = reg.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = c.getOutputStream()) {
                os.write(out);
            }
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = is == null ? "" : new String(readAll(is, 1 << 20), StandardCharsets.UTF_8);
            c.disconnect();
            if (code >= 400) {
                lastError = "hello " + code + ": " + body;
                return false;
            }
            JSONObject data = new JSONObject(body).optJSONObject("data");
            boolean ok = data != null && data.optBoolean("accepted", false);
            lastError = ok ? "" : "hello rechazado: " + body;
            return ok;
        } catch (Exception e) {
            lastError = String.valueOf(e);
            return false;
        }
    }

    // ------------------------------------------------------------ HTTP listener

    private void acceptLoop() {
        while (running) {
            try {
                final Socket s = server.accept();
                pool.execute(() -> handle(s));
            } catch (Exception e) {
                if (running) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
    }

    private static byte[] readAll(InputStream in, int max) throws java.io.IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > max) break;
        }
        return bo.toByteArray();
    }

    private static String readLine(InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) throw new java.io.IOException("line too long");
        }
        if (c == -1 && sb.length() == 0) return null;
        return sb.toString();
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String reqLine = readLine(in);
            if (reqLine == null) return;
            String[] p = reqLine.split(" ");
            if (p.length < 2) return;
            String method = p[0], path = p[1];
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i > 0) headers.put(line.substring(0, i).trim().toLowerCase(), line.substring(i + 1).trim());
            }
            int len = 0;
            try {
                len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            } catch (NumberFormatException ignored) {
            }
            if (len > 8 * 1024 * 1024) {
                respond(s, 413, "{\"ok\":false,\"error\":\"too large\"}");
                return;
            }
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(body, off, len - off);
                if (n < 0) break;
                off += n;
            }
            String auth = headers.getOrDefault("authorization", "");
            boolean authed = auth.equals("Bearer " + token);
            if (method.equals("GET") && path.equals("/health")) {
                respond(s, 200, "{\"ok\":true}");
                return;
            }
            if (!authed) {
                respond(s, 401, "{\"ok\":false,\"error\":\"Unauthorized\"}");
                return;
            }
            if (method.equals("POST") && path.equals("/v1/browser/request")) {
                respond(s, 200, runRequest(new String(body, StandardCharsets.UTF_8)));
                return;
            }
            if (method.equals("POST") && path.startsWith("/v1/browser/request/") && path.endsWith("/abort")) {
                String id = path.substring("/v1/browser/request/".length(), path.length() - "/abort".length());
                Future<String> f = inflight.remove(id);
                if (f != null) f.cancel(true);
                respond(s, 200, "{\"ok\":true,\"aborted\":true}");
                return;
            }
            respond(s, 404, "{\"ok\":false,\"error\":\"Not found\"}");
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String runRequest(final String body) {
        String requestId = "";
        long timeout = 60000;
        try {
            JSONObject j = new JSONObject(body);
            requestId = j.optString("requestId", "");
            timeout = Math.max(1000, Math.min(j.optLong("timeoutMs", 60000), 180000));
        } catch (Exception ignored) {
        }
        Future<String> f = pool.submit(() -> engine.execute(body));
        inflight.put(requestId, f);
        try {
            return f.get(timeout + 1000, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            return fail(requestId, "BrowserTimeout", "The browser operation timed out", true);
        } catch (java.util.concurrent.CancellationException e) {
            return fail(requestId, "BrowserControlInterrupted", "Request aborted by caller", false);
        } catch (Exception e) {
            return fail(requestId, "BrowserOperationFailed", String.valueOf(e), false);
        } finally {
            inflight.remove(requestId);
        }
    }

    private static String fail(String requestId, String tag, String msg, boolean retryable) {
        return Engine.obj("ok", false, "requestId", requestId,
                "error", Engine.obj("tag", tag, "message", msg, "retryable", retryable), "elapsedMs", 0).toString();
    }

    private static void respond(Socket s, int status, String json) throws java.io.IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" : status == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                + b.length + "\r\nConnection: close\r\n\r\n";
        OutputStream os = s.getOutputStream();
        os.write(head.getBytes(StandardCharsets.UTF_8));
        os.write(b);
        os.flush();
    }
}
