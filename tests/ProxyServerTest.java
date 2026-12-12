package com.atelier.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Proxy testee hors Android avec un serveur amont factice : preflight CORS,
 * retrait d'Origin, POST, streaming SSE, jeton et scheme refuses.
 */
public final class ProxyServerTest {

    private static final String ORIGIN = "https://appassets.androidplatform.net";
    private static int passed = 0;
    private static int failed = 0;
    private static ServerSocket upstream;
    private static volatile boolean stop = false;
    private static volatile String seenOrigin = "unset";

    private static void check(String name, boolean cond) {
        if (cond) {
            passed++;
            System.out.println("ok   " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    private static final class Resp {
        int status;
        String body;
        Map<String, List<String>> headers;
    }

    public static void main(String[] args) throws Exception {
        startUpstream();
        ProxyServer proxy = new ProxyServer(0, "testtoken", 8000, null);
        proxy.start();
        try {
            String target = "http://127.0.0.1:" + upstream.getLocalPort();
            String models = proxyUrl(proxy, target + "/v1/models");

            Map<String, String> pre = new LinkedHashMap<String, String>();
            pre.put("Origin", ORIGIN);
            pre.put("Access-Control-Request-Method", "POST");
            pre.put("Access-Control-Request-Headers", "authorization, content-type");
            Resp preflight = request("OPTIONS", models, pre, null);
            check("preflight 204", preflight.status == 204);
            check("preflight CORS origine", ORIGIN.equals(header(preflight, "Access-Control-Allow-Origin")));
            check("preflight echo des entetes",
                    header(preflight, "Access-Control-Allow-Headers").toLowerCase().contains("authorization"));
            check("preflight private network",
                    "true".equalsIgnoreCase(header(preflight, "Access-Control-Allow-Private-Network")));

            Resp get = request("GET", models, origin(), null);
            check("get 200", get.status == 200);
            check("get corps", get.body != null && get.body.contains("mock-model"));
            check("get CORS", ORIGIN.equals(header(get, "Access-Control-Allow-Origin")));
            check("origin retire vers l'amont", seenOrigin == null);

            Resp post = request("POST", proxyUrl(proxy, target + "/echo"), origin(), "bonjour");
            check("post statut", post.status == 200);
            check("post corps relaye", "bonjour".equals(post.body));

            Resp wrong = request("GET",
                    "http://127.0.0.1:" + proxy.port() + "/mauvais?url=" + enc(target + "/v1/models"),
                    origin(), null);
            check("jeton refuse", wrong.status == 403);

            Map<String, String> evil = new LinkedHashMap<String, String>();
            evil.put("Origin", "https://evil.example");
            Resp evilResp = request("GET", models, evil, null);
            check("origine refusee", evilResp.status == 403);

            Resp file = request("GET", proxyUrl(proxy, "file:///etc/passwd"), origin(), null);
            check("scheme refuse", file.status == 400);

            String sse = readSse(proxyUrl(proxy, target + "/sse"), origin());
            int events = count(sse, "data:");
            check("sse 3 evenements", events == 3);
        } finally {
            proxy.close();
            stop = true;
            try {
                upstream.close();
            } catch (IOException ignored) {
                // deja ferme
            }
        }

        System.out.println(passed + " ok, " + failed + " echec(s)");
        if (failed > 0) System.exit(1);
    }

    private static Map<String, String> origin() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("Origin", ORIGIN);
        return h;
    }

    private static String proxyUrl(ProxyServer proxy, String url) throws Exception {
        return proxy.baseUrl() + "?url=" + enc(url);
    }

    private static String enc(String value) throws Exception {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static String header(Resp r, String name) {
        if (r.headers == null) return "";
        for (Map.Entry<String, List<String>> e : r.headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                List<String> values = e.getValue();
                return values == null || values.isEmpty() ? "" : values.get(0);
            }
        }
        return "";
    }

    private static int count(String text, String needle) {
        int n = 0;
        int at = 0;
        while ((at = text.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    /**
     * Client HTTP brut. Indispensable ici : le HttpURLConnection de ce JDK
     * supprime silencieusement l'en-tete Origin, ce qui ferait tester autre
     * chose que ce que le proxy recoit d'un navigateur.
     */
    private static Resp request(String method, String url, Map<String, String> headers, String body)
            throws Exception {
        URL u = new URL(url);
        Socket s = new Socket(u.getHost(), u.getPort());
        try {
            s.setSoTimeout(8000);
            byte[] payload = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(u.getFile()).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(u.getHost()).append(':').append(u.getPort()).append("\r\n");
            boolean hasLength = false;
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if ("content-length".equalsIgnoreCase(e.getKey())) hasLength = true;
                    req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            if (payload != null && !hasLength) {
                req.append("Content-Length: ").append(payload.length).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            OutputStream out = s.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (payload != null) out.write(payload);
            out.flush();

            String all = readAll(s.getInputStream());
            int split = all.indexOf("\r\n\r\n");
            String head = split >= 0 ? all.substring(0, split) : all;
            Resp r = new Resp();
            r.headers = new LinkedHashMap<String, List<String>>();
            String[] lines = head.split("\r\n");
            if (lines.length == 0) throw new IOException("reponse vide");
            String[] statusLine = lines[0].split(" ");
            if (statusLine.length < 2) throw new IOException("statut illisible: " + lines[0]);
            r.status = Integer.parseInt(statusLine[1]);
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon <= 0) continue;
                String name = lines[i].substring(0, colon).trim();
                String value = lines[i].substring(colon + 1).trim();
                List<String> values = r.headers.get(name);
                if (values == null) {
                    values = new ArrayList<String>();
                    r.headers.put(name, values);
                }
                values.add(value);
            }
            r.body = split >= 0 ? all.substring(split + 4) : "";
            return r;
        } finally {
            s.close();
        }
    }

    private static String readSse(String url, Map<String, String> headers) throws Exception {
        Resp r = request("GET", url, headers, null);
        if (r.status != 200) throw new IOException("SSE statut " + r.status);
        return r.body;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void startUpstream() throws IOException {
        upstream = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!stop) {
                    try {
                        final Socket socket = upstream.accept();
                        Thread client = new Thread(new Runnable() {
                            public void run() {
                                serve(socket);
                            }
                        });
                        client.setDaemon(true);
                        client.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            }
        }, "mock-upstream");
        t.setDaemon(true);
        t.start();
    }

    private static void serve(Socket socket) {
        try {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            String line = readLine(in);
            if (line == null) return;
            String[] parts = line.split(" ");
            String method = parts[0];
            String path = parts.length > 1 ? parts[1] : "/";

            Map<String, String> headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            while (true) {
                String l = readLine(in);
                if (l == null || l.isEmpty()) break;
                int colon = l.indexOf(':');
                if (colon > 0) headers.put(l.substring(0, colon).trim(), l.substring(colon + 1).trim());
            }
            int length = 0;
            String cl = headers.get("content-length");
            if (cl != null && !cl.trim().isEmpty()) length = Integer.parseInt(cl.trim());
            byte[] body = new byte[length];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) break;
                off += n;
            }

            if (path.startsWith("/v1/models")) {
                seenOrigin = headers.get("origin");
                writeFixed(socket, 200, "application/json",
                        "{\"object\":\"list\",\"data\":[{\"id\":\"mock-model\"}]}");
            } else if ("/echo".equals(path) && "POST".equals(method)) {
                writeFixed(socket, 200, "text/plain; charset=utf-8",
                        new String(body, StandardCharsets.UTF_8));
            } else if ("/sse".equals(path)) {
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                        + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                for (int i = 1; i <= 3; i++) {
                    out.write(("event: tick\ndata: " + i + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(30);
                }
            } else {
                writeFixed(socket, 404, "text/plain", "no");
            }
        } catch (Exception ignored) {
            // client coupe
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // rien a faire
            }
        }
    }

    private static void writeFixed(Socket socket, int status, String mime, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " X\r\n"
                + "Content-Type: " + mime + "\r\n"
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
            if (out.size() > 8192) throw new IOException("ligne trop longue");
            out.write(c);
        }
        return out.size() == 0 ? null : new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }
}
