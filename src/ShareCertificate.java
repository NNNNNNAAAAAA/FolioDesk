// SPDX-License-Identifier: EPL-1.0
import java.io.*;
import java.net.Inet4Address;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

/** Each LAN session has its own identity. No installation in the OS trust store. */
final class ShareCertificate {
    private static final SecureRandom RANDOM = new SecureRandom();
    final SSLContext context;
    final String fingerprint;
    final X509Certificate certificate;

    static String randomKey() {
        byte[] raw = new byte[24];
        RANDOM.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private ShareCertificate(KeyStore keys, char[] pass) throws Exception {
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, pass);
        context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, RANDOM);
        certificate = (X509Certificate)keys.getCertificate("share");
        certificate.checkValidity();
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringBuilder text = new StringBuilder();
        for (byte b : hash) text.append(String.format(Locale.ROOT, "%02X", b & 255));
        fingerprint = text.toString();
    }

    static ShareCertificate create(Inet4Address address) throws Exception {
        Path tool = Paths.get(System.getProperty("java.home"), "bin", "keytool.exe").toRealPath();
        if (!Files.isRegularFile(tool)) throw new IOException("找不到运行环境中的 keytool。");
        String secret = randomKey();
        char[] pass = secret.toCharArray();
        // keytool needs an absent store. Use a fresh private staging directory,
        // an encrypted store and a per-process password outside the command line.
        Path dir = Files.createTempDirectory("folio-tls-");
        Path path = dir.resolve("session.p12");
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(tool.toString(), "-genkeypair", "-noprompt",
                    "-alias", "share", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-sigalg", "SHA256withECDSA", "-validity", "1",
                    "-dname", "CN=FolioDesk", "-ext", "SAN=ip:" + address.getHostAddress(),
                    "-ext", "EKU=serverAuth", "-storetype", "PKCS12", "-keystore", path.toString(),
                    "-storepass:env", "FOLIO_STORE_PASSWORD");
            pb.environment().put("FOLIO_STORE_PASSWORD", secret);
            pb.redirectErrorStream(true);
            process = pb.start();
            process.getOutputStream().close();
            if (!process.waitFor(25, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new IOException("局域网证书准备失败。");
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                keys.load(input, pass);
            }
            return new ShareCertificate(keys, pass);
        } finally {
            Arrays.fill(pass, (char)0);
            if (process != null) {
                if (process.isAlive()) process.destroyForcibly().waitFor(3, TimeUnit.SECONDS);
                process.getInputStream().close();
            }
            Files.deleteIfExists(path);
            Files.deleteIfExists(dir);
        }
    }
}
