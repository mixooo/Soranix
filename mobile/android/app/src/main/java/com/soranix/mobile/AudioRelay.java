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
    /** For the phone's own music (/lf/<id>, /lf-art/<id>): PhoneMusic.java. */
    static android.content.Context ctx;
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

    /** A song (with seeking) or cover of the phone's own music, from Android's media library. */
    private static void local(OutputStream out, String method, String path, String range) throws Exception {
        boolean art = path.startsWith("/lf-art/");
        long id;
        try { id = Long.parseLong(path.substring(art ? 8 : 4).replaceAll("[^0-9].*$", "")); }
        catch (Exception e) { out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1)); return; }
        android.content.ContentResolver cr = ctx.getContentResolver();
        android.net.Uri uri = PhoneMusic.songUri(id);
        if (art) {
            byte[] jpg;
            try {
                if (android.os.Build.VERSION.SDK_INT < 29) throw new UnsupportedOperationException("covers need Android 10");
                android.graphics.Bitmap b = cr.loadThumbnail(uri, new android.util.Size(512, 512), null);
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, o);
                jpg = o.toByteArray();
            } catch (Exception e) {
                // no cover: an empty (see-through) picture, not a broken-picture sign in the lists
                byte[] none = android.util.Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=", android.util.Base64.DEFAULT);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: " + none.length
                        + "\r\nCache-Control: max-age=86400\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                if (!method.equals("HEAD")) out.write(none);
                return;
            }
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.length
                    + "\r\nCache-Control: max-age=86400\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            if (!method.equals("HEAD")) out.write(jpg);
            return;
        }
        try (android.content.res.AssetFileDescriptor fd = cr.openAssetFileDescriptor(uri, "r")) {
            if (fd == null) throw new java.io.FileNotFoundException();
            long size = fd.getLength() >= 0 ? fd.getLength() : fd.getParcelFileDescriptor().getStatSize();
            long from = 0, to = size - 1;
            boolean partial = false;
            if (range != null && range.startsWith("bytes=")) {
                String[] r = range.substring(6).split("-", 2);
                if (!r[0].isEmpty()) from = Long.parseLong(r[0].trim());
                if (r.length > 1 && !r[1].trim().isEmpty()) to = Math.min(size - 1, Long.parseLong(r[1].trim()));
                partial = true;
            }
            String type = cr.getType(uri);
            StringBuilder h = new StringBuilder();
            h.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: ").append(type == null ? "audio/mpeg" : type).append("\r\n");
            h.append("Content-Length: ").append(to - from + 1).append("\r\n");
            if (partial) h.append("Content-Range: bytes ").append(from).append('-').append(to).append('/').append(size).append("\r\n");
            h.append("Accept-Ranges: bytes\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Expose-Headers: Content-Length, Content-Range\r\nConnection: close\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (method.equals("HEAD")) return;
            try (java.io.FileInputStream in = fd.createInputStream()) {
                in.getChannel().position(in.getChannel().position() + from);
                byte[] buf = new byte[64 * 1024];
                long left = to - from + 1;
                int n;
                while (left > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, left))) > 0) { out.write(buf, 0, n); left -= n; }
            }
        } catch (java.io.FileNotFoundException e) {
            out.write("HTTP/1.1 404 Not Found\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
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
            if (path.startsWith("/lf/") || path.startsWith("/lf-art/")) { local(out, parts[0], path, range); return; }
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
