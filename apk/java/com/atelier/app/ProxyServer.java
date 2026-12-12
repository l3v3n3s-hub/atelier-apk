package com.atelier.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Proxy HTTP local pour les serveurs OpenAI-compatibles.
 *
 * Pourquoi il existe : la page tourne sur une origine https
 * (appassets.androidplatform.net) et LM Studio a CORS desactive par defaut.
 * Un fetch cross-origin direct serait refuse. La page reecrit donc ses URLs
 * http(s) vers ce proxy (127.0.0.1, jeton dans le chemin) ; le proxy :
 *   - repond au preflight OPTIONS avec les en-tetes CORS,
 *   - retire Origin/Referer avant de joindre le serveur amont,
 *   - relaie la reponse octet par octet, ce qui conserve le streaming SSE.
 *
 * Java pur (aucun import Android) : teste par tests/ProxyServerTest.java avec
 * un serveur amont factice.
 */
public final class ProxyServer {

    public interface Listener {
        void log(String line);
    }

    private static final String ALLOWED_ORIGIN = "https://appassets.androidplatform.net";
    private static final int MAX_HEADER_LINE = 8192;
    private static final int MAX_HEADERS = 100;
    private static final int MAX_BODY = 32 * 1024 * 1024;
    private static final int MAX_RESPONSE = 64 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int CLIENT_READ_TIMEOUT_MS = 30000;

    private final ServerSocket server;
    private final String token;
    private final int readTimeoutMs;
    private final Listener listener;
    private volatile boolean closed;

    public ProxyServer(int port, String token, int readTimeoutMs, Listener listener)
            throws IOException {
        this.token = token;
        this.readTimeoutMs = readTimeoutMs;
        this.listener = listener;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
    }

    public int port() {
        return server.getLocalPort();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + port() + "/" + token;
    }

    public void start() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                acceptLoop();
            }
        }, "atelier-proxy");
        t.setDaemon(true);
        t.start();
        log("proxy pret sur " + baseUrl().substring(0, baseUrl().lastIndexOf('/') + 1) + "<jeton>");
    }

    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // deja ferme
        }
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                final Socket client = server.accept();
                Thread t = new Thread(new Runnable() {
                    public void run() {
                        handle(client);
                    }
                }, "atelier-proxy-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (!closed) log("proxy accept: " + e.getMessage());
                return;
            }
        }
    }

    private void handle(Socket socket) {
        HttpURLConnection conn = null;
        InputStream upstream = null;
        try {
            socket.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            InputStream raw = socket.getInputStream();
            String requestLine = readLine(raw);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] first = requestLine.split(" ");
            if (first.length < 2) {
                writeError(socket, 400, "Bad request");
                return;
            }
            String method = first[0].toUpperCase(Locale.US);
            String target = first[1];

            Map<String, String> headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            int count = 0;
            while (true) {
                String line = readLine(raw);
                if (line == null) return;
                if (line.isEmpty()) break;
                if (++count > MAX_HEADERS) {
                    writeError(socket, 431, "Too many headers");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (headers.containsKey(key)) headers.put(key, headers.get(key) + ", " + value);
                else headers.put(key, value);
            }

            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            String query = q >= 0 ? target.substring(q + 1) : "";
            if (!tokenMatches(path)) {
                writeError(socket, 403, "Forbidden");
                return;
            }

            String origin = headers.get("origin");
            boolean fromOurPage = origin != null && !origin.isEmpty() && !"null".equals(origin);
            if (fromOurPage && !ALLOWED_ORIGIN.equals(origin)) {
                log("proxy origine refusee: " + safe(origin));
                writeError(socket, 403, "Origin refused");
                return;
            }

            if ("OPTIONS".equals(method)) {
                writePreflight(socket, origin, headers.get("access-control-request-headers"));
                return;
            }

            String targetUrl = queryValue(query, "url");
            if (targetUrl == null || targetUrl.isEmpty()) {
                writeError(socket, 400, "Missing url");
                return;
            }
            if (targetUrl.length() > 4096) {
                writeError(socket, 414, "URL too long");
                return;
            }
            URL url;
            try {
                url = new URL(targetUrl);
            } catch (Exception e) {
                writeError(socket, 400, "Invalid url");
                return;
            }
            String scheme = url.getProtocol() == null ? "" : url.getProtocol().toLowerCase(Locale.US);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                writeError(socket, 400, "Scheme refused");
                return;
            }

            String transfer = headers.get("transfer-encoding");
            if (transfer != null && transfer.toLowerCase(Locale.US).contains("chunked")) {
                writeError(socket, 411, "Chunked request body unsupported");
                return;
            }
            long length = 0;
            String cl = headers.get("content-length");
            if (cl != null && !cl.trim().isEmpty()) {
                try {
                    length = Long.parseLong(cl.trim());
                } catch (NumberFormatException e) {
                    writeError(socket, 400, "Bad content-length");
                    return;
                }
            }
            if (length > MAX_BODY) {
                writeError(socket, 413, "Body too large");
                return;
            }
            byte[] body = new byte[(int) length];
            int off = 0;
            while (off < body.length) {
                int n = raw.read(body, off, body.length - off);
                if (n < 0) break;
                off += n;
            }
            if (off < body.length) {
                writeError(socket, 400, "Incomplete body");
                return;
            }

            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs);
            conn.setDoInput(true);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (!forwardHeader(e.getKey())) continue;
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
            if (body.length > 0 || method.equals("POST") || method.equals("PUT") || method.equals("PATCH")) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(body.length);
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }

            int status = conn.getResponseCode();
            String reason = conn.getResponseMessage();
            String contentType = conn.getHeaderField("Content-Type");
            upstream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();

            StringBuilder head = new StringBuilder(256);
            head.append("HTTP/1.1 ").append(status).append(' ')
                    .append(reason(reason)).append("\r\n");
            head.append(corsHeaders(origin));
            if (contentType != null && !contentType.isEmpty()) {
                head.append("Content-Type: ").append(cleanHeader(contentType)).append("\r\n");
            }
            head.append("Cache-Control: no-store\r\n");
            head.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            long total = 0;
            if (upstream != null && !"HEAD".equals(method) && status != 204 && status != 304) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = upstream.read(buf)) >= 0) {
                    if (n == 0) continue;
                    out.write(buf, 0, n);
                    out.flush();
                    total += n;
                    if (total > MAX_RESPONSE) break;
                }
            }
            log("proxy " + method + " " + safe(url.getHost() + url.getPath())
                    + " -> " + status + " (" + total + " o)");
        } catch (Throwable t) {
            log("proxy erreur: " + t.getClass().getSimpleName() + " " + safe(t.getMessage()));
            try {
                writeError(socket, 502, "Proxy error");
            } catch (Throwable ignored) {
                // client deja parti
            }
        } finally {
            NativeFs.closeQuietly(upstream);
            if (conn != null) conn.disconnect();
            try {
                socket.close();
            } catch (IOException ignored) {
                // rien a faire
            }
        }
    }

    private boolean tokenMatches(String path) {
        byte[] expected = ("/" + token).getBytes(StandardCharsets.UTF_8);
        byte[] actual = path.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private static boolean forwardHeader(String key) {
        String k = key.toLowerCase(Locale.US);
        if (k.equals("host") || k.equals("origin") || k.equals("referer") || k.equals("cookie")
                || k.equals("content-length") || k.equals("connection") || k.equals("keep-alive")
                || k.equals("transfer-encoding") || k.equals("accept-encoding") || k.equals("upgrade")
                || k.equals("proxy-connection") || k.equals("te") || k.equals("trailer")) {
            return false;
        }
        return !k.startsWith("sec-") && !k.startsWith("proxy-");
    }

    private static String queryValue(String query, String name) {
        if (query == null || query.isEmpty()) return null;
        String needle = name + "=";
        int at = 0;
        while (at <= query.length()) {
            int next = query.indexOf('&', at);
            if (next < 0) next = query.length();
            String part = query.substring(at, next);
            if (part.startsWith(needle)) {
                try {
                    return URLDecoder.decode(part.substring(needle.length()), "UTF-8");
                } catch (Exception e) {
                    return null;
                }
            }
            at = next + 1;
        }
        return null;
    }

    private static String corsHeaders(String origin) {
        String allow = origin != null && !origin.isEmpty() && !"null".equals(origin) ? origin : "*";
        return "Access-Control-Allow-Origin: " + allow + "\r\n"
                + "Access-Control-Allow-Credentials: false\r\n"
                + "Vary: Origin\r\n";
    }

    private void writePreflight(Socket socket, String origin, String requestedHeaders) throws IOException {
        String headers = requestedHeaders != null && !requestedHeaders.isEmpty()
                ? cleanHeader(requestedHeaders)
                : "Authorization, Content-Type, Accept";
        String payload = "HTTP/1.1 204 No Content\r\n"
                + corsHeaders(origin)
                + "Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: " + headers + "\r\n"
                + "Access-Control-Max-Age: 600\r\n"
                + "Access-Control-Allow-Private-Network: true\r\n"
                + "Content-Length: 0\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(payload.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void writeError(Socket socket, int status, String message) throws IOException {
        String body = message + "\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + message + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                byte[] bytes = out.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') len--;
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (out.size() >= MAX_HEADER_LINE) throw new IOException("header line too long");
            out.write(c);
        }
        return out.size() == 0 ? null : new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String reason(String reason) {
        if (reason == null || reason.trim().isEmpty()) return "OK";
        return cleanHeader(reason);
    }

    private static String cleanHeader(String value) {
        if (value == null) return "";
        return value.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static String safe(String value) {
        if (value == null) return "";
        String v = value.replace('\r', ' ').replace('\n', ' ');
        return v.length() > 200 ? v.substring(0, 200) : v;
    }

    private void log(String line) {
        if (listener != null) listener.log(line);
    }
}
