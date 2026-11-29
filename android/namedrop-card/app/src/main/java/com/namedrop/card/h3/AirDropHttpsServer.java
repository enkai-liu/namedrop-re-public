package com.namedrop.card.h3;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/**
 * The legacy AirDrop transport: HTTPS/1.1 on the port our `_airdrop._tcp` record advertises. It
 * serves /Discover /Ask /Upload through the same NameDropReceiver.dispatch as the HTTP/3 listener.
 *
 * Why both: a real iPhone-to-iPhone share-sheet bump resolved the receiver's `_airdrop._tcp`
 * (port 8770, evidence take awdl-real-bump-20260813232720-sharesheet/), while every completed
 * NameDrop ran over `_asquic` + HTTP/3. Which one the NFC-initiated FILE send uses is unmeasured,
 * so we answer on both and the first bump says which.
 *
 * One thread per connection. Stock opendrop is single-threaded, and one stalled transfer wedged
 * every later one ("Waiting" forever, the project notes). TLS uses the SNAP cert; Everyone
 * mode accepts a self-signed identity. Pure Java (JSSE: Conscrypt on Android, the JDK on the Mac).
 */
public final class AirDropHttpsServer implements AutoCloseable {
    static final int MAX_BODY = 256 << 20;   // 256 MB; AirDrop bodies are held in memory
    static final int SO_TIMEOUT_MS = 120_000;

    private final ServerSocket server;
    private final NameDropReceiver rx;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "airdrop-https");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    private AirDropHttpsServer(ServerSocket server, NameDropReceiver rx) {
        this.server = server;
        this.rx = rx;
    }

    /** Bind [::]:port (0 = any free port) with the given identity and start accepting. */
    public static AirDropHttpsServer start(int port, KeyStore ks, char[] pw, NameDropReceiver rx) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, pw);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        SSLServerSocket s = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(InetAddress.getByName("::"), port), 16);
        s.setNeedClientAuth(false);
        s.setWantClientAuth(false);
        AirDropHttpsServer srv = new AirDropHttpsServer(s, rx);
        Thread acc = new Thread(srv::acceptLoop, "airdrop-https-accept");
        acc.setDaemon(true);
        acc.start();
        NameDropReceiver.log("serving AirDrop HTTPS/1.1 on [::]:" + s.getLocalPort() + " (_airdrop._tcp)");
        return srv;
    }

    public int port() { return server.getLocalPort(); }

    @Override
    public void close() {
        running = false;
        try { server.close(); } catch (IOException ignored) { }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket c = server.accept();
                pool.execute(() -> serve(c));
            } catch (IOException e) {
                if (running) NameDropReceiver.log("  https accept: " + e);
            }
        }
    }

    private void serve(Socket c) {
        String peer = String.valueOf(c.getRemoteSocketAddress());
        try (Socket sock = c) {
            sock.setSoTimeout(SO_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            while (true) {
                String line = readLine(in);
                if (line == null) return;                       // peer closed between requests
                if (line.isEmpty()) continue;
                String[] rl = line.split(" ");
                if (rl.length < 2) { respond(out, 400, new byte[0], true); return; }
                String method = rl[0], path = rl[1];
                Map<String, String> h = new HashMap<>();
                for (String hl; (hl = readLine(in)) != null && !hl.isEmpty(); ) {
                    int i = hl.indexOf(':');
                    if (i > 0) h.put(hl.substring(0, i).trim().toLowerCase(Locale.ROOT), hl.substring(i + 1).trim());
                }
                NameDropReceiver.log("*** HTTPS REQUEST *** " + method + " " + path + " from " + peer
                        + "  ua=" + h.getOrDefault("user-agent", "?"));
                if ("100-continue".equalsIgnoreCase(h.get("expect"))) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                }
                byte[] body = readBody(in, h);
                if (body == null) { respond(out, 413, new byte[0], true); return; }
                boolean close = "close".equalsIgnoreCase(h.get("connection"));
                if (!"POST".equals(method)) {
                    respond(out, "GET".equals(method) || "HEAD".equals(method) ? 200 : 405, new byte[0], close);
                } else {
                    NameDropReceiver.Reply r = rx.dispatch("https", path, h, body);
                    // opendrop closes after /Upload; so does a real receiver.
                    close |= path.toLowerCase(Locale.ROOT).startsWith("/upload");
                    respond(out, r.status, r.body, close);
                    NameDropReceiver.log("  -> " + r.status + " (" + r.body.length + " bytes)");
                }
                if (close) return;
            }
        } catch (Exception e) {
            NameDropReceiver.log("  https " + peer + ": " + e);
        }
    }

    /** The body by Content-Length or chunked; empty if neither; null if over MAX_BODY. */
    static byte[] readBody(InputStream in, Map<String, String> h) throws IOException {
        String te = h.getOrDefault("transfer-encoding", "");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (te.toLowerCase(Locale.ROOT).contains("chunked")) {
            while (true) {
                String sz = readLine(in);
                if (sz == null) throw new IOException("chunked body truncated (EOF before the 0-chunk)");
                sz = sz.trim();
                if (sz.isEmpty()) continue;
                int semi = sz.indexOf(';');
                int n = Integer.parseInt(semi >= 0 ? sz.substring(0, semi) : sz, 16);
                if (n == 0) {
                    for (String t; (t = readLine(in)) != null && !t.isEmpty(); ) { /* trailers */ }
                    return b.toByteArray();
                }
                if (b.size() + n > MAX_BODY) return null;
                b.write(readN(in, n));
                readLine(in);                                   // CRLF after each chunk
            }
        }
        String cl = h.get("content-length");
        if (cl == null) return new byte[0];
        long n = Long.parseLong(cl.trim());
        if (n > MAX_BODY) return null;
        return readN(in, (int) n);
    }

    private static byte[] readN(InputStream in, int n) throws IOException {
        byte[] buf = in.readNBytes(n);
        if (buf.length < n) throw new IOException("body truncated: " + buf.length + "/" + n);
        return buf;
    }

    /** One CRLF- (or LF-) terminated line, without the terminator; null at EOF before any byte. */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("header line too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    private static void respond(OutputStream out, int status, byte[] body, boolean close) throws IOException {
        String reason = status == 200 ? "OK" : status == 400 ? "Bad Request" : status == 404 ? "Not Found"
                : status == 405 ? "Method Not Allowed" : status == 413 ? "Payload Too Large" : "Error";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + (body.length > 0 ? "Content-Type: application/octet-stream\r\n" : "")
                + (close ? "Connection: close\r\n" : "")
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
