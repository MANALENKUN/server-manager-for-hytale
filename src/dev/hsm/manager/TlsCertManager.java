package dev.hsm.manager;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/** Manages the local PKCS#12 self-signed TLS certificate for LAN HTTPS access using JDK keytool. */
public final class TlsCertManager {
    private static final String ALIAS = "hsm-remote";

    private final Path p12File;
    private final Path cerFile;

    public TlsCertManager(Path homeDir) {
        this.p12File = homeDir.resolve("remote_tls.p12");
        this.cerFile = homeDir.resolve("remote_tls.cer");
    }

    public Path p12File() {
        return p12File;
    }

    public Path cerFile() {
        return cerFile;
    }

    public boolean hasCertFiles() {
        return Files.isRegularFile(p12File) && Files.isRegularFile(cerFile);
    }

    public static List<String> localDnsNames() {
        Set<String> names = new LinkedHashSet<>();
        names.add("localhost");
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                String clean = host.trim();
                names.add(clean);
                if (!clean.contains(".")) {
                    names.add(clean + ".local");
                }
            }
        } catch (IOException ignored) {
            // fallback to localhost only
        }
        return new ArrayList<>(names);
    }

    public static List<String> localLanIps() {
        Set<String> ips = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address v4 && !v4.isLoopbackAddress() && !v4.isLinkLocalAddress()) {
                        ips.add(v4.getHostAddress());
                    }
                }
            }
        } catch (IOException ignored) {
            // best effort
        }
        return new ArrayList<>(ips);
    }

    public synchronized SSLContext ensureAndLoad(String keystorePass, boolean forceRegenerate) throws IOException {
        if (forceRegenerate || !Files.isRegularFile(p12File)) {
            generateSelfSigned(keystorePass);
        } else if (!Files.isRegularFile(cerFile)) {
            exportCer(keystorePass);
        }
        try {
            return loadContext(keystorePass);
        } catch (GeneralSecurityException | IOException ex) {
            if (!forceRegenerate) {
                generateSelfSigned(keystorePass);
                try {
                    return loadContext(keystorePass);
                } catch (GeneralSecurityException ex2) {
                    throw new IOException("TLSキーストアの読み込みに失敗: " + ex2.getMessage(), ex2);
                }
            }
            throw new IOException("TLSキーストアの読み込みに失敗: " + ex.getMessage(), ex);
        }
    }

    public synchronized String certSummary(String keystorePass) {
        if (!Files.isRegularFile(p12File)) {
            return "";
        }
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            try (var is = Files.newInputStream(p12File)) {
                ks.load(is, keystorePass.toCharArray());
            }
            Certificate c = ks.getCertificate(ALIAS);
            if (c instanceof X509Certificate x) {
                return "有効期限: " + x.getNotAfter().toInstant().toString().substring(0, 10);
            }
        } catch (Exception ignored) {
            // ignore summary failure
        }
        return "";
    }

    private SSLContext loadContext(String keystorePass) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var is = Files.newInputStream(p12File)) {
            ks.load(is, keystorePass.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, keystorePass.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private void generateSelfSigned(String keystorePass) throws IOException {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool.exe");
        if (!Files.isRegularFile(keytool)) {
            keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        }
        if (!Files.isRegularFile(keytool)) {
            throw new IOException("keytool が見つかりません: " + keytool);
        }

        List<String> sanEntries = new ArrayList<>();
        for (String dns : localDnsNames()) {
            sanEntries.add("dns:" + dns);
        }
        sanEntries.add("ip:127.0.0.1");
        for (String ip : localLanIps()) {
            sanEntries.add("ip:" + ip);
        }
        String san = "SAN=" + String.join(",", sanEntries);

        Path tmpP12 = p12File.resolveSibling("remote_tls.p12.tmp");
        Files.deleteIfExists(tmpP12);
        List<String> cmd = List.of(
                keytool.toString(),
                "-genkeypair",
                "-alias", ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-sigalg", "SHA256withRSA",
                "-validity", "825",
                "-storetype", "PKCS12",
                "-keystore", tmpP12.toString(),
                "-storepass", keystorePass,
                "-keypass", keystorePass,
                "-dname", "CN=Server Manager for Hytale",
                "-ext", san,
                "-ext", "EKU=serverAuth");
        runKeytool(cmd);
        try {
            Files.move(tmpP12, p12File, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicEx) {
            Files.move(tmpP12, p12File, StandardCopyOption.REPLACE_EXISTING);
        }
        exportCer(keystorePass);
    }

    private void exportCer(String keystorePass) throws IOException {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool.exe");
        if (!Files.isRegularFile(keytool)) {
            keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        }
        Path tmpCer = cerFile.resolveSibling("remote_tls.cer.tmp");
        Files.deleteIfExists(tmpCer);
        runKeytool(List.of(
                keytool.toString(),
                "-exportcert",
                "-alias", ALIAS,
                "-storetype", "PKCS12",
                "-keystore", p12File.toString(),
                "-storepass", keystorePass,
                "-file", tmpCer.toString()));
        try {
            Files.move(tmpCer, cerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicEx) {
            Files.move(tmpCer, cerFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void runKeytool(List<String> cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("keytool がタイムアウトしました");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("keytool が中断されました");
        }
        if (p.exitValue() != 0) {
            throw new IOException("keytool 失敗 (" + p.exitValue() + "): " + output.trim());
        }
    }
}
