// SPDX-License-Identifier: EPL-1.0
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.SSLParameters;

/** A single read-only session, explicitly started by the owner from the desktop.
 * No document, snippet, local absolute path or configuration is served. */
final class ShareServer implements AutoCloseable {
    static final int LIMIT = 50;
    private static final Charset UTF8 = StandardCharsets.UTF_8;
    private static final long LIFE = TimeUnit.HOURS.toNanos(2);
    private final long created = System.nanoTime();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean searching = new AtomicBoolean();
    private final Inet4Address bind;
    private final int prefix;
    private final HttpServer server;
    private final ThreadPoolExecutor requests;
    private final ScheduledExecutorService timer;
    private final DeskStart.Config config;
    private final File root;
    final String authority, origin, token, fingerprint;
    private long window;
    private int issued;
    private final AtomicInteger completed = new AtomicInteger();

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r, "FolioDesk shared search");
        t.setDaemon(true);
        return t;
    }

    static List<Inet4Address> addresses() throws IOException {
        List<Inet4Address> result = new ArrayList<>();
        result.add((Inet4Address)InetAddress.getByName("127.0.0.1"));
        Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
        while (all != null && all.hasMoreElements()) {
            NetworkInterface net = all.nextElement();
            if (!net.isUp() || net.isLoopback()) continue;
            for (InterfaceAddress entry : net.getInterfaceAddresses()) {
                InetAddress a = entry.getAddress();
                if (a instanceof Inet4Address && a.isSiteLocalAddress() && entry.getNetworkPrefixLength() > 0
                        && !result.contains(a)) result.add((Inet4Address)a);
            }
        }
        return result;
    }

    static boolean accepts(Inet4Address local, int prefix, InetAddress remote) {
        if (!(remote instanceof Inet4Address)) return false;
        if (local.isLoopbackAddress()) return remote.equals(local);
        if (!local.isSiteLocalAddress() || !remote.isSiteLocalAddress() || prefix < 1 || prefix > 32) return false;
        int diff = ByteBuffer.wrap(local.getAddress()).getInt() ^ ByteBuffer.wrap(remote.getAddress()).getInt();
        return (diff >>> (32 - prefix)) == 0;
    }

    static ShareServer start(File root, Inet4Address address, int port) throws Exception {
        if (!addresses().contains(address)) throw new IOException("请选择当前可用的本机地址。");
        if (port != 0 && (port < 1024 || port > 65535)) throw new IOException("端口范围为 1024 到 65535。");
        ShareCertificate certificate = address.isLoopbackAddress() ? null : ShareCertificate.create(address);
        return new ShareServer(root, address, port, certificate);
    }

    // Package-visible so the isolated test can exercise TLS on loopback.
    ShareServer(File root, Inet4Address address, int port, ShareCertificate certificate) throws Exception {
        config = DeskLibrary.cfg;
        if (config == null || root == null || !config.dirs.contains(root) || !DeskSearch.validScope(root))
            throw new IOException("请先保存一个可用的索引目录。");
        this.root = root;
        bind = address;
        int bits = -1;
        NetworkInterface nic = NetworkInterface.getByInetAddress(bind);
        if (nic != null && nic.isUp()) for (InterfaceAddress i : nic.getInterfaceAddresses())
            if (bind.equals(i.getAddress())) bits = i.getNetworkPrefixLength();
        if (!accepts(address, bits, address) || (!address.isLoopbackAddress() && certificate == null))
            throw new IOException("请选择本机回环或专用网络 IPv4 地址。");
        prefix = bits;
        token = ShareCertificate.randomKey();
        fingerprint = certificate == null ? "" : certificate.fingerprint;
        // The app ships with OpenJDK 21. Keep slow connections and headers bounded.
        setDefault("sun.net.httpserver.maxReqTime", "10000");
        setDefault("sun.net.httpserver.maxRspTime", "20000");
        setDefault("sun.net.httpserver.maxReqHeaders", "40");
        setDefault("sun.net.httpserver.maxReqHeaderSize", "12288");
        setDefault("jdk.httpserver.maxConnections", "12");
        setDefault("sun.net.httpserver.idleInterval", "10");
        InetSocketAddress endpoint = new InetSocketAddress(bind, port);
        if (certificate != null) {
            HttpsServer secured = HttpsServer.create();
            secured.setHttpsConfigurator(new HttpsConfigurator(certificate.context) {
                public void configure(HttpsParameters p) {
                    SSLParameters params = getSSLContext().getDefaultSSLParameters();
                    params.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                    p.setSSLParameters(params);
                }
            });
            server = secured;
        } else server = HttpServer.create();
        requests = new ThreadPoolExecutor(1, 3, 10, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(6), ShareServer::daemon);
        requests.allowCoreThreadTimeOut(true);
        timer = Executors.newSingleThreadScheduledExecutor(ShareServer::daemon);
        try {
            server.bind(endpoint, 8);
            authority = bind.getHostAddress() + ":" + server.getAddress().getPort();
            origin = (certificate == null ? "http://" : "https://") + authority;
            server.createContext("/", this::handle);
            server.setExecutor(requests);
            server.start();
            timer.schedule(this::close, LIFE, TimeUnit.NANOSECONDS);
        } catch (Exception problem) {
            close();
            throw problem;
        }
    }

    private static void setDefault(String key, String value) {
        if (System.getProperty(key) == null) System.setProperty(key, value);
    }

    int minutesLeft() {
        return (int)Math.max(0, TimeUnit.NANOSECONDS.toMinutes(LIFE - (System.nanoTime() - created)) + 1);
    }
    int count() { return completed.get(); }
    File scope() { return root; }
    boolean live() {
        return !closed.get() && System.nanoTime() - created < LIFE && config == DeskLibrary.cfg;
    }
    @Override public void close() {
        if (closed.compareAndSet(false, true)) {
            try { server.stop(0); } finally { requests.shutdownNow(); timer.shutdownNow(); }
        }
    }

    private static String single(Headers headers, String name) {
        List<String> values = headers.get(name);
        return values == null ? "" : values.size() == 1 ? values.get(0) : "!";
    }

    private static void send(HttpExchange x, int code, String type, String value) throws IOException {
        Headers h = x.getResponseHeaders();
        h.set("Cache-Control", "no-store");
        h.set("Content-Type", type + "; charset=utf-8");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Cross-Origin-Resource-Policy", "same-origin");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Connection", "close");
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        byte[] bytes = value.getBytes(UTF8);
        x.sendResponseHeaders(code, bytes.length);
        x.getResponseBody().write(bytes);
    }

    private static void error(HttpExchange x, int status) throws IOException {
        send(x, status, "application/json", "{\"error\":" + status + "}");
    }

    private synchronized boolean permit() {
        long now = System.nanoTime();
        if (issued == 0 || now - window >= TimeUnit.MINUTES.toNanos(1)) {
            window = now;
            issued = 0;
        }
        return ++issued <= 60;
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            Headers h = x.getRequestHeaders();
            String originHeader = single(h, "Origin");
            if (!live() || !accepts(bind, prefix, x.getRemoteAddress().getAddress()) ||
                    !authority.equals(single(h, "Host")) ||
                    (!originHeader.isEmpty() && !origin.equals(originHeader)) ||
                    "cross-site".equals(single(h, "Sec-Fetch-Site"))) {
                error(x, 403); return;
            }
            String target = x.getRequestURI().toASCIIString();
            if ("GET".equals(x.getRequestMethod())) {
                if ("/".equals(target)) send(x, 200, "text/html", SharePage.HTML);
                else if ("/app.css".equals(target)) send(x, 200, "text/css", SharePage.CSS);
                else if ("/app.js".equals(target)) send(x, 200, "application/javascript", SharePage.JS);
                else error(x, 404);
                return;
            }
            if (!"POST".equals(x.getRequestMethod()) || !"/api/v1/search".equals(target)) {
                error(x, 405); return;
            }
            if (!MessageDigest.isEqual(("Bearer " + token).getBytes(UTF8), single(h, "Authorization").getBytes(UTF8))) {
                error(x, 401); return;
            }
            if (!permit()) { error(x, 429); return; }
            if (!single(h, "Content-Type").matches("(?i)text/plain(?:\\s*;\\s*charset=utf-8)?")) {
                error(x, 415); return;
            }
            String size = single(h, "Content-Length");
            if (!size.matches("[1-9][0-9]{0,2}") || Integer.parseInt(size) > 512 || h.containsKey("Transfer-Encoding")) {
                error(x, 413); return;
            }
            byte[] raw = new byte[Integer.parseInt(size)];
            new DataInputStream(x.getRequestBody()).readFully(raw);
            String q;
            try { q = UTF8.newDecoder().decode(ByteBuffer.wrap(raw)).toString().trim(); }
            catch (CharacterCodingException e) { error(x, 400); return; }
            if (q.length() > 128 || q.codePointCount(0, q.length()) < 2 ||
                    q.codePoints().anyMatch(Character::isISOControl) || !q.codePoints().anyMatch(Character::isLetterOrDigit)) {
                error(x, 400); return;
            }
            if (!searching.compareAndSet(false, true)) { error(x, 429); return; }
            try { search(x, q); }
            finally { searching.set(false); }
        } finally { x.close(); }
    }

    private void search(HttpExchange x, String term) throws IOException {
        if (DeskUI.busy || DeskUI.querying || !live()) { error(x, 503); return; }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        AtomicBoolean expired = new AtomicBoolean();
        Future<String> reply = DeskUI.worker.submit(() -> {
            if (expired.get() || !live() || DeskUI.busy || !DeskSearch.validScope(root) ||
                    !DeskLibrary.active.containsKey(root)) throw new CancellationException();
            DeskSearch.Options options = new DeskSearch.Options();
            options.hanVariants = config.hanVariants;
            options.resultLimit = LIMIT + 1;
            // Literal phrase only. Never run user-supplied advanced syntax, regex,
            // original-document verification, preview rendering or open actions.
            DeskSearch query = new DeskSearch(() -> !live() || expired.get() ||
                    DeskUI.busy || DeskUI.querying || System.nanoTime() - deadline >= 0);
            query.run(term, DeskStart.Config.PHRASE, DeskUI.stale, DeskUI.names, null, root, options);
            SearchRank.sort(query.hits, term);
            return results(root, query.hits, query.truncated);
        });
        String json;
        try {
            json = reply.get(8, TimeUnit.SECONDS);
        } catch (Exception problem) {
            expired.set(true);
            reply.cancel(false);
            if (problem instanceof InterruptedException) Thread.currentThread().interrupt();
            error(x, problem instanceof TimeoutException ? 504 : 503);
            return;
        }
        if (!live()) { error(x, 403); return; }
        completed.incrementAndGet();
        send(x, 200, "application/json", json);
    }

    static String results(File root, List<DeskUI.Hit> hits, boolean truncated) throws IOException {
        StringBuilder json = new StringBuilder("{\"results\":[");
        int n = 0;
        for (DeskUI.Hit hit : hits) {
            File f = new File(hit.path);
            if (!f.toPath().startsWith(root.toPath()) || !DeskLibrary.canRead(f)) continue;
            String name = root.toPath().relativize(f.toPath()).toString().replace('\\', '/');
            if (name.length() > 1024) { truncated = true; continue; }
            if (n >= LIMIT) { truncated = true; break; }
            if (n++ != 0) json.append(',');
            json.append("{\"path\":");
            quote(json, name);
            json.append(",\"sizeKiB\":").append(hit.kb).append(",\"modified\":").append(hit.time).append('}');
        }
        return json.append("],\"limited\":").append(truncated).append('}').toString();
    }

    private static void quote(StringBuilder b, String value) {
        b.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32 || c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029')
                b.append(String.format(Locale.ROOT, "\\u%04x", (int)c));
            else b.append(c);
        }
        b.append('"');
    }
}
