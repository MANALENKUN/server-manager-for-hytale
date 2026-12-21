package dev.hsm.manager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Persistent remote access configuration, trusted devices (passkey/passcode), pairing codes and sessions. */
public final class RemoteAuthService {
    public static final int DEFAULT_REMOTE_PORT = 18761;
    public static final String BIND_LAN = "0.0.0.0";
    public static final String BIND_LOOPBACK = "127.0.0.1";
    public static final String TLS_SELF_SIGNED = "self-signed";
    public static final String TLS_HTTP = "http";

    private static final long PAIRING_DEFAULT_TTL_MS = 180_000L;
    private static final int PAIRING_MAX_ATTEMPTS = 5;
    private static final long CHALLENGE_TTL_MS = 180_000L;
    private static final long SESSION_IDLE_MS = 24L * 3600_000L;
    private static final long SESSION_MAX_AGE_MS = 7L * 24L * 3600_000L;
    private static final int RATE_MAX_FAILS = 5;
    private static final long RATE_WINDOW_MS = 120_000L;
    private static final long RATE_LOCK_MS = 60_000L;
    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final String CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    public record RemoteConfig(
            boolean enabled,
            int port,
            String bindAddress,
            String tlsMode,
            String rpIdOverride,
            String keystorePass) {
        public RemoteConfig {
            port = (port >= 1024 && port <= 65535) ? port : DEFAULT_REMOTE_PORT;
            bindAddress = BIND_LOOPBACK.equals(bindAddress) ? BIND_LOOPBACK : BIND_LAN;
            tlsMode = TLS_HTTP.equalsIgnoreCase(tlsMode) ? TLS_HTTP : TLS_SELF_SIGNED;
            rpIdOverride = rpIdOverride == null ? "" : rpIdOverride.trim().toLowerCase(Locale.ROOT);
            keystorePass = keystorePass == null ? "" : keystorePass;
        }
    }

    public record DeviceRecord(
            String id,
            String name,
            String kind,
            String rpId,
            String credentialId,
            String publicKeyB64,
            int alg,
            long signCount,
            String passcodeSalt,
            String passcodeHash,
            long createdAtMs,
            long lastUsedAtMs,
            String lastIp) {

        public Map<String, Object> toStoredMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("kind", kind);
            m.put("rpId", rpId);
            m.put("credentialId", credentialId);
            m.put("publicKeyB64", publicKeyB64);
            m.put("alg", alg);
            m.put("signCount", signCount);
            m.put("passcodeSalt", passcodeSalt);
            m.put("passcodeHash", passcodeHash);
            m.put("createdAtMs", createdAtMs);
            m.put("lastUsedAtMs", lastUsedAtMs);
            m.put("lastIp", lastIp);
            return m;
        }

        public Map<String, Object> toPublicSummary(boolean activeSession) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("kind", kind);
            m.put("rpId", rpId);
            m.put("createdAtMs", createdAtMs);
            m.put("lastUsedAtMs", lastUsedAtMs);
            m.put("lastIp", lastIp);
            m.put("activeSession", activeSession);
            return m;
        }

        public DeviceRecord withSignCount(long nextCount, long usedAt, String ip) {
            return new DeviceRecord(id, name, kind, rpId, credentialId, publicKeyB64, alg,
                    nextCount, passcodeSalt, passcodeHash, createdAtMs, usedAt, ip);
        }

        public DeviceRecord withUsed(long usedAt, String ip) {
            return new DeviceRecord(id, name, kind, rpId, credentialId, publicKeyB64, alg,
                    signCount, passcodeSalt, passcodeHash, createdAtMs, usedAt, ip);
        }
    }

    public record SessionInfo(
            String sid,
            String deviceId,
            String deviceName,
            String kind,
            String ip,
            long createdAtMs,
            long lastSeenAtMs,
            long expiresAtMs) { }

    private record PairingState(String codeNorm, String codeDisplay, String hint, long issuedAtMs, long expiresAtMs, int attempts) { }

    private record PendingChallenge(String challengeB64, String kind, String rpId, String origin, String deviceName, long expiresAtMs) { }

    private static final class RateEntry {
        int fails;
        long windowStartMs;
        long lockedUntilMs;
    }

    private final Path file;
    private final SecureRandom rng = new SecureRandom();
    private RemoteConfig config;
    private final List<DeviceRecord> devices = new ArrayList<>();
    private PairingState pairing;
    private final Map<String, SessionInfo> sessions = new ConcurrentHashMap<>();
    private final Map<String, PendingChallenge> challenges = new ConcurrentHashMap<>();
    private final Map<String, RateEntry> rateLimits = new ConcurrentHashMap<>();

    public RemoteAuthService(Path file) {
        this.file = file;
        load();
    }

    private synchronized void load() {
        devices.clear();
        RemoteConfig def = new RemoteConfig(false, DEFAULT_REMOTE_PORT, BIND_LAN, TLS_SELF_SIGNED, "", generateSecret(24));
        if (Files.isRegularFile(file)) {
            try {
                Map<String, Object> root = Json.obj(Json.parse(Files.readString(file, StandardCharsets.UTF_8)));
                String pass = Json.str(root, "keystorePass", "");
                if (pass.isBlank()) {
                    pass = def.keystorePass();
                }
                this.config = new RemoteConfig(
                        Json.bool(root, "enabled", false),
                        Json.num(root, "port", DEFAULT_REMOTE_PORT),
                        Json.str(root, "bindAddress", BIND_LAN),
                        Json.str(root, "tlsMode", TLS_SELF_SIGNED),
                        Json.str(root, "rpIdOverride", ""),
                        pass);
                for (Object o : Json.list(root.get("devices"))) {
                    Map<String, Object> dm = Json.obj(o);
                    String id = Json.str(dm, "id", "").trim();
                    String name = Json.str(dm, "name", "").trim();
                    if (!id.isEmpty() && !name.isEmpty()) {
                        devices.add(new DeviceRecord(
                                id,
                                name,
                                Json.str(dm, "kind", "passkey"),
                                Json.str(dm, "rpId", ""),
                                Json.str(dm, "credentialId", ""),
                                Json.str(dm, "publicKeyB64", ""),
                                Json.num(dm, "alg", WebAuthnVerifier.ALG_ES256),
                                longVal(dm.get("signCount"), 0L),
                                Json.str(dm, "passcodeSalt", ""),
                                Json.str(dm, "passcodeHash", ""),
                                longVal(dm.get("createdAtMs"), 0L),
                                longVal(dm.get("lastUsedAtMs"), 0L),
                                Json.str(dm, "lastIp", "")));
                    }
                }
                return;
            } catch (IOException | RuntimeException ex) {
                System.err.println("[RemoteAuth] remote_auth.json unreadable (" + ex.getMessage() + "); using defaults");
            }
        }
        this.config = def;
    }

    private synchronized void save() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("enabled", config.enabled());
        root.put("port", config.port());
        root.put("bindAddress", config.bindAddress());
        root.put("tlsMode", config.tlsMode());
        root.put("rpIdOverride", config.rpIdOverride());
        root.put("keystorePass", config.keystorePass());
        List<Object> arr = new ArrayList<>();
        for (DeviceRecord d : devices) {
            arr.add(d.toStoredMap());
        }
        root.put("devices", arr);
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.writeString(tmp, Json.pretty(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("remote_auth.json write failed: " + ex.getMessage(), ex);
        }
    }

    public synchronized RemoteConfig config() {
        return config;
    }

    public synchronized RemoteConfig updateConfig(Map<String, Object> input, int localPort) {
        boolean enabled = input.containsKey("enabled") ? Json.bool(input, "enabled", config.enabled()) : config.enabled();
        int port = input.containsKey("port") ? Json.num(input, "port", config.port()) : config.port();
        if (port < 1024 || port > 65535) {
            throw new ApiException(400, "リモートポートは 1024〜65535 の範囲で指定してください");
        }
        if (port == localPort) {
            throw new ApiException(400, "ローカル管理ポート (" + localPort + ") とは別のポートを指定してください");
        }
        String bind = input.containsKey("bindAddress") ? Json.str(input, "bindAddress", config.bindAddress()).trim() : config.bindAddress();
        if (!BIND_LAN.equals(bind) && !BIND_LOOPBACK.equals(bind)) {
            throw new ApiException(400, "バインドアドレスは 0.0.0.0 または 127.0.0.1 のみ指定できます");
        }
        String tlsMode = input.containsKey("tlsMode") ? Json.str(input, "tlsMode", config.tlsMode()).trim().toLowerCase(Locale.ROOT) : config.tlsMode();
        if (!TLS_SELF_SIGNED.equals(tlsMode) && !TLS_HTTP.equals(tlsMode)) {
            throw new ApiException(400, "TLSモードが不正です");
        }
        String rpOverride = input.containsKey("rpIdOverride") ? Json.str(input, "rpIdOverride", "").trim().toLowerCase(Locale.ROOT) : config.rpIdOverride();
        if (rpOverride.length() > 120 || rpOverride.contains("/") || rpOverride.contains(" ")) {
            throw new ApiException(400, "RP ID (ドメイン名) が不正です");
        }
        String pass = config.keystorePass();
        if (pass == null || pass.isBlank()) {
            pass = generateSecret(24);
        }
        this.config = new RemoteConfig(enabled, port, bind, tlsMode, rpOverride, pass);
        if (!enabled) {
            revokeAllSessions();
        }
        save();
        return this.config;
    }

    // ------------------------------------------------------------------ pairing codes (local-only control)

    public synchronized Map<String, Object> issuePairingCode(String hint, int ttlSec) {
        int clampedTtl = Math.max(60, Math.min(600, ttlSec <= 0 ? (int) (PAIRING_DEFAULT_TTL_MS / 1000) : ttlSec));
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(CODE_ALPHABET.charAt(rng.nextInt(CODE_ALPHABET.length())));
        }
        String norm = sb.toString();
        String display = norm.substring(0, 4) + "-" + norm.substring(4);
        long now = System.currentTimeMillis();
        String cleanHint = hint == null ? "" : hint.replaceAll("\\p{Cntrl}", "").trim();
        if (cleanHint.length() > 40) {
            cleanHint = cleanHint.substring(0, 40).trim();
        }
        this.pairing = new PairingState(norm, display, cleanHint, now, now + clampedTtl * 1000L, 0);
        return pairingPublicMap();
    }

    public synchronized void cancelPairingCode() {
        this.pairing = null;
        challenges.entrySet().removeIf(e -> "register".equals(e.getValue().kind()));
    }

    public synchronized Map<String, Object> pairingPublicMap() {
        long now = System.currentTimeMillis();
        if (pairing == null || now >= pairing.expiresAtMs()) {
            pairing = null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("active", false);
            return m;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", true);
        m.put("code", pairing.codeDisplay());
        m.put("hint", pairing.hint());
        m.put("issuedAtMs", pairing.issuedAtMs());
        m.put("expiresAtMs", pairing.expiresAtMs());
        m.put("remainingSec", Math.max(1L, (pairing.expiresAtMs() - now + 999L) / 1000L));
        m.put("attemptsLeft", Math.max(0, PAIRING_MAX_ATTEMPTS - pairing.attempts()));
        return m;
    }

    public synchronized boolean hasActivePairing() {
        long now = System.currentTimeMillis();
        if (pairing != null && now >= pairing.expiresAtMs()) {
            pairing = null;
        }
        return pairing != null;
    }

    // ------------------------------------------------------------------ local status & device management

    public synchronized Map<String, Object> localStatus(boolean remoteServerRunning, TlsCertManager tls) {
        long now = System.currentTimeMillis();
        cleanupExpired(now);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", config.enabled());
        out.put("running", remoteServerRunning);
        out.put("port", config.port());
        out.put("bindAddress", config.bindAddress());
        out.put("tlsMode", config.tlsMode());
        out.put("rpIdOverride", config.rpIdOverride());
        out.put("hasCert", tls.hasCertFiles());
        out.put("certSummary", tls.certSummary(config.keystorePass()));
        out.put("pairing", pairingPublicMap());
        out.put("dnsNames", TlsCertManager.localDnsNames());
        out.put("lanIps", TlsCertManager.localLanIps());

        List<Object> devList = new ArrayList<>();
        for (DeviceRecord d : devices) {
            boolean active = sessions.values().stream().anyMatch(s -> s.deviceId().equals(d.id()) && s.expiresAtMs() > now);
            devList.add(d.toPublicSummary(active));
        }
        out.put("devices", devList);
        out.put("activeSessions", sessions.size());
        return out;
    }

    public synchronized void removeDevice(String deviceId) {
        boolean removed = devices.removeIf(d -> d.id().equals(deviceId));
        if (!removed) {
            throw new ApiException(404, "端末が見つかりません: " + deviceId);
        }
        sessions.entrySet().removeIf(e -> e.getValue().deviceId().equals(deviceId));
        save();
    }

    public synchronized void revokeAllSessions() {
        sessions.clear();
    }

    public synchronized boolean hasDevices() {
        return !devices.isEmpty();
    }

    // ------------------------------------------------------------------ remote public info & registration

    public synchronized Map<String, Object> remotePublicInfo(String hostHeader, boolean isSecure) {
        long now = System.currentTimeMillis();
        cleanupExpired(now);
        String hostOnly = hostNameOnly(hostHeader);
        String rpId = effectiveRpId(hostOnly);
        boolean ipHost = isIpLiteral(rpId);
        boolean hasPasskey = devices.stream().anyMatch(d -> "passkey".equals(d.kind()));
        boolean hasPasscode = devices.stream().anyMatch(d -> "passcode".equals(d.kind()));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hasDevices", !devices.isEmpty());
        m.put("hasPasskeyDevices", hasPasskey);
        m.put("hasPasscodeDevices", hasPasscode);
        m.put("pairingOpen", hasActivePairing());
        m.put("isSecure", isSecure);
        m.put("hostIsIp", ipHost);
        m.put("webAuthnSupported", isSecure && !ipHost && !rpId.isBlank());
        m.put("rpId", rpId);
        m.put("dnsHint", bestMdnsHost());
        m.put("port", config.port());
        m.put("tlsMode", config.tlsMode());
        return m;
    }

    public synchronized Map<String, Object> verifyPairingPreview(String ip, String rawCode) {
        checkRateLimit(ip);
        verifyPairingCodeLocked(ip, rawCode);
        return Map.of("ok", true, "hint", pairing != null ? pairing.hint() : "");
    }

    public synchronized Map<String, Object> beginPasskeyRegistration(String ip, String rawCode, String deviceName, String hostHeader, String origin, boolean isSecure) {
        checkRateLimit(ip);
        verifyPairingCodeLocked(ip, rawCode);
        String cleanName = sanitizeDeviceName(deviceName);
        if (!isSecure) {
            throw new ApiException(400, "パスキー登録には HTTPS 接続が必要です。代替パスコード登録をご利用ください");
        }
        String rpId = effectiveRpId(hostNameOnly(hostHeader));
        if (rpId.isBlank() || isIpLiteral(rpId)) {
            throw new ApiException(400, "IPアドレス接続ではパスキー登録が利用できません (" + bestMdnsHost() + " 等のホスト名でアクセスするか、代替パスコードで登録してください)");
        }

        String challenge = randomB64Url(32);
        String userId = randomB64Url(16);
        long now = System.currentTimeMillis();
        challenges.put(challenge, new PendingChallenge(challenge, "register", rpId, origin, cleanName, now + CHALLENGE_TTL_MS));

        List<Object> exclude = new ArrayList<>();
        for (DeviceRecord d : devices) {
            if ("passkey".equals(d.kind()) && rpId.equals(d.rpId()) && !d.credentialId().isBlank()) {
                exclude.add(Map.of("type", "public-key", "id", d.credentialId()));
            }
        }

        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("rp", Map.of("id", rpId, "name", ManagerConfig.DEFAULT_APP_TITLE));
        opts.put("user", Map.of("id", userId, "name", cleanName, "displayName", cleanName));
        opts.put("challenge", challenge);
        opts.put("pubKeyCredParams", List.of(
                Map.of("type", "public-key", "alg", WebAuthnVerifier.ALG_ES256),
                Map.of("type", "public-key", "alg", WebAuthnVerifier.ALG_RS256)));
        opts.put("timeout", 120000);
        opts.put("attestation", "none");
        opts.put("authenticatorSelection", Map.of("residentKey", "preferred", "userVerification", "preferred"));
        opts.put("excludeCredentials", exclude);
        return opts;
    }

    public synchronized SessionInfo finishPasskeyRegistration(String ip, String rawCode, Map<String, Object> body) {
        checkRateLimit(ip);
        verifyPairingCodeLocked(ip, rawCode);
        String challenge = Json.str(body, "challenge", "").trim();
        PendingChallenge pc = challenges.remove(challenge);
        long now = System.currentTimeMillis();
        if (pc == null || !"register".equals(pc.kind()) || now >= pc.expiresAtMs()) {
            recordFailure(ip);
            throw new ApiException(400, "登録チャレンジが無効または期限切れです。もう一度やり直してください");
        }
        String clientData = Json.str(body, "clientDataJSON", "");
        String attestation = Json.str(body, "attestationObject", "");
        WebAuthnVerifier.VerifiedRegistration vr;
        try {
            vr = WebAuthnVerifier.verifyRegistration(pc.challengeB64(), pc.origin(), pc.rpId(), clientData, attestation);
        } catch (IllegalArgumentException ex) {
            recordFailure(ip);
            throw new ApiException(400, ex.getMessage());
        }
        for (DeviceRecord existing : devices) {
            if ("passkey".equals(existing.kind()) && existing.credentialId().equals(vr.credentialIdB64())) {
                throw new ApiException(409, "このパスキーは既に登録されています");
            }
        }
        String id = nextDeviceId();
        DeviceRecord rec = new DeviceRecord(
                id, pc.deviceName(), "passkey", pc.rpId(),
                vr.credentialIdB64(), vr.publicKeyB64(), vr.alg(), vr.signCount(),
                "", "", now, now, ip);
        devices.add(rec);
        this.pairing = null;
        clearFailures(ip);
        save();
        return createSessionLocked(rec, ip);
    }

    public synchronized SessionInfo registerPasscodeDevice(String ip, String rawCode, String deviceName, String passcode) {
        checkRateLimit(ip);
        verifyPairingCodeLocked(ip, rawCode);
        String cleanName = sanitizeDeviceName(deviceName);
        validatePasscodeStrength(passcode);
        for (DeviceRecord existing : devices) {
            if ("passcode".equals(existing.kind()) && existing.name().equalsIgnoreCase(cleanName)) {
                throw new ApiException(409, "同じ端末名が既に登録されています: " + cleanName);
            }
        }
        byte[] salt = new byte[16];
        rng.nextBytes(salt);
        String saltB64 = Base64.getEncoder().encodeToString(salt);
        String hashB64 = Base64.getEncoder().encodeToString(pbkdf2(passcode, salt));
        long now = System.currentTimeMillis();
        String id = nextDeviceId();
        DeviceRecord rec = new DeviceRecord(
                id, cleanName, "passcode", "",
                "", "", 0, 0L,
                saltB64, hashB64, now, now, ip);
        devices.add(rec);
        this.pairing = null;
        clearFailures(ip);
        save();
        return createSessionLocked(rec, ip);
    }

    // ------------------------------------------------------------------ remote login

    public synchronized Map<String, Object> beginPasskeyLogin(String ip, String hostHeader, String origin, boolean isSecure) {
        checkRateLimit(ip);
        if (!isSecure) {
            throw new ApiException(400, "パスキー認証には HTTPS 接続が必要です");
        }
        String rpId = effectiveRpId(hostNameOnly(hostHeader));
        if (rpId.isBlank() || isIpLiteral(rpId)) {
            throw new ApiException(400, "IPアドレス接続ではパスキー認証が利用できません");
        }
        List<Object> allow = new ArrayList<>();
        for (DeviceRecord d : devices) {
            if ("passkey".equals(d.kind()) && rpId.equals(d.rpId()) && !d.credentialId().isBlank()) {
                allow.add(Map.of("type", "public-key", "id", d.credentialId()));
            }
        }
        if (allow.isEmpty()) {
            throw new ApiException(404, "このホスト (" + rpId + ") に登録されたパスキー端末がありません");
        }
        String challenge = randomB64Url(32);
        long now = System.currentTimeMillis();
        challenges.put(challenge, new PendingChallenge(challenge, "login", rpId, origin, "", now + CHALLENGE_TTL_MS));

        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("challenge", challenge);
        opts.put("rpId", rpId);
        opts.put("timeout", 120000);
        opts.put("userVerification", "preferred");
        opts.put("allowCredentials", allow);
        return opts;
    }

    public synchronized SessionInfo finishPasskeyLogin(String ip, Map<String, Object> body) {
        checkRateLimit(ip);
        String challenge = Json.str(body, "challenge", "").trim();
        PendingChallenge pc = challenges.remove(challenge);
        long now = System.currentTimeMillis();
        if (pc == null || !"login".equals(pc.kind()) || now >= pc.expiresAtMs()) {
            recordFailure(ip);
            throw new ApiException(401, "認証チャレンジが無効または期限切れです");
        }
        String credId = Json.str(body, "credentialId", "").trim();
        int idx = -1;
        DeviceRecord found = null;
        for (int i = 0; i < devices.size(); i++) {
            DeviceRecord d = devices.get(i);
            if ("passkey".equals(d.kind()) && d.credentialId().equals(credId) && pc.rpId().equals(d.rpId())) {
                found = d;
                idx = i;
                break;
            }
        }
        if (found == null) {
            recordFailure(ip);
            throw new ApiException(401, "登録されていないパスキーです");
        }
        String clientData = Json.str(body, "clientDataJSON", "");
        String authData = Json.str(body, "authenticatorData", "");
        String signature = Json.str(body, "signature", "");
        long nextCount;
        try {
            nextCount = WebAuthnVerifier.verifyAssertion(
                    pc.challengeB64(), pc.origin(), pc.rpId(),
                    found.publicKeyB64(), found.alg(), found.signCount(),
                    clientData, authData, signature);
        } catch (IllegalArgumentException ex) {
            recordFailure(ip);
            throw new ApiException(401, ex.getMessage());
        }
        DeviceRecord updated = found.withSignCount(nextCount, now, ip);
        devices.set(idx, updated);
        clearFailures(ip);
        save();
        return createSessionLocked(updated, ip);
    }

    public synchronized SessionInfo loginWithPasscode(String ip, String deviceName, String passcode) {
        checkRateLimit(ip);
        String cleanName = deviceName == null ? "" : deviceName.trim();
        String cleanPass = passcode == null ? "" : passcode;
        if (cleanName.isEmpty() || cleanPass.isEmpty()) {
            recordFailure(ip);
            throw new ApiException(401, "端末名とパスコードを入力してください");
        }
        int idx = -1;
        DeviceRecord found = null;
        for (int i = 0; i < devices.size(); i++) {
            DeviceRecord d = devices.get(i);
            if ("passcode".equals(d.kind())
                    && (d.id().equals(cleanName) || d.name().equalsIgnoreCase(cleanName))) {
                found = d;
                idx = i;
                break;
            }
        }
        if (found == null) {
            // Equalize timing even when device does not exist
            pbkdf2(cleanPass, new byte[16]);
            recordFailure(ip);
            throw new ApiException(401, "端末名またはパスコードが正しくありません");
        }
        byte[] salt = Base64.getDecoder().decode(found.passcodeSalt());
        byte[] expected = Base64.getDecoder().decode(found.passcodeHash());
        byte[] actual = pbkdf2(cleanPass, salt);
        if (!MessageDigest.isEqual(expected, actual)) {
            recordFailure(ip);
            throw new ApiException(401, "端末名またはパスコードが正しくありません");
        }
        long now = System.currentTimeMillis();
        DeviceRecord updated = found.withUsed(now, ip);
        devices.set(idx, updated);
        clearFailures(ip);
        save();
        return createSessionLocked(updated, ip);
    }

    // ------------------------------------------------------------------ sessions

    public synchronized SessionInfo validateSession(String sid) {
        if (sid == null || sid.isBlank()) {
            return null;
        }
        SessionInfo s = sessions.get(sid);
        if (s == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now >= s.expiresAtMs() || now - s.createdAtMs() >= SESSION_MAX_AGE_MS) {
            sessions.remove(sid);
            return null;
        }
        boolean deviceExists = devices.stream().anyMatch(d -> d.id().equals(s.deviceId()));
        if (!deviceExists) {
            sessions.remove(sid);
            return null;
        }
        long nextExp = Math.min(s.createdAtMs() + SESSION_MAX_AGE_MS, now + SESSION_IDLE_MS);
        SessionInfo refreshed = new SessionInfo(s.sid(), s.deviceId(), s.deviceName(), s.kind(), s.ip(),
                s.createdAtMs(), now, nextExp);
        sessions.put(sid, refreshed);
        return refreshed;
    }

    public void logoutSession(String sid) {
        if (sid != null && !sid.isBlank()) {
            sessions.remove(sid);
        }
    }

    private SessionInfo createSessionLocked(DeviceRecord dev, String ip) {
        long now = System.currentTimeMillis();
        String sid = randomB64Url(32);
        SessionInfo info = new SessionInfo(sid, dev.id(), dev.name(), dev.kind(), ip,
                now, now, now + SESSION_IDLE_MS);
        sessions.put(sid, info);
        return info;
    }

    // ------------------------------------------------------------------ pairing & rate-limit helpers

    private void verifyPairingCodeLocked(String ip, String rawCode) {
        long now = System.currentTimeMillis();
        if (pairing == null || now >= pairing.expiresAtMs()) {
            pairing = null;
            recordFailure(ip);
            throw new ApiException(403, "現地PCで有効な登録コードが発行されていません (または期限切れです)");
        }
        String norm = normalizeCode(rawCode);
        boolean ok = norm.length() == pairing.codeNorm().length()
                && MessageDigest.isEqual(
                        norm.getBytes(StandardCharsets.UTF_8),
                        pairing.codeNorm().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            int nextAttempts = pairing.attempts() + 1;
            recordFailure(ip);
            if (nextAttempts >= PAIRING_MAX_ATTEMPTS) {
                pairing = null;
                throw new ApiException(403, "登録コードの誤入力が上限に達したためコードを破棄しました。現地PCで再発行してください");
            }
            pairing = new PairingState(pairing.codeNorm(), pairing.codeDisplay(), pairing.hint(),
                    pairing.issuedAtMs(), pairing.expiresAtMs(), nextAttempts);
            throw new ApiException(403, "登録コードが正しくありません (残り " + (PAIRING_MAX_ATTEMPTS - nextAttempts) + " 回)");
        }
    }

    private static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[\\s\\-]+", "").toUpperCase(Locale.ROOT);
    }

    private void checkRateLimit(String ip) {
        long now = System.currentTimeMillis();
        RateEntry re = rateLimits.get(ip);
        if (re != null && now < re.lockedUntilMs) {
            long wait = Math.max(1L, (re.lockedUntilMs - now + 999L) / 1000L);
            throw new ApiException(429, "失敗回数が多いため一時制限中です (" + wait + "秒後に再試行してください)");
        }
    }

    private void recordFailure(String ip) {
        long now = System.currentTimeMillis();
        RateEntry re = rateLimits.computeIfAbsent(ip, k -> new RateEntry());
        if (now - re.windowStartMs > RATE_WINDOW_MS) {
            re.windowStartMs = now;
            re.fails = 0;
        }
        re.fails++;
        if (re.fails >= RATE_MAX_FAILS) {
            re.lockedUntilMs = now + RATE_LOCK_MS;
            re.fails = 0;
        }
    }

    private void clearFailures(String ip) {
        rateLimits.remove(ip);
    }

    private void cleanupExpired(long now) {
        if (pairing != null && now >= pairing.expiresAtMs()) {
            pairing = null;
        }
        challenges.entrySet().removeIf(e -> now >= e.getValue().expiresAtMs());
        for (Iterator<Map.Entry<String, SessionInfo>> it = sessions.entrySet().iterator(); it.hasNext(); ) {
            SessionInfo s = it.next().getValue();
            if (now >= s.expiresAtMs() || now - s.createdAtMs() >= SESSION_MAX_AGE_MS) {
                it.remove();
            }
        }
    }

    // ------------------------------------------------------------------ utilities

    private String effectiveRpId(String hostOnly) {
        if (!config.rpIdOverride().isBlank()) {
            return config.rpIdOverride();
        }
        return hostOnly;
    }

    public static String hostNameOnly(String hostHeader) {
        if (hostHeader == null) {
            return "";
        }
        String h = hostHeader.trim();
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            return close > 0 ? h.substring(1, close).toLowerCase(Locale.ROOT) : h.toLowerCase(Locale.ROOT);
        }
        int colon = h.indexOf(':');
        return (colon >= 0 ? h.substring(0, colon) : h).toLowerCase(Locale.ROOT);
    }

    public static boolean isIpLiteral(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        return IPV4.matcher(host).matches() || host.contains(":");
    }

    private static String bestMdnsHost() {
        for (String d : TlsCertManager.localDnsNames()) {
            if (d.endsWith(".local")) {
                return d;
            }
        }
        return "localhost";
    }

    private static String sanitizeDeviceName(String raw) {
        String s = raw == null ? "" : raw.replaceAll("\\p{Cntrl}", "").trim();
        if (s.isEmpty()) {
            throw new ApiException(400, "端末名を入力してください");
        }
        if (s.length() > 40) {
            s = s.substring(0, 40).trim();
        }
        return s;
    }

    private static void validatePasscodeStrength(String passcode) {
        if (passcode == null || passcode.length() < 8 || passcode.length() > 128) {
            throw new ApiException(400, "パスコードは 8〜128 文字で設定してください");
        }
        for (int i = 0; i < passcode.length(); i++) {
            if (Character.isISOControl(passcode.charAt(i))) {
                throw new ApiException(400, "パスコードに制御文字は使用できません");
            }
        }
    }

    private String nextDeviceId() {
        for (int n = 1; n < 10000; n++) {
            String cand = "dev-" + n;
            boolean used = false;
            for (DeviceRecord d : devices) {
                if (d.id().equals(cand)) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                return cand;
            }
        }
        return "dev-" + System.currentTimeMillis();
    }

    private String randomB64Url(int byteLen) {
        byte[] b = new byte[byteLen];
        rng.nextBytes(b);
        return WebAuthnVerifier.b64UrlEncode(b);
    }

    private String generateSecret(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(CODE_ALPHABET.charAt(rng.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private static byte[] pbkdf2(String password, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, 256);
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2 failed", ex);
        }
    }

    private static long longVal(Object v, long def) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }
}
