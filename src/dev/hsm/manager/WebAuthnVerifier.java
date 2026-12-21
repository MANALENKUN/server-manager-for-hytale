package dev.hsm.manager;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/** Zero-dependency W3C WebAuthn registration & assertion cryptographic verifier (ES256 / RS256). */
public final class WebAuthnVerifier {
    public static final int ALG_ES256 = -7;
    public static final int ALG_RS256 = -257;

    public record VerifiedRegistration(String credentialIdB64, String publicKeyB64, int alg, long signCount) { }

    private WebAuthnVerifier() {
    }

    public static String b64UrlEncode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static byte[] b64UrlDecode(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Base64URL データが空です");
        }
        return Base64.getUrlDecoder().decode(text.trim());
    }

    public static VerifiedRegistration verifyRegistration(
            String expectedChallengeB64,
            String expectedOrigin,
            String rpId,
            String clientDataJsonB64,
            String attestationObjectB64) {
        byte[] clientDataBytes = b64UrlDecode(clientDataJsonB64);
        verifyClientData(clientDataBytes, "webauthn.create", expectedChallengeB64, expectedOrigin);

        byte[] attBytes = b64UrlDecode(attestationObjectB64);
        Object rawAtt = Cbor.decode(attBytes);
        if (!(rawAtt instanceof Map<?, ?> attMap)) {
            throw new IllegalArgumentException("attestationObject がマップ形式ではありません");
        }
        Object authDataObj = attMap.get("authData");
        if (!(authDataObj instanceof byte[] authData)) {
            throw new IllegalArgumentException("authData が欠落しています");
        }
        if (authData.length < 55) {
            throw new IllegalArgumentException("authData の長さが不足しています");
        }

        verifyRpIdHash(authData, rpId);
        int flags = authData[32] & 0xFF;
        if ((flags & 0x01) == 0) {
            throw new IllegalArgumentException("ユーザー存在確認 (UP) フラグが無効です");
        }
        if ((flags & 0x40) == 0) {
            throw new IllegalArgumentException("クレデンシャルデータ (AT) フラグがありません");
        }

        long signCount = uint32(authData, 33);
        int credIdLen = ((authData[53] & 0xFF) << 8) | (authData[54] & 0xFF);
        if (credIdLen <= 0 || 55 + credIdLen >= authData.length) {
            throw new IllegalArgumentException("credentialId 長が不正です");
        }
        byte[] credId = Arrays.copyOfRange(authData, 55, 55 + credIdLen);

        Cbor.Decoded keyDecoded = Cbor.decodeAt(authData, 55 + credIdLen);
        if (!(keyDecoded.value() instanceof Map<?, ?> coseKey)) {
            throw new IllegalArgumentException("COSE 公開鍵がマップ形式ではありません");
        }

        int kty = intKey(coseKey, 1L, 0);
        int alg = intKey(coseKey, 3L, 0);
        PublicKey pubKey = extractPublicKey(coseKey, kty, alg);
        String pubB64 = Base64.getEncoder().encodeToString(pubKey.getEncoded());
        return new VerifiedRegistration(b64UrlEncode(credId), pubB64, alg, signCount);
    }

    public static long verifyAssertion(
            String expectedChallengeB64,
            String expectedOrigin,
            String rpId,
            String publicKeyB64,
            int alg,
            long prevSignCount,
            String clientDataJsonB64,
            String authenticatorDataB64,
            String signatureB64) {
        byte[] clientDataBytes = b64UrlDecode(clientDataJsonB64);
        verifyClientData(clientDataBytes, "webauthn.get", expectedChallengeB64, expectedOrigin);

        byte[] authData = b64UrlDecode(authenticatorDataB64);
        if (authData.length < 37) {
            throw new IllegalArgumentException("authenticatorData の長さが不足しています");
        }
        verifyRpIdHash(authData, rpId);
        int flags = authData[32] & 0xFF;
        if ((flags & 0x01) == 0) {
            throw new IllegalArgumentException("ユーザー存在確認 (UP) フラグが無効です");
        }

        long newSignCount = uint32(authData, 33);
        if (prevSignCount > 0 && newSignCount > 0 && newSignCount <= prevSignCount) {
            throw new IllegalArgumentException("署名カウンタの不整合を検出しました (クローン疑い)");
        }

        byte[] clientHash = sha256(clientDataBytes);
        byte[] signed = new byte[authData.length + clientHash.length];
        System.arraycopy(authData, 0, signed, 0, authData.length);
        System.arraycopy(clientHash, 0, signed, authData.length, clientHash.length);

        byte[] sigBytes = b64UrlDecode(signatureB64);
        byte[] spkiBytes = Base64.getDecoder().decode(publicKeyB64);
        try {
            boolean ok;
            if (alg == ALG_ES256) {
                PublicKey pk = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spkiBytes));
                Signature sig = Signature.getInstance("SHA256withECDSA");
                sig.initVerify(pk);
                sig.update(signed);
                ok = sig.verify(sigBytes);
            } else if (alg == ALG_RS256) {
                PublicKey pk = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(spkiBytes));
                Signature sig = Signature.getInstance("SHA256withRSA");
                sig.initVerify(pk);
                sig.update(signed);
                ok = sig.verify(sigBytes);
            } else {
                throw new IllegalArgumentException("未対応の署名アルゴリズムです: " + alg);
            }
            if (!ok) {
                throw new IllegalArgumentException("パスキー署名の検証に失敗しました");
            }
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("パスキー署名検証エラー: " + ex.getMessage(), ex);
        }
        return newSignCount;
    }

    private static void verifyClientData(byte[] clientDataBytes, String expectedType, String expectedChallengeB64, String expectedOrigin) {
        Map<String, Object> cd = Json.obj(Json.parse(new String(clientDataBytes, StandardCharsets.UTF_8)));
        String type = Json.str(cd, "type", "");
        if (!expectedType.equals(type)) {
            throw new IllegalArgumentException("WebAuthn 種別が一致しません: " + type);
        }
        String challenge = Json.str(cd, "challenge", "");
        if (!MessageDigest.isEqual(
                challenge.getBytes(StandardCharsets.UTF_8),
                expectedChallengeB64.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("チャレンジが一致しません (期限切れまたは再送)");
        }
        String origin = Json.str(cd, "origin", "");
        if (!originMatches(origin, expectedOrigin)) {
            throw new IllegalArgumentException("オリジンが一致しません: " + origin);
        }
    }

    private static boolean originMatches(String actual, String expected) {
        if (actual == null || expected == null) {
            return false;
        }
        if (actual.equalsIgnoreCase(expected)) {
            return true;
        }
        // Normalize default HTTPS/HTTP ports when comparing
        return normalizeOrigin(actual).equalsIgnoreCase(normalizeOrigin(expected));
    }

    private static String normalizeOrigin(String o) {
        String s = o.trim();
        if (s.startsWith("https://") && s.endsWith(":443")) {
            return s.substring(0, s.length() - 4);
        }
        if (s.startsWith("http://") && s.endsWith(":80")) {
            return s.substring(0, s.length() - 3);
        }
        return s;
    }

    private static void verifyRpIdHash(byte[] authData, String rpId) {
        byte[] expectedHash = sha256(rpId.getBytes(StandardCharsets.UTF_8));
        byte[] actualHash = Arrays.copyOfRange(authData, 0, 32);
        if (!MessageDigest.isEqual(expectedHash, actualHash)) {
            throw new IllegalArgumentException("RP ID ハッシュが一致しません (" + rpId + ")");
        }
    }

    private static PublicKey extractPublicKey(Map<?, ?> coseKey, int kty, int alg) {
        try {
            if (kty == 2 && alg == ALG_ES256) {
                int crv = intKey(coseKey, -1L, 0);
                if (crv != 1) {
                    throw new IllegalArgumentException("未対応の楕円曲線です (crv=" + crv + ")");
                }
                byte[] xBytes = bytesKey(coseKey, -2L);
                byte[] yBytes = bytesKey(coseKey, -3L);
                AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
                params.init(new ECGenParameterSpec("secp256r1"));
                ECParameterSpec ecSpec = params.getParameterSpec(ECParameterSpec.class);
                ECPoint point = new ECPoint(new BigInteger(1, xBytes), new BigInteger(1, yBytes));
                return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, ecSpec));
            }
            if (kty == 3 && alg == ALG_RS256) {
                byte[] nBytes = bytesKey(coseKey, -1L);
                byte[] eBytes = bytesKey(coseKey, -2L);
                RSAPublicKeySpec rsaSpec = new RSAPublicKeySpec(new BigInteger(1, nBytes), new BigInteger(1, eBytes));
                return KeyFactory.getInstance("RSA").generatePublic(rsaSpec);
            }
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("公開鍵の変換に失敗: " + ex.getMessage(), ex);
        }
        throw new IllegalArgumentException("未対応の公開鍵形式です (kty=" + kty + ", alg=" + alg + ")");
    }

    private static int intKey(Map<?, ?> m, long key, int def) {
        Object v = m.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        return def;
    }

    private static byte[] bytesKey(Map<?, ?> m, long key) {
        Object v = m.get(key);
        if (v instanceof byte[] b) {
            return b;
        }
        throw new IllegalArgumentException("COSE 鍵フィールドが欠落しています: " + key);
    }

    private static long uint32(byte[] buf, int off) {
        return ((long) (buf[off] & 0xFF) << 24)
                | ((long) (buf[off + 1] & 0xFF) << 16)
                | ((long) (buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    public static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
