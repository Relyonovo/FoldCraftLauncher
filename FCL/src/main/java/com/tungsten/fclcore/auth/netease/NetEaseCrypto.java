package com.tungsten.fclcore.auth.netease;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.zip.CRC32;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** NetEase X19 login, request-signing and Yggdrasil authentication primitives. */
public final class NetEaseCrypto {

    public static final String CHANNEL = "netease";
    public static final String DEFAULT_CRC_SALT = "2AFA3B6116260DE4300577E013EAC757";
    /**
     * Known launcher CRC salts. NetEase rotates this value with launcher updates, so the current
     * value is fetched at runtime; these entries are only fallbacks when the salt endpoint is
     * unavailable. The newest observed value comes first.
     */
    public static final String[] CRC_SALT_CANDIDATES = {
            "974AF03F5C8F8F97D5E56FD90314076D",
            "694063DD76E4A3281CE17DA66100C014",
            "E77652A5A6FE19810998B02347F2D805",
            "54BB806A61CC561CDC3596E917E0032E",
            "2AFA3B6116260DE4300577E013EAC757",
            "22AC4B0143EFFC80F2905B267D4D84D3",
            "18A43EEE9CA5A69277FCA28B984B8427",
            "EFD76BB364D9C8BD90767B6F51F574F3",
            "85CFCD08EEF5623718341B35BAA06813",
            "6682E0F553668A406E16A99B6D76E283"
    };

    private static final String TOKEN_SALT = "0eGsBkhl";
    private static final String[] HTTP_KEYS = (
            "MK6mipwmOUedplb6,OtEylfId6dyhrfdn,VNbhn5mvUaQaeOo9,bIEoQGQYjKd02U0J,"
                    + "fuaJrPwaH2cfXXLP,LEkdyiroouKQ4XN1,jM1h27H4UROu427W,DhReQada7gZybTDk,"
                    + "ZGXfpSTYUvcdKqdY,AZwKf7MWZrJpGR5W,amuvbcHw38TcSyPU,SI4QotspbjhyFdT0,"
                    + "VP4dhjKnDGlSJtbB,UXDZx4KhZywQ2tcn,NIK73ZNvNqzva4kd,WeiW7qU766Q1YQZI"
    ).split(",");

    private static final byte[] TOKEN_KEY = hex("AC249C69C72CB3B44EC0CC6C543A8195");
    private static final byte[] CHACHA_NONCE = "163 NetEase\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MC_VERSION_SALT = hex("01000480D23EF71101");
    private static final byte[] TCP_SALT = hex("2F84AEA399212926DABF95A3ABAF37E0");
    private static final byte[] SKIP32_KEY = "SaintSteve".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final RSAPublicKey AUTH_SERVER_PUBLIC_KEY = loadPublicKey(
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA4HJFrYdVTeoSvH6qsnJElfXuf7FnxxFQdz3gRCs66LDr"
                    + "ZfaoGoWt2e/aGIOv8uGHliBWnZP42Ike9Qf5aiYVtQ4mlj2bXZjifHG35LlS1Bq6yCA6k1WevWcrGWOuLzny3j"
                    + "o8Wbdi0lIFMTT2hN98sF2k4YcvyE9zhqxfRNFGVI5kLyxm9CeTKAXGBU5mw3yQWJ8cPRR4866jpGGOhBWlJdil"
                    + "Wt2NES9bid8SbhTT55wqumnVO5J5/DaMyTgKIQngH7NyZQljAhdK5I23dzpGop322n2eQ+mTNLuquwU453o1cby"
                    + "QobgC6vh5/F1QT2INBR2qYCnRzzJ6hrhE5kIMZwIDAQAB");
    private static final RSAPrivateKey CLIENT_SIGNING_PRIVATE_KEY = loadPrivateKey(
            "MIIEvAIBADANBgkqhkiG9w0BAQEFAASCBKYwggSiAgEAAoIBAQDobJGIddxcs08xzTIVFanc4/84J1DbxiW7wLok"
                    + "Irap3txzyyMXj+AcDa8jLopLJkMg9rZLzL50Dwp+hmTTgiIcjkM1DVREsRBltzqjVNyiYPL2VGHLn+/eEivjhLN"
                    + "WUMcWrlAoJ5JJBi22oGPLlKDVJpg33JPI5nPZpwufdB0ecn2V0CAeeGyswQyAaqIjoiYOoP3HipjEYGQHp1RsA"
                    + "Df4ozGRgv+2HGiSOyhlv00ixnF0nRUTzVh18ka0N3LdLMpAN/YAPkO8tmoWp0asyU3X+nyZFd29povvrRy4rL1l"
                    + "Ymo8jdpfpSL+Yk+9+RybjBAhXRx6uDoBxaa2kwE4fyrrAgMBAAECggEAWT42szruHfoLkofDjyz+R/6TZLBT78"
                    + "8pdeoOjwl1McyMwTlihA2Oc7cdZFjeaPSMGgAhBwHarx2HXgWkeUIibuyBCcHQdX+3WBb+wPA4t3CaWdMUqecD"
                    + "ZzV6/KVbZu0lRKQxyvlGxhtFOjZjmyu6hZ2IHQrpA97Y5N2rLNKcy69W+QYJZappmBfbVgWM0NRmgmpg6siQ0C"
                    + "m6Ryil3SBAPBVv+EUPiD9jdXbtVq7VwN4YmwUGScp2Fib1oUnqEAja1hfihVnRFQ246nKXhIc/YVrNmwBrxAVw"
                    + "aaPFRka6XjKkSF0WVbpqQLXhbY1fS8FoXGpVhiF6o4rTQJbpQxhQgQKBgQD7XysfPNt9G63gTrkZvjvEk5LKsRG"
                    + "42MAYEkuzxEal9E/AQv0jJrk0f1WO09hCcYQeaOQXhM9mezNQv5jXEnmepXqM3NTw1Di5yh3uvjSXQjdUt+7haNw"
                    + "+QjggBqZxyQZjtadYairSzfmWe7OwJIkCmdgaJKxm4qMExk9kUgApGwKBgQDstBdJHU/KEBqVpsIlu185vFFuaAv"
                    + "xiHjXHqGwytJMQ/5aVqaphIiQCAxaEogPSzPSm28UHVQiZeFO059EKOpSJscW4pV95Dr5BAbHuYecacqnZKbQqb"
                    + "69//Cfpne9tGYXlmP6QnYfPoc4wYfTfPyU2x3KtDhVxtEDutpSNU1ycQKBgBabWn92s66uvJZ9vfvotetZ8ku0X"
                    + "QmoxK3lh1Vlg40NSdbar3Vn2CQ2h3VO7BYdq2oouMq8sQJgdh7+/DnreXChJUJh4ey+yVM8MDD2fjhURjGiUSO"
                    + "IkLYwsmd+8Z0uHRr+jUxQUAWhbJ7yBRkEUCYhu+OuBKtEGrElPKKjFUydAoGAQLj9pQBe0OGWY1U1wRt67k6P9a"
                    + "B9o42tfSTjEXRkDHaLFiibab7TmI6a0gY/Le9iPDREKzvZxY4WDXfQFNMbP1tbFObf+Yxuk6iGMhaI/jvvLdZXx"
                    + "rajcVCKex0JoNWzFMAKlmOV6PUwBFTmzu1eI1XGz6Z3wPycKmjtSY1JoAECgYBBOfaUDMaG1xLzv+q1jPPs2U4l"
                    + "XPK2BXFE5RaliUGC+LIQREXPishII2LYFW3gtXj5QWfIGq6x0d6ca6Bja2vYRDDe5tlT/2VbZahiHpb2PYL/2Wge"
                    + "oHl7sT9Bb/nsKyo85Sv+doop6huy4+aeTiQHgrGR9JYMVBSIx6P8Tt5phA==");

    private NetEaseCrypto() {
    }

    /** The X19 request signature carried by the user-id/user-token headers. */
    public static String[] dynamicTokenHeaders(String path, String body, String userId, String token) {
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String digest = md5Hex(md5Hex(token) + body + TOKEN_SALT + path);
        StringBuilder bits = new StringBuilder(256);
        for (char c : digest.toCharArray()) {
            for (int bit = 7; bit >= 0; bit--) {
                bits.append(((c >> bit) & 1) == 0 ? '0' : '1');
            }
        }
        String rotated = bits.substring(6) + bits.substring(0, 6);
        byte[] tokenBytes = digest.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < tokenBytes.length; i++) {
            int mask = 0;
            for (int j = 0; j < 8; j++) {
                if (rotated.charAt(i * 8 + 7 - j) == '1') {
                    mask |= 1 << j;
                }
            }
            tokenBytes[i] ^= (byte) mask;
        }
        String sign = Base64.getEncoder().encodeToString(Arrays.copyOf(tokenBytes, 12)) + "1";
        sign = sign.replace('+', 'm').replace('/', 'o');
        return new String[] {userId, sign};
    }

    /** AES payload used by /authentication-otp. */
    public static byte[] httpEncrypt(byte[] body) {
        int length = ((body.length + 16 + 15) / 16) * 16;
        byte[] padded = new byte[length];
        System.arraycopy(body, 0, padded, 0, body.length);
        byte[] trailer = randomAscii(16).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(trailer, 0, padded, body.length, trailer.length);
        byte[] iv = randomAscii(16).getBytes(StandardCharsets.US_ASCII);
        int keyIndex = RANDOM.nextInt(HTTP_KEYS.length);
        byte selector = (byte) ((keyIndex << 4) | 2);
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(HTTP_KEYS[keyIndex].getBytes(StandardCharsets.US_ASCII), "AES"),
                    new IvParameterSpec(iv));
            byte[] encrypted = cipher.doFinal(padded);
            byte[] result = new byte[16 + encrypted.length + 1];
            System.arraycopy(iv, 0, result, 0, 16);
            System.arraycopy(encrypted, 0, result, 16, encrypted.length);
            result[result.length - 1] = selector;
            return result;
        } catch (Exception e) {
            throw new IllegalStateException("Unable to encrypt NetEase payload", e);
        }
    }

    public static byte[] httpDecrypt(byte[] body) {
        if (body.length < 18) {
            throw new IllegalArgumentException("Invalid encrypted NetEase response");
        }
        byte selector = body[body.length - 1];
        int keyIndex = (selector >>> 4) & 0x0F;
        byte[] iv = Arrays.copyOfRange(body, 0, 16);
        byte[] encrypted = Arrays.copyOfRange(body, 16, body.length - 1);
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(HTTP_KEYS[keyIndex].getBytes(StandardCharsets.US_ASCII), "AES"),
                    new IvParameterSpec(iv));
            byte[] decrypted = cipher.doFinal(encrypted);
            int nonZero = 0;
            int end = decrypted.length - 1;
            while (end >= 0 && nonZero < 16) {
                if (decrypted[end] != 0) {
                    nonZero++;
                }
                end--;
            }
            if (nonZero != 16) {
                throw new IllegalArgumentException("Invalid NetEase response trailer");
            }
            return Arrays.copyOf(decrypted, end + 1);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to decrypt NetEase response", e);
        }
    }

    /** AES-128/ECB/PKCS#5 with a hex key, used by MPay's e-mail login parameters. */
    public static String aesEcbPkcs5Hex(String plaintext, String keyHex) {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(hex(keyHex), "AES"));
            return hex(cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8))).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to encrypt MPay parameters", e);
        }
    }

    public static String md5Hex(String value) {
        return md5Hex(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String md5Hex(byte[] value) {
        try {
            return hex(MessageDigest.getInstance("MD5").digest(value)).toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Minecraft's serverId hash, including the signed hexadecimal form of BigInteger.toString(16). */
    public static String minecraftServerHash(String serverId, byte[] secretKey, byte[] publicKey) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(serverId.getBytes(StandardCharsets.ISO_8859_1));
            out.write(secretKey);
            out.write(publicKey);
            String result = new BigInteger(MessageDigest.getInstance("SHA-1").digest(out.toByteArray())).toString(16);
            return "0".equals(result) ? "" : result;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Builds the first packet sent to a NetEase auth server. */
    public static byte[] authHandshake(int userId, String userToken, byte[] context, String gameVersion,
                                       String launcherVersion, String crcSalt) {
        return authHandshake(userId, userToken, context, gameVersion, launcherVersion, crcSalt, true);
    }

    /**
     * Same handshake with an optional plain auth id. Some accounts are looked up by the raw user
     * id instead of the Skip32-encrypted id; the reference client tries the plain form as a
     * fallback when the encrypted id is rejected.
     */
    public static byte[] authHandshake(int userId, String userToken, byte[] context, String gameVersion,
                                       String launcherVersion, String crcSalt, boolean skip32) {
        if (context.length != 272) {
            throw new IllegalArgumentException("Invalid NetEase auth context");
        }
        byte[] token = asciiToken(userToken);
        byte[] loginSeed = Arrays.copyOfRange(context, 0, 16);
        byte[] signContent = Arrays.copyOfRange(context, 16, 272);
        int authId = skip32 ? skip32Encrypt(userId, SKIP32_KEY) : userId;
        byte[] encryptedSeed = aesEcb(loginSeed, xor(token, TOKEN_KEY));
        byte[] sign = sha256(concat(
                littleEndianInt(authId),
                encryptedSeed,
                launcherVersion.getBytes(StandardCharsets.UTF_8),
                CHANNEL.getBytes(StandardCharsets.UTF_8),
                crcSalt.getBytes(StandardCharsets.UTF_8),
                gameVersion.getBytes(StandardCharsets.UTF_8),
                MC_VERSION_SALT));
        byte[] signedContext = rsaPublicDecrypt(AUTH_SERVER_PUBLIC_KEY, signContent);
        if (signedContext.length < 51) {
            throw new IllegalArgumentException("Invalid NetEase auth context");
        }
        byte[] clientKey = Arrays.copyOfRange(signedContext, 0, 19);
        byte[] checksum = Arrays.copyOfRange(signedContext, 19, 51);
        if (!MessageDigest.isEqual(checksum, sha256(loginSeed))) {
            throw new IllegalArgumentException("NetEase auth context checksum mismatch");
        }
        byte[] signData = rsaPrivateEncrypt(CLIENT_SIGNING_PRIVATE_KEY, concat(clientKey, sign));

        LegacyBuffer payload = new LegacyBuffer();
        payload.writeInt(authId);
        payload.write(encryptedSeed);
        payload.writeShortString(launcherVersion, false);
        payload.writeByteString(CHANNEL);
        payload.write(TCP_SALT);
        payload.writeShortBytes(signData, true);
        payload.writeByteString(gameVersion);
        payload.write(MC_VERSION_SALT);

        LegacyBuffer message = new LegacyBuffer();
        message.writeShort(payload.size(), true);
        message.write(payload.toByteArray());
        return message.toByteArray();
    }

    /** Builds the join-server payload for a supported Java edition version. */
    public static byte[] authBody(String serverId, long gameId, String gameVersion, String modInfo,
                                  int userId, byte[] loginSeed, String launcherVersion, String crcSalt) {
        int timestamp = (int) (System.currentTimeMillis() / 1000L);
        final String bootstrapMd5;
        final String datMd5;
        if ("1.7.10".equals(gameVersion)) {
            bootstrapMd5 = "A895FE657915D58F55919CEACD30209D";
            datMd5 = "538D33D5F35EF01736EDA30F94C61DF6";
        } else if ("1.8.9".equals(gameVersion)) {
            bootstrapMd5 = "A895FE657915D58F55919CEACD30209D";
            datMd5 = "0CF2074AA7D4B543E35A3D6BB57AF861";
        } else {
            throw new IllegalArgumentException("Unsupported Minecraft Java edition version: " + gameVersion);
        }
        String prcCheck = "[]";
        byte[] hash = sha256(concat(
                (launcherVersion + gameVersion + timestamp + crcSalt + modInfo + bootstrapMd5 + datMd5 + prcCheck)
                        .getBytes(StandardCharsets.UTF_8),
                littleEndianInt(userId),
                loginSeed));

        LegacyBuffer body = new LegacyBuffer();
        body.writeLong(gameId);
        body.writeByteString(serverId);
        body.writeByteString(launcherVersion);
        body.writeByteString(gameVersion);
        body.writeInt(timestamp);
        body.write(hash);
        body.writeShortString(modInfo, true);
        body.writeShortString(prcCheck, true);
        body.writeShort(0, true);
        body.writeByteString(CHANNEL);
        return body.toByteArray();
    }

    public static byte[] chachaPack(ChaChaCipher cipher, byte type, byte[] data) {
        byte[] packet = new byte[data.length + 10];
        ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).putShort(0, (short) (packet.length - 2));
        packet[6] = type;
        packet[7] = packet[8] = packet[9] = (byte) 136;
        System.arraycopy(data, 0, packet, 10, data.length);
        CRC32 crc = new CRC32();
        crc.update(packet, 6, packet.length - 6);
        ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).putInt(2, (int) crc.getValue());
        cipher.process(packet, 2, packet.length - 2, packet, 2);
        return packet;
    }

    public static byte[] chachaUnpack(ChaChaCipher cipher, byte[] data) {
        if (data.length < 8) {
            throw new IllegalArgumentException("Truncated NetEase auth packet");
        }
        cipher.process(data, 0, data.length, data, 0);
        CRC32 crc = new CRC32();
        crc.update(data, 4, data.length - 4);
        int expected = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
        if (expected != (int) crc.getValue()) {
            throw new IllegalArgumentException("NetEase auth packet checksum mismatch");
        }
        if (data[4] != 9 || data[8] != 0) {
            throw new IllegalStateException("NetEase join authentication failed" + (data.length > 8 ? " (" + (data[8] & 0xFF) + ")" : ""));
        }
        return Arrays.copyOfRange(data, 9, data.length);
    }

    /** The ChaCha stream used by the join-server request after the handshake. */
    public static ChaChaCipher authCipher(String userToken, byte[] remoteKey, boolean encrypt) {
        if (remoteKey.length != 16) {
            throw new IllegalArgumentException("Invalid NetEase remote key");
        }
        byte[] tokenKey = xor(asciiToken(userToken), TOKEN_KEY);
        byte[] key = encrypt ? concat(tokenKey, remoteKey) : concat(remoteKey, tokenKey);
        return new ChaChaCipher(key, CHACHA_NONCE, encrypt);
    }

    public static String randomAscii(int length) {
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    private static byte[] aesEcb(byte[] value, byte[] key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return cipher.doFinal(value);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to build NetEase authentication payload", e);
        }
    }

    /**
     * Raw RSA "public decrypt" used by the auth server context. Android's Conscrypt does not
     * guarantee Cipher support for decrypting with a public key, so use the RSA definition directly.
     */
    private static byte[] rsaPublicDecrypt(RSAPublicKey key, byte[] value) {
        int size = (key.getModulus().bitLength() + 7) / 8;
        byte[] block = new BigInteger(1, value).modPow(key.getPublicExponent(), key.getModulus())
                .toByteArray();
        byte[] em = fixedLength(block, size);
        if (em.length < 11 || em[0] != 0 || em[1] != 1) {
            throw new IllegalArgumentException("Invalid NetEase RSA signature block");
        }
        int index = 2;
        while (index < em.length && em[index] == (byte) 0xFF) {
            index++;
        }
        if (index >= em.length || em[index] != 0 || index - 2 < 8) {
            throw new IllegalArgumentException("Invalid NetEase RSA padding");
        }
        return Arrays.copyOfRange(em, index + 1, em.length);
    }

    /** Raw RSA "private encrypt with PKCS#1 v1.5 type 1 padding", the counterpart of the above. */
    private static byte[] rsaPrivateEncrypt(RSAPrivateKey key, byte[] value) {
        int size = (key.getModulus().bitLength() + 7) / 8;
        int padding = size - value.length - 3;
        if (padding < 8) {
            throw new IllegalArgumentException("NetEase RSA payload is too large");
        }
        byte[] em = new byte[size];
        em[0] = 0;
        em[1] = 1;
        Arrays.fill(em, 2, 2 + padding, (byte) 0xFF);
        em[2 + padding] = 0;
        System.arraycopy(value, 0, em, 3 + padding, value.length);
        byte[] result = new BigInteger(1, em).modPow(key.getPrivateExponent(), key.getModulus())
                .toByteArray();
        return fixedLength(result, size);
    }

    private static byte[] fixedLength(byte[] value, int size) {
        if (value.length == size) {
            return value;
        }
        if (value.length > size) {
            return Arrays.copyOfRange(value, value.length - size, value.length);
        }
        byte[] result = new byte[size];
        System.arraycopy(value, 0, result, size - value.length, value.length);
        return result;
    }

    private static RSAPublicKey loadPublicKey(String base64) {
        try {
            return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static RSAPrivateKey loadPrivateKey(String base64) {
        try {
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static byte[] asciiToken(String token) {
        if (token.length() == 32 && isHexString(token)) {
            // The login endpoint occasionally issues the token as 32 hexadecimal characters
            // instead of 16 ASCII characters; the reference client decodes both forms.
            return hex(token);
        }
        byte[] bytes = token.getBytes(StandardCharsets.US_ASCII);
        if (bytes.length != 16 || !new String(bytes, StandardCharsets.US_ASCII).equals(token)) {
            throw new IllegalArgumentException("NetEase user token must be 16 ASCII characters");
        }
        return bytes;
    }

    private static boolean isHexString(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f') && (c < 'A' || c > 'F')) {
                return false;
            }
        }
        return true;
    }

    private static byte[] xor(byte[] value, byte[] key) {
        if (value.length != key.length) {
            throw new IllegalArgumentException("NetEase token key length mismatch");
        }
        byte[] result = new byte[value.length];
        for (int i = 0; i < value.length; i++) {
            result[i] = (byte) (value[i] ^ key[i]);
        }
        return result;
    }

    private static byte[] littleEndianInt(int value) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
    }

    private static byte[] concat(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    private static byte[] hex(String value) {
        byte[] result = new byte[value.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return result;
    }

    private static String hex(byte[] value) {
        StringBuilder builder = new StringBuilder(value.length * 2);
        for (byte b : value) {
            builder.append(String.format("%02X", b & 0xFF));
        }
        return builder.toString();
    }

    /** Exposes the Skip32 auth id for diagnostic logging. */
    public static int skip32AuthId(int userId) {
        return skip32Encrypt(userId, SKIP32_KEY);
    }

    /** Official 1.21.11 role UUID: MD5(name) with the last four bytes set to Skip32(userId). */
    public static String roleUuid(String roleName, long userId) {
        try {
            byte[] uuid = MessageDigest.getInstance("MD5").digest(roleName.getBytes(StandardCharsets.UTF_8));
            int encrypted = skip32Encrypt((int) userId, SKIP32_KEY);
            uuid[12] = (byte) (encrypted & 0xFF);
            uuid[13] = (byte) ((encrypted >>> 8) & 0xFF);
            uuid[14] = (byte) ((encrypted >>> 16) & 0xFF);
            uuid[15] = (byte) ((encrypted >>> 24) & 0xFF);
            uuid[6] = (byte) ((uuid[6] & 0x0F) | 0x40);
            uuid[8] = (byte) ((uuid[8] & 0x3F) | 0x80);
            StringBuilder builder = new StringBuilder(32);
            for (byte b : uuid) {
                builder.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return builder.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Unable to compute the NetEase role uuid", e);
        }
    }

    private static int skip32Encrypt(int value, byte[] key) {
        int left = (value >>> 16) & 0xFFFF;
        int right = value & 0xFFFF;
        int round = 0;
        for (int i = 0; i < 12; i++) {
            right ^= skip32G(key, round, left) ^ round;
            round++;
            left ^= skip32G(key, round, right) ^ round;
            round++;
        }
        return (right << 16) | left;
    }

    private static int skip32G(byte[] key, int round, int word) {
        int high = word >>> 8;
        int low = word & 0xFF;
        int first = SKIP32_F_TABLE[low ^ (key[(4 * round) % 10] & 0xFF)] ^ high;
        int second = SKIP32_F_TABLE[first ^ (key[(4 * round + 1) % 10] & 0xFF)] ^ low;
        int third = SKIP32_F_TABLE[second ^ (key[(4 * round + 2) % 10] & 0xFF)] ^ first;
        int fourth = SKIP32_F_TABLE[third ^ (key[(4 * round + 3) % 10] & 0xFF)] ^ second;
        return (third << 8) + fourth;
    }

    private static final int[] SKIP32_F_TABLE = {
            0xA3, 0xD7, 0x09, 0x83, 0xF8, 0x48, 0xF6, 0xF4, 0xB3, 0x21, 0x15, 0x78, 0x99, 0xB1, 0xAF, 0xF9,
            0xE7, 0x2D, 0x4D, 0x8A, 0xCE, 0x4C, 0xCA, 0x2E, 0x52, 0x95, 0xD9, 0x1E, 0x4E, 0x38, 0x44, 0x28,
            0x0A, 0xDF, 0x02, 0xA0, 0x17, 0xF1, 0x60, 0x68, 0x12, 0xB7, 0x7A, 0xC3, 0xE9, 0xFA, 0x3D, 0x53,
            0x96, 0x84, 0x6B, 0xBA, 0xF2, 0x63, 0x9A, 0x19, 0x7C, 0xAE, 0xE5, 0xF5, 0xF7, 0x16, 0x6A, 0xA2,
            0x39, 0xB6, 0x7B, 0x0F, 0xC1, 0x93, 0x81, 0x1B, 0xEE, 0xB4, 0x1A, 0xEA, 0xD0, 0x91, 0x2F, 0xB8,
            0x55, 0xB9, 0xDA, 0x85, 0x3F, 0x41, 0xBF, 0xE0, 0x5A, 0x58, 0x80, 0x5F, 0x66, 0x0B, 0xD8, 0x90,
            0x35, 0xD5, 0xC0, 0xA7, 0x33, 0x06, 0x65, 0x69, 0x45, 0x00, 0x94, 0x56, 0x6D, 0x98, 0x9B, 0x76,
            0x97, 0xFC, 0xB2, 0xC2, 0xB0, 0xFE, 0xDB, 0x20, 0xE1, 0xEB, 0xD6, 0xE4, 0xDD, 0x47, 0x4A, 0x1D,
            0x42, 0xED, 0x9E, 0x6E, 0x49, 0x3C, 0xCD, 0x43, 0x27, 0xD2, 0x07, 0xD4, 0xDE, 0xC7, 0x67, 0x18,
            0x89, 0xCB, 0x30, 0x1F, 0x8D, 0xC6, 0x8F, 0xAA, 0xC8, 0x74, 0xDC, 0xC9, 0x5D, 0x5C, 0x31, 0xA4,
            0x70, 0x88, 0x61, 0x2C, 0x9F, 0x0D, 0x2B, 0x87, 0x50, 0x82, 0x54, 0x64, 0x26, 0x7D, 0x03, 0x40,
            0x34, 0x4B, 0x1C, 0x73, 0xD1, 0xC4, 0xFD, 0x3B, 0xCC, 0xFB, 0x7F, 0xAB, 0xE6, 0x3E, 0x5B, 0xA5,
            0xAD, 0x04, 0x23, 0x9C, 0x14, 0x51, 0x22, 0xF0, 0x29, 0x79, 0x71, 0x7E, 0xFF, 0x8C, 0x0E, 0xE2,
            0x0C, 0xEF, 0xBC, 0x72, 0x75, 0x6F, 0x37, 0xA1, 0xEC, 0xD3, 0x8E, 0x62, 0x8B, 0x86, 0x10, 0xE8,
            0x08, 0x77, 0x11, 0xBE, 0x92, 0x4F, 0x24, 0xC5, 0x32, 0x36, 0x9D, 0xCF, 0xF3, 0xA6, 0xBB, 0xAC,
            0x5E, 0x6C, 0xA9, 0x13, 0x57, 0x25, 0xB5, 0xE3, 0xBD, 0xA8, 0x3A, 0x01, 0x05, 0x59, 0x2A, 0x46
    };

    /** Java implementation of the ChaCha20 variant used by the NetEase auth server. */
    public static final class ChaChaCipher {
        private final int[] state = new int[16];
        private final byte[] keyStream = new byte[64];
        private int position;
        private boolean exhausted;

        public ChaChaCipher(byte[] key, byte[] nonce, boolean ignored) {
            if (key.length != 32 || nonce.length != 12) {
                throw new IllegalArgumentException("Invalid ChaCha key or nonce");
            }
            state[0] = 0x61707865;
            state[1] = 0x3320646E;
            state[2] = 0x79622D32;
            state[3] = 0x6B206574;
            ByteBuffer keyWords = ByteBuffer.wrap(key).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 8; i++) {
                state[4 + i] = keyWords.getInt();
            }
            ByteBuffer nonceWords = ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 3; i++) {
                state[13 + i] = nonceWords.getInt();
            }
        }

        public void process(byte[] input, int inputOffset, int length, byte[] output, int outputOffset) {
            for (int i = 0; i < length; i++) {
                if (position == 0) {
                    if (exhausted) {
                        throw new IllegalStateException("ChaCha counter exhausted");
                    }
                    generateKeyStream();
                }
                output[outputOffset + i] = (byte) (input[inputOffset + i] ^ keyStream[position]);
                position = (position + 1) & 63;
                if (position == 0 && ++state[12] == 0) {
                    exhausted = true;
                }
            }
        }

        private void generateKeyStream() {
            int[] x = state.clone();
            // NetEase's join protocol uses ChaCha8 (the reference's ChaChaPacker sets rounds = 8).
            for (int i = 0; i < 4; i++) {
                quarter(x, 0, 4, 8, 12);
                quarter(x, 1, 5, 9, 13);
                quarter(x, 2, 6, 10, 14);
                quarter(x, 3, 7, 11, 15);
                quarter(x, 0, 5, 10, 15);
                quarter(x, 1, 6, 11, 12);
                quarter(x, 2, 7, 8, 13);
                quarter(x, 3, 4, 9, 14);
            }
            ByteBuffer buffer = ByteBuffer.wrap(keyStream).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 16; i++) {
                buffer.putInt(x[i] + state[i]);
            }
        }

        private static void quarter(int[] x, int a, int b, int c, int d) {
            x[a] += x[b];
            x[d] = Integer.rotateLeft(x[d] ^ x[a], 16);
            x[c] += x[d];
            x[b] = Integer.rotateLeft(x[b] ^ x[c], 12);
            x[a] += x[b];
            x[d] = Integer.rotateLeft(x[d] ^ x[a], 8);
            x[c] += x[d];
            x[b] = Integer.rotateLeft(x[b] ^ x[c], 7);
        }
    }

    private static final class LegacyBuffer {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        int size() {
            return output.size();
        }

        void write(byte[] value) {
            output.write(value, 0, value.length);
        }

        void writeInt(int value) {
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
        }

        void writeLong(long value) {
            write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array());
        }

        void writeShort(int value, boolean littleEndian) {
            ByteOrder order = littleEndian ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
            write(ByteBuffer.allocate(2).order(order).putShort((short) value).array());
        }

        void writeByteString(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 255) {
                throw new IllegalArgumentException("NetEase auth field exceeds byte string limit");
            }
            output.write(bytes.length);
            write(bytes);
        }

        void writeShortString(String value, boolean littleEndian) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            writeShort(bytes.length, littleEndian);
            write(bytes);
        }

        void writeShortBytes(byte[] value, boolean littleEndian) {
            writeShort(value.length, littleEndian);
            write(value);
        }

        byte[] toByteArray() {
            return output.toByteArray();
        }
    }
}
