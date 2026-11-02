package it.vincenzo.amuleremote;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.CookieHandler;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** Minimal blocking client for the amuleapi REST surface (/api/v1). Call off the UI thread. */
public class Api {

    public static class ApiException extends Exception {
        public final int status;
        public final String code;
        ApiException(int status, String code, String message) {
            super(message == null || message.isEmpty() ? (code == null || code.isEmpty() ? "HTTP " + status : code) : message);
            this.status = status;
            this.code = code == null ? "" : code;
        }
    }

    private static final CookieManager COOKIES = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    static { CookieHandler.setDefault(COOKIES); }

    private volatile String base = "";      // e.g. http://192.168.1.10:4713
    private volatile String password = "";
    private volatile String token = null;
    private volatile String role = "";
    private volatile String cookieToken = null;
    private volatile long lastLogin = 0;
    /** Until this time (ms) the server has us rate-limited: don't send anything. */
    public volatile long blockedUntil = 0;

    public void configure(String baseUrl, String password) {
        this.base = normalize(baseUrl);
        this.password = password;
        this.token = null;
        COOKIES.getCookieStore().removeAll();
    }

    public String getBase() { return base; }
    public String getRole() { return role; }
    public boolean isAdmin() { return !"guest".equals(role); }

    public static String normalize(String url) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) return u;
        String low = u.toLowerCase(java.util.Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            String host = u.split("[/:]")[0].toLowerCase(java.util.Locale.ROOT);
            // Tailscale Serve / Funnel names are HTTPS on 443.
            u = (host.endsWith(".ts.net") ? "https://" : "http://") + u;
        }
        boolean https = u.toLowerCase(java.util.Locale.ROOT).startsWith("https://");
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        // Add the default amuleapi port if none was given.
        String hostPart = u.substring(u.indexOf("://") + 3);
        int slash = hostPart.indexOf('/');
        String hostOnly = slash >= 0 ? hostPart.substring(0, slash) : hostPart;
        boolean hasPort = hostOnly.startsWith("[") ? hostOnly.contains("]:") : hostOnly.contains(":");
        if (!hasPort && !https) {
            String rest = slash >= 0 ? hostPart.substring(slash) : "";
            u = u.substring(0, u.indexOf("://") + 3) + hostOnly + ":4713" + rest;
        }
        return u;
    }

    /**
     * Address typed without http:// or https:// -> the URLs worth trying, most likely first.
     * Domain names are usually behind an HTTPS reverse proxy on 443; IPs and LAN names
     * usually reach amuleapi directly on 4713.
     */
    public static java.util.List<String> candidates(String input) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String u = input == null ? "" : input.trim();
        String low = u.toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("http://") || low.startsWith("https://")) { out.add(normalize(u)); return out; }
        String hostPort = u.split("/", 2)[0];
        String rest = u.substring(hostPort.length());
        while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        String host = hostPort, port = null;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && !hostPort.endsWith("]") && hostPort.indexOf(':') == colon) {
            host = hostPort.substring(0, colon);
            port = hostPort.substring(colon + 1);
        }
        if ("443".equals(port)) { out.add("https://" + host + rest); return out; }
        if (port != null) { out.add("http://" + hostPort + rest); out.add("https://" + hostPort + rest); return out; }
        String h = host.toLowerCase(java.util.Locale.ROOT);
        boolean local = h.matches("[0-9.]+") || h.startsWith("[") || !h.contains(".")
                || h.endsWith(".lan") || h.endsWith(".local") || h.endsWith(".home") || h.endsWith(".internal");
        String https = "https://" + host + rest, http = "http://" + host + ":4713" + rest;
        if (local) { out.add(http); out.add(https); } else { out.add(https); out.add(http); }
        return out;
    }

    /** Tries each candidate URL; keeps the first one where amuleapi answers. */
    public JSONObject loginAny(String input, String password) throws Exception {
        Exception last = null;
        for (String url : candidates(input)) {
            configure(url, password);
            try {
                return login();
            } catch (ApiException e) {
                // amuleapi itself answered (wrong password, rate limit…): this is the right server.
                boolean amule = e.status == 401 || e.status == 403 || e.status == 429 || !e.code.isEmpty();
                if (amule && !"not_found".equals(e.code)) throw e;
                last = e;
            } catch (java.io.IOException e) {
                last = e;
            }
            android.util.Log.d("AmuleApi", "candidate " + url + " failed: " + last);
        }
        throw last != null ? last : new ApiException(0, "not_configured", "Indirizzo non valido");
    }

    public synchronized JSONObject login() throws IOException, ApiException, JSONException {
        JSONObject body = new JSONObject().put("password", password);
        token = null;
        JSONObject r = raw("POST", "auth/login", body);
        String t = r.optString("token", r.optString("access_token", ""));
        if (!t.isEmpty()) token = t;
        if (token == null) token = cookieToken;
        lastLogin = System.currentTimeMillis();
        role = r.optString("role", "admin");
        return r;
    }

    /** Opens a long-lived GET (Server-Sent Events). Call login() first. Caller reads and disconnects. */
    public HttpURLConnection openStream(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/v1/" + path).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(120000); // the server sends ": keepalive" regularly; silence = dead link
        c.setRequestProperty("Accept", "text/event-stream");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    public JSONObject get(String path) throws IOException, ApiException, JSONException { return call("GET", path, null); }
    public JSONObject post(String path, JSONObject body) throws IOException, ApiException, JSONException { return call("POST", path, body); }
    public JSONObject patch(String path, JSONObject body) throws IOException, ApiException, JSONException { return call("PATCH", path, body); }
    public JSONObject delete(String path, JSONObject body) throws IOException, ApiException, JSONException { return call("DELETE", path, body); }

    /** Performs a call; on a 401 it logs in again once and retries. */
    private JSONObject call(String method, String path, JSONObject body) throws IOException, ApiException, JSONException {
        if (System.currentTimeMillis() < blockedUntil)
            throw new ApiException(429, "rate_limited", "Bloccato dal server per troppi tentativi: attendo…");
        try {
            return raw(method, path, body);
        } catch (ApiException e) {
            if (e.status != 401 || System.currentTimeMillis() - lastLogin < 30000) throw e;
            login();
            return raw(method, path, body);
        }
    }

    private JSONObject raw(String method, String path, JSONObject body) throws IOException, ApiException, JSONException {
        if (base.isEmpty()) throw new ApiException(0, "not_configured", "Server non configurato");
        URL url = new URL(base + "/api/v1/" + path);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        setMethod(c, method);
        c.setRequestProperty("Accept", "application/json");
        if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream os = c.getOutputStream()) { os.write(bytes); }
            }
            int status = c.getResponseCode();
            if (path.equals("auth/login")) {
                java.util.List<String> sc = c.getHeaderFields().get("Set-Cookie");
                if (sc != null) for (String h : sc) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("amuleapi_token=([^;]+)").matcher(h);
                    if (m.find()) cookieToken = m.group(1);
                }
            }
            if (status == 429) blockedUntil = System.currentTimeMillis() + 60000;
            InputStream is = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = is == null ? "" : readAll(is);
            JSONObject payload = null;
            if (!text.isEmpty()) {
                try { payload = new JSONObject(text); } catch (JSONException ignored) { }
            }
            String logBody = path.startsWith("auth/") ? "" : (text.length() > 300 ? text.substring(0, 300) + "…" : text);
            android.util.Log.d("AmuleApi", method + " " + path + " -> " + status + " " + logBody
                    );
            if (status >= 400) {
                String code = "", msg = "";
                JSONObject err = payload == null ? null : payload.optJSONObject("error");
                if (err == null && payload != null && payload.optJSONArray("results") != null) {
                    for (int i = 0; i < payload.getJSONArray("results").length(); i++) {
                        JSONObject it = payload.getJSONArray("results").optJSONObject(i);
                        if (it != null && !it.optBoolean("ok", true) && it.optJSONObject("error") != null) {
                            err = it.optJSONObject("error");
                            break;
                        }
                    }
                }
                if (err != null) { code = err.optString("code"); msg = err.optString("message"); }
                throw new ApiException(status, code, msg);
            }
            return payload == null ? new JSONObject() : payload;
        } catch (IOException e) {
            android.util.Log.w("AmuleApi", method + " " + path + " failed: " + e);
            throw e;
        } finally {
            c.disconnect();
        }
    }

    /** HttpURLConnection may reject PATCH; fall back to setting the field directly. */
    private static void setMethod(HttpURLConnection c, String method) throws IOException {
        try {
            c.setRequestMethod(method);
        } catch (java.net.ProtocolException e) {
            try {
                Field f = HttpURLConnection.class.getDeclaredField("method");
                f.setAccessible(true);
                f.set(c, method);
            } catch (Exception ex) {
                throw e;
            }
        }
    }

    private static String readAll(InputStream is) throws IOException {
        try (InputStream in = is) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
