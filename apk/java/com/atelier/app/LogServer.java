package com.atelier.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Journal HTTP sur la boucle locale : le seul canal lisible depuis Termux
 * pour savoir ce que fait l'app (aucun instrument ne voit le runtime d'une
 * autre appli, cf. AGENTS.md §13).
 *
 * Routes :
 *   /            etat + journal complet
 *   /_state      derniere ligne VERDICT + etat court
 *   /mock/v1/models   reponse OpenAI factice (selftest)
 *   /mock/v1/stream   SSE factice de 3 evenements (selftest du proxy)
 *
 * Java pur : pas d'import Android.
 */
public final class LogServer {

    public interface Source {
        String journal();
        String state();
    }

    private final ServerSocket server;
    private final Source source;
    private volatile boolean closed;

    public LogServer(int port, Source source) throws IOException {
        this.source = source;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8);
    }

    public int port() {
        return server.getLocalPort();
    }

    public void start() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                acceptLoop();
            }
        }, "atelier-log");
        t.setDaemon(true);
        t.start();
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
                        answer(client);
                    }
                }, "atelier-log-client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void answer(Socket client) {
        try {
            client.setSoTimeout(3000);
            InputStream in = client.getInputStream();
            String request = readLine(in);
            if (request == null) return;
            String[] parts = request.split(" ");
            String target = parts.length >= 2 ? parts[1] : "/";
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;

            if ("/_state".equals(path)) {
                write(client, "text/plain; charset=utf-8", stateText() + "\n");
            } else if ("/mock/v1/models".equals(path)) {
                write(client, "application/json",
                        "{\"object\":\"list\",\"data\":[{\"id\":\"atelier-selftest\",\"object\":\"model\"}]}");
            } else if ("/mock/v1/stream".equals(path)) {
                stream(client);
            } else {
                write(client, "text/plain; charset=utf-8",
                        "ETAT\n" + stateText() + "\n\nJOURNAL\n" + source.journal() + "\n");
            }
        } catch (Throwable ignored) {
            // un client casse n'emporte pas le journal
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
                // rien a faire
            }
        }
    }

    private String stateText() {
        String journal = source.journal();
        String verdict = "no-verdict";
        String[] lines = journal.split("\n");
        for (String line : lines) {
            if (line.startsWith("VERDICT=")) verdict = line;
        }
        String state = source.state();
        return verdict + "\n" + (state == null ? "" : state);
    }

    private void stream(Socket client) throws IOException {
        OutputStream out = client.getOutputStream();
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream; charset=utf-8\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        for (int i = 1; i <= 3; i++) {
            out.write(("event: tick\ndata: " + i + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void write(Socket client, String mime, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = client.getOutputStream();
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
