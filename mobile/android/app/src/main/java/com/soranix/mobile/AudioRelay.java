package com.soranix.mobile;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * A tiny audio relay on this phone only (127.0.0.1): the player asks it for
 * http://127.0.0.1:PORT/a?u=<song link>, and it streams the song from the music service with
 * the header the page needs for its equalizer and visualizers (Access-Control-Allow-Origin),
 * which the service's own servers leave out. Seeking works (Range is passed along). Only the
 * music services' own hosts are relayed (Pandora's, and the servers the player was given links to:
 * your Navidrome or Plex server), nothing else.
 */
final class AudioRelay {
    private static ServerSocket server;
    /** Servers the player was given links to (your Navidrome or Plex server): relayed too. */
    static final java.util.Set<String> extraHosts = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    static synchronized int start() throws Exception {
        if (server != null) return server.getLocalPort();
        server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "relay").start();
                } catch (Exception e) {
                    return;
                }
            }
        }, "relay-accept");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    private static boolean allowed(URL u) {
        String h = u.getHost().toLowerCase(Locale.ROOT);
        String hp = u.getPort() > 0 ? h + ":" + u.getPort() : h;
        return ("https".equals(u.getProtocol()) || "http".equals(u.getProtocol()))
                && (h.endsWith(".p-cdn.us") || h.endsWith(".p-cdn.com") || h.endsWith(".pandora.com")
                    || extraHosts.contains(hp) || extraHosts.contains(h));
    }

    private static void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(30000);
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.ISO_8859_1));
            String first = in.readLine();
            if (first == null) return;
            String range = null, line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("range")) range = line.substring(c + 1).trim();
            }
            OutputStream out = sock.getOutputStream();
            String[] parts = first.split(" ");
            if (parts.length < 2) return;
            if (parts[0].equals("OPTIONS")) {
                out.write(("HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Range\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            String path = parts[1];
            int q = path.indexOf("?u=");
            if (q < 0) { out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)); return; }
            URL target = new URL(URLDecoder.decode(path.substring(q + 3), "UTF-8"));
            if (!allowed(target)) { out.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)); return; }
            HttpURLConnection c = (HttpURLConnection) target.openConnection();
            c.setConnectTimeout(20000);
            c.setReadTimeout(30000);
            if (range != null) c.setRequestProperty("Range", range);
            int code = c.getResponseCode();
            StringBuilder h = new StringBuilder();
            h.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content" : code == 200 ? " OK" : " Error").append("\r\n");
            for (String k : new String[]{"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"}) {
                String v = c.getHeaderField(k);
                if (v != null) h.append(k).append(": ").append(v).append("\r\n");
            }
            if (c.getHeaderField("Accept-Ranges") == null) h.append("Accept-Ranges: bytes\r\n");
            h.append("Access-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range\r\nConnection: close\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (parts[0].equals("HEAD")) return;
            try (InputStream body = code >= 400 ? c.getErrorStream() : c.getInputStream()) {
                if (body == null) return;
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = body.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                c.disconnect();
            }
        } catch (Exception ignored) {
            // (the player stopped or skipped: the connection just closes)
        }
    }
}
