// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import javax.net.ssl.*;

/** Real HTTP and TLS with synthetic local indexes. No LAN interface or firewall changes. */
public final class ShareSmoke24 {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
    private static final String API = "/api/v1/search";
    private static SSLSocketFactory pinned;

    private static String request(ShareServer session, String route, String code, String query, int expected) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)new URL(session.origin + route).openConnection(Proxy.NO_PROXY);
        if (conn instanceof HttpsURLConnection) ((HttpsURLConnection)conn).setSSLSocketFactory(pinned);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(12000);
        conn.setInstanceFollowRedirects(false);
        try {
            if (code != null) conn.setRequestProperty("Authorization", "Bearer " + code);
            if (query != null) {
                byte[] raw = query.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type","text/plain; charset=UTF-8");
                conn.setFixedLengthStreamingMode(raw.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(raw); }
            }
            int result = conn.getResponseCode();
            check(result == expected, route + " got " + result + " expected " + expected);
            check("no-store".equals(conn.getHeaderField("Cache-Control")) &&
                    conn.getHeaderField("Access-Control-Allow-Origin") == null &&
                    conn.getHeaderField("Content-Security-Policy").contains("frame-ancestors 'none'"), "response policy");
            try (InputStream in = result >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                // HttpURLConnection may discard a 401 body when fixed-length
                // streaming prevents replay. The status and policy headers above still apply.
                if (in == null && result >= 400) return "";
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int n; (n = in.read(buffer)) != -1;) body.write(buffer,0,n);
                return body.toString("UTF-8");
            }
        } finally { conn.disconnect(); }
    }

    private static Inet4Address ip(String text) throws Exception {
        return (Inet4Address)InetAddress.getByName(text);
    }

    private static void verify() throws Exception {
        Path tmp = Files.createTempDirectory("share24-").toRealPath();
        Path profile = Files.createDirectory(tmp.resolve("profile"));
        System.setProperty("desk.home", profile.toString());
        File root = Files.createDirectory(tmp.resolve("shared")).toFile();
        File hidden = Files.createDirectory(tmp.resolve("private")).toFile();
        byte[] body = "远程核对合同 reference 77186 内部内容不要传出".getBytes(StandardCharsets.UTF_8);
        Files.write(root.toPath().resolve("合同 & 发票.txt"), body);
        Files.write(root.toPath().resolve("skip.txt"), body);
        Files.write(hidden.toPath().resolve("private.txt"), body);
        DeskStart.Config config = DeskStart.Config.load();
        config.dirs = Arrays.asList(root,hidden);
        config.exclude = "skip.txt";
        config.reserve = 2;
        config.validate(); config.save();
        DeskLibrary.init();
        DeskUI.extra = new File(DeskLibrary.base, "names.tsv");
        DeskUI.absent = new File(DeskLibrary.base, "absent.txt");
        DeskUI.readNames();
        DeskLibrary.update();
        DeskUI.coverage();
        Inet4Address loop = ip("127.0.0.1");
        check(ShareServer.accepts(ip("192.168.9.4"),24,ip("192.168.9.60")), "same subnet");
        check(!ShareServer.accepts(ip("192.168.9.4"),24,ip("192.168.2.60")), "other subnet");
        check(!ShareServer.accepts(ip("10.2.0.1"),8,ip("203.0.113.1")), "outside private networks");
        check(!ShareServer.accepts(loop,8,ip("192.168.9.3")), "loopback isolation");
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            javax.swing.JComboBox<String> hosts = DeskSettings.pick(-1);
            check(hosts.getSelectedIndex() == -1, "empty address list while loading");
            hosts.addItem("127.0.0.1");
            check(hosts.getSelectedIndex() == 0, "loopback selected first");
            if (!java.awt.GraphicsEnvironment.isHeadless()) {
                new SharePanel(null);
                for (java.awt.Window w : java.awt.Window.getWindows())
                    if (w instanceof javax.swing.JDialog) w.dispose();
            }
        });
        check(!SharePanel.activeSession(), "no server on startup");
        String old;
        ShareServer http = ShareServer.start(root,loop,0);
        try (ShareServer s = http) {
            old = s.token;
            String html = request(s,"/",null,null,200);
            check(!html.contains(old) && !html.contains(root.toString()) && html.contains("共享文档"), "static page");
            check(request(s,"/app.js",null,null,200).contains("textContent"), "local JS");
            request(s,"/app.css",null,null,200);
            request(s,API,null,null,404);
            request(s,API,null,"合同",401);
            request(s,API,"not-the-key","合同",401);
            request(s,API+"?q=test",s.token,"合同",405);
            request(s,API,s.token,"A",400);
            request(s,API,s.token,"***",400);
            request(s,API,s.token,String.join("",Collections.nCopies(210,"大")),413);
            String results = request(s,API,s.token,"远程核对",200);
            check(results.contains("合同 \\u0026 发票.txt") && !results.contains("private") &&
                !results.contains("skip") && !results.contains(root.toString()) &&
                !results.contains("内部内容") && !results.contains(s.token), "selected root, metadata only");
            check(s.count()==1 && request(s,API,s.token,"绝不会命中",200).contains("\"results\":[]"), "empty results");
            DeskUI.busy=true;
            request(s,API,s.token,"合同",503);
            DeskUI.busy=false;
        }
        check(!http.live(), "stop");
        try { request(http,"/",null,null,200); throw new AssertionError("closed port"); }
        catch (ConnectException expected) {}
        ShareCertificate cert = ShareCertificate.create(loop);
        check(cert.fingerprint.matches("[0-9A-F]{64}"),"fingerprint");
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null,null);
        trust.setCertificateEntry("folio",cert.certificate);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null,factory.getTrustManagers(),new SecureRandom());
        pinned=tls.getSocketFactory();
        try (ShareServer s = new ShareServer(root,loop,0,cert)) {
            request(s,API,old,"合同",401);
            check(request(s,API,s.token,"reference",200).contains("发票.txt"),"TLS query");
            check(!new String(Files.readAllBytes(DeskStart.conf.toPath()), StandardCharsets.UTF_8).contains(s.token),"no stored key");
            DeskLibrary.cfg=DeskStart.Config.load();
            check(!s.live(),"configuration invalidation");
            request(s,API,s.token,"合同",403);
        }
        System.out.println("PASS: loopback HTTP, pinned TLS, access codes, scope, filters, API, stop, session rotation");
    }

    public static void main(String[] args) {
        try { verify(); System.exit(0); }
        catch (Throwable ex) { ex.printStackTrace(); System.exit(1); }
    }
}
