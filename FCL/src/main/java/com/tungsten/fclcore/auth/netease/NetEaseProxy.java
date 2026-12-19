package com.tungsten.fclcore.auth.netease;

import com.google.gson.JsonObject;
import com.tungsten.fclcore.util.Logging;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;

import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Loopback Minecraft 1.8.9 proxy (1.7.10 is also kept for older instances). The client sees a normal
 * offline server on 127.0.0.1; the upstream connection performs NetEase's Yggdrasil handshake and
 * AES encryption for the client. The game itself only needs a vanilla 1.8.9 installation from FCL.
 */
public final class NetEaseProxy {

    private static final NetEaseProxy INSTANCE = new NetEaseProxy();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String EMPTY_MODS = "{\"mods\":[]}";

    private ServerSocket listener;
    private Target currentTarget;
    private int currentPort;

    private NetEaseProxy() {
    }

    public static NetEaseProxy get() {
        return INSTANCE;
    }

    public static final class Credential {
        public final String label;
        public final String token;

        public Credential(String label, String token) {
            this.label = label;
            this.token = token;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Credential)) {
                return false;
            }
            Credential other = (Credential) o;
            return label.equals(other.label) && token.equals(other.token);
        }

        @Override
        public int hashCode() {
            return (label + ":" + token).hashCode();
        }
    }

    public static final class Target {
        public final String userId;
        public final String token;
        /** Previous token, tried when the freshly issued one is rejected by the game auth server. */
        public final String alternateToken;
        /** Extra tokens from the login response (access_token/sead/mpay), tried as fallbacks. */
        public final List<Credential> extraCredentials;
        /** Optional extra CRC salt derived from the login response. */
        public final String extraSalt;
        /** Other account identifiers from authentication-otp, tried as Yggdrasil auth-id fallbacks. */
        public final String aid;
        public final String sdkUid;
        public final String launcherVersion;
        public final String serverId;
        public final String serverName;
        public final String host;
        public final int port;
        public final String roleName;
        public final String modInfo;

        public Target(String userId, String token, String alternateToken, List<Credential> extraCredentials,
                      String extraSalt, String aid, String sdkUid, String launcherVersion, String serverId,
                      String serverName, String host, int port, String roleName, String modInfo) {
            this.userId = userId;
            this.token = token;
            this.alternateToken = alternateToken == null ? "" : alternateToken;
            this.extraCredentials = extraCredentials == null ? new ArrayList<>() : extraCredentials;
            this.extraSalt = extraSalt == null ? "" : extraSalt;
            this.aid = aid == null ? "" : aid;
            this.sdkUid = sdkUid == null ? "" : sdkUid;
            this.launcherVersion = launcherVersion;
            this.serverId = serverId;
            this.serverName = serverName;
            this.host = host;
            this.port = port;
            this.roleName = roleName;
            this.modInfo = modInfo == null || modInfo.isEmpty() ? EMPTY_MODS : modInfo;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Target)) {
                return false;
            }
            Target other = (Target) o;
            return port == other.port && host.equals(other.host) && userId.equals(other.userId)
                    && token.equals(other.token) && alternateToken.equals(other.alternateToken)
                    && extraCredentials.equals(other.extraCredentials) && extraSalt.equals(other.extraSalt)
                    && aid.equals(other.aid) && sdkUid.equals(other.sdkUid)
                    && serverId.equals(other.serverId)
                    && roleName.equals(other.roleName) && launcherVersion.equals(other.launcherVersion)
                    && modInfo.equals(other.modInfo);
        }

        @Override
        public int hashCode() {
            return (userId + token + alternateToken + extraCredentials + extraSalt + aid + sdkUid + serverId
                    + roleName + host + port).hashCode();
        }
    }

    /** Starts (or reuses) the loopback listener and returns the "host:port" the game should join. */
    public synchronized String start(Target target) throws IOException {
        if (listener != null && target.equals(currentTarget)) {
            return "127.0.0.1:" + currentPort;
        }
        closeListener();
        ServerSocket socket = new ServerSocket();
        socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
        listener = socket;
        currentTarget = target;
        currentPort = socket.getLocalPort();
        Thread accept = new Thread(() -> acceptLoop(socket, target), "FCL-NetEaseProxy");
        accept.setDaemon(true);
        accept.start();
        Logging.LOG.log(Level.INFO, "NetEase proxy listening on 127.0.0.1:" + currentPort
                + " -> " + target.host + ":" + target.port);
        return "127.0.0.1:" + currentPort;
    }

    private synchronized void closeListener() {
        ServerSocket socket = listener;
        listener = null;
        currentTarget = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void acceptLoop(ServerSocket socket, Target target) {
        while (!socket.isClosed()) {
            try {
                final Socket client = socket.accept();
                Thread worker = new Thread(() -> handleClient(client, target), "FCL-NetEaseProxyConn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (!socket.isClosed()) {
                    Logging.LOG.log(Level.WARNING, "NetEase proxy accept failed", e);
                }
                return;
            }
        }
    }

    private void handleClient(Socket client, Target target) {
        Socket upstream = null;
        boolean handedOff = false;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(45000);
            InputStream clientIn = client.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            MinecraftPacket handshake = readPacket(clientIn);
            PacketReader handshakeReader = new PacketReader(handshake.data);
            if (handshakeReader.readVarInt() != 0) {
                throw new IOException("Unexpected handshake packet");
            }
            int protocol = handshakeReader.readVarInt();
            handshakeReader.readString();
            handshakeReader.readUnsignedShort();
            int nextState = handshakeReader.readVarInt();
            final String gameVersion;
            if (protocol == 5) {
                gameVersion = "1.7.10";
            } else if (protocol == 47) {
                gameVersion = "1.8.9";
            } else {
                sendLoginDisconnect(clientOut, "网易脱盒目前支持 Java 1.8.9（及 1.7.10）");
                return;
            }
            if (nextState != 2) {
                throw new IOException("Unexpected Minecraft next state " + nextState);
            }

            MinecraftPacket loginStart = readPacket(clientIn);
            PacketReader loginReader = new PacketReader(loginStart.data);
            if (loginReader.readVarInt() != 0) {
                throw new IOException("Unexpected login start packet");
            }
            loginReader.readString();

            upstream = new Socket();
            upstream.setTcpNoDelay(true);
            upstream.setSoTimeout(45000);
            upstream.connect(new InetSocketAddress(target.host, target.port), 15000);

            OutputStream upstreamOut = upstream.getOutputStream();
            InputStream upstreamIn = upstream.getInputStream();
            writePacket(upstreamOut, buildHandshake(protocol, target.host, target.port));
            writePacket(upstreamOut, buildLoginStart(target.roleName));

            MinecraftPacket first = readPacket(upstreamIn);
            if (first.id != 0x01) {
                writePacket(clientOut, first.data);
                return;
            }

            PacketReader encryption = new PacketReader(first.data);
            encryption.readVarInt();
            String serverId = encryption.readString();
            byte[] publicKey = protocol == 5 ? encryption.readShortBytes() : encryption.readByteArray();
            byte[] verifyToken = protocol == 5 ? encryption.readShortBytes() : encryption.readByteArray();
            byte[] secretKey = new byte[16];
            RANDOM.nextBytes(secretKey);
            String serverHash = NetEaseCrypto.minecraftServerHash(serverId, secretKey, publicKey);
            authenticate(target, serverHash, gameVersion);

            Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(publicKey)));
            byte[] encryptedSecret = rsa.doFinal(secretKey);
            byte[] encryptedVerifyToken = rsa.doFinal(verifyToken);
            writePacket(upstreamOut, buildEncryptionResponse(protocol, encryptedSecret, encryptedVerifyToken));

            Cipher decrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            decrypt.init(Cipher.DECRYPT_MODE, new SecretKeySpec(secretKey, "AES"), new IvParameterSpec(secretKey));
            Cipher encrypt = Cipher.getInstance("AES/CFB8/NoPadding");
            encrypt.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(secretKey, "AES"), new IvParameterSpec(secretKey));
            InputStream encryptedIn = new CipherInputStream(upstreamIn, decrypt);
            OutputStream encryptedOut = new CipherOutputStream(upstreamOut, encrypt);

            // The client never sees the EncryptionRequest. From here on the upstream stream carries
            // 1.8.9's SetCompression/LoginSuccess and play traffic; relay it without parsing so compression
            // stays negotiated between the client and the server.
            client.setSoTimeout(0);
            upstream.setSoTimeout(0);

            final Socket finalUpstream = upstream;
            final InputStream finalClientIn = clientIn;
            final OutputStream finalClientOut = clientOut;
            final OutputStream finalEncryptedOut = encryptedOut;
            final InputStream finalEncryptedIn = encryptedIn;
            Thread upstreamToClient = new Thread(
                    () -> relay(finalEncryptedIn, finalClientOut, client, finalUpstream), "FCL-NetEaseProxyUp");
            Thread clientToUpstream = new Thread(
                    () -> relay(finalClientIn, finalEncryptedOut, client, finalUpstream), "FCL-NetEaseProxyDown");
            upstreamToClient.setDaemon(true);
            clientToUpstream.setDaemon(true);
            upstreamToClient.start();
            clientToUpstream.start();
            handedOff = true;
            upstream = null;
        } catch (Exception e) {
            Logging.LOG.log(Level.WARNING, "NetEase proxy connection failed", e);
            try {
                if (client.isConnected() && !client.isClosed()) {
                    sendLoginDisconnect(client.getOutputStream(), "网易进服失败：" + safeMessage(e));
                }
            } catch (Exception ignored) {
            }
        } finally {
            if (!handedOff) {
                if (upstream != null) {
                    try {
                        upstream.close();
                    } catch (IOException ignored) {
                    }
                }
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Authenticates against the NetEase authserver list. A rejected handshake can mean a stale
     * launcher CRC salt, a launcher version that no longer matches the salt, or a token that the
     * game auth server does not accept while the HTTP endpoints still do. The current salt is
     * fetched at runtime, then known salts, older launcher versions and any extra tokens from the
     * login response are tried. The combination that succeeds is used for the join body in the
     * same connection. The plain (non-Skip32) auth id is not tried: the game auth server resolves
     * the raw id to an unknown user, so Skip32 is the wanted form.
     */
    private void authenticate(Target target, String serverId, String gameVersion) throws IOException {
        List<NetEaseClient.Endpoint> servers = NetEaseClient.fetchAuthServers();
        if (servers.isEmpty()) {
            throw new IOException("未找到网易认证服务器");
        }
        String remoteSalt = NetEaseClient.fetchCrcSalt();
        List<String> salts = new ArrayList<>();
        if (remoteSalt != null) {
            salts.add(remoteSalt);
        }
        if (isHex32(target.extraSalt) && !salts.contains(target.extraSalt)) {
            salts.add(target.extraSalt);
        }
        for (String salt : NetEaseCrypto.CRC_SALT_CANDIDATES) {
            if (!salts.contains(salt)) {
                salts.add(salt);
            }
        }
        List<String> versions = new ArrayList<>();
        addVersion(versions, NetEaseClient.latestLauncherVersion());
        addVersion(versions, target.launcherVersion);
        addVersion(versions, "1.15.36.26143");
        addVersion(versions, "1.15.34.21425");
        addVersion(versions, "1.15.30.18895");
        addVersion(versions, "1.15.29.18667");
        addVersion(versions, "1.15.28.11160");

        List<Credential> tokens = new ArrayList<>();
        addCredential(tokens, "token", target.token);
        addCredential(tokens, "previous", target.alternateToken);
        for (Credential credential : target.extraCredentials) {
            addCredential(tokens, credential.label, credential.token);
        }
        Logging.LOG.log(Level.INFO, "NetEase auth: " + tokens.size() + " token(s), "
                + salts.size() + " salt(s), " + versions.size() + " launcher version(s), salt source="
                + (remoteSalt == null ? "built-in" : "api")
                + (target.extraSalt.isEmpty() ? "" : ", extra salt"));

        Exception last = null;
        for (int tokenIndex = 0; tokenIndex < tokens.size(); tokenIndex++) {
            Credential credential = tokens.get(tokenIndex);
            String token = credential.token;
            AtomicReference<String> modCache = new AtomicReference<>();
            try {
                NetEaseClient.interconnGameStart(
                        new NetEaseClient.Session(target.userId, token, "", target.launcherVersion),
                        target.serverId);
                Logging.LOG.log(Level.INFO, "NetEase game session started (token#" + tokenIndex
                        + " " + credential.label + ")");
            } catch (Exception e) {
                last = e;
                Logging.LOG.log(Level.WARNING, "NetEase game session failed (token#" + tokenIndex
                        + " " + credential.label + "): " + e.getMessage());
                if (tokenIndex == 0) {
                    continue;
                }
            }
            Set<Integer> rejectCodes = new LinkedHashSet<>();
            boolean networkError = false;
            int versionLimit = tokenIndex == 0 ? versions.size() : 1;
            for (int versionIndex = 0; versionIndex < versionLimit; versionIndex++) {
                String version = versions.get(versionIndex);
                int saltLimit;
                if (tokenIndex > 0) {
                    // Fallback credentials only get the current salt and latest launcher version.
                    saltLimit = Math.min(2, salts.size());
                } else {
                    saltLimit = versionIndex == 0 ? salts.size() : Math.min(salts.size(), 4);
                }
                for (int saltIndex = 0; saltIndex < saltLimit; saltIndex++) {
                    String salt = salts.get(saltIndex);
                    for (NetEaseClient.Endpoint server : servers) {
                        try {
                            authenticateOnce(target, serverId, server, gameVersion, salt, version,
                                    token, true, target.userId, target.modInfo, tokenIndex == 0, modCache);
                            Logging.LOG.log(Level.INFO, "NetEase auth accepted: token#" + tokenIndex
                                    + " " + credential.label + ", salt " + salt.substring(0, 6)
                                    + "…, launcher " + version);
                            return;
                        } catch (AuthRejectedException e) {
                            last = e;
                            rejectCodes.add(e.code);
                            // A rejection is a credential/salt/version mismatch shared by the cluster.
                            break;
                        } catch (Exception e) {
                            last = e;
                            networkError = true;
                        }
                    }
                }
            }
            if (tokenIndex == 0 && modCache.get() != null) {
                // The mods fetch itself rotates the token, so the auth body on the first init
                // session is rejected. Retry the known-good primary pair with the cached mods
                // and a fresh init session.
                String version = versions.get(0);
                String salt = salts.get(0);
                for (NetEaseClient.Endpoint server : servers) {
                    try {
                        authenticateOnce(target, serverId, server, gameVersion, salt, version,
                                token, true, target.userId, target.modInfo, true, modCache);
                        Logging.LOG.log(Level.INFO, "NetEase auth accepted after cached mods retry: token#"
                                + tokenIndex + " " + credential.label + ", salt "
                                + salt.substring(0, 6) + "…, launcher " + version);
                        return;
                    } catch (AuthRejectedException e) {
                        last = e;
                        rejectCodes.add(e.code);
                        break;
                    } catch (Exception e) {
                        last = e;
                        networkError = true;
                    }
                }
            }
            Logging.LOG.log(Level.INFO, "NetEase auth: token#" + tokenIndex + " " + credential.label
                    + " rejected, status=" + rejectCodes + (networkError ? ", network errors" : ""));
        }

        // The auth-otp response also carries the NetEase account id and SDK uid. The reference
        // clients use the entity_id, but some accounts may be keyed by one of the other ids.
        List<Credential> userIds = new ArrayList<>();
        addCredential(userIds, "aid", target.aid);
        addCredential(userIds, "sdkuid", target.sdkUid);
        for (Credential userIdCandidate : userIds) {
            if (!userIdCandidate.token.matches("\\d+")) {
                continue;
            }
            Set<Integer> rejectCodes = new LinkedHashSet<>();
            boolean networkError = false;
            for (int saltIndex = 0; saltIndex < Math.min(2, salts.size()); saltIndex++) {
                String salt = salts.get(saltIndex);
                String version = versions.get(0);
                for (NetEaseClient.Endpoint server : servers) {
                    try {
                        authenticateOnce(target, serverId, server, gameVersion, salt, version,
                                target.token, true, userIdCandidate.token, target.modInfo, false, null);
                        Logging.LOG.log(Level.INFO, "NetEase auth accepted: authId="
                                + userIdCandidate.label + ", salt " + salt.substring(0, 6)
                                + "…, launcher " + version);
                        return;
                    } catch (AuthRejectedException e) {
                        last = e;
                        rejectCodes.add(e.code);
                    } catch (Exception e) {
                        last = e;
                        networkError = true;
                    }
                }
            }
            Logging.LOG.log(Level.INFO, "NetEase auth: authId=" + userIdCandidate.label
                    + " rejected, status=" + rejectCodes + (networkError ? ", network errors" : ""));
        }
        throw new IOException("网易进服认证失败", last);
    }

    private static void addCredential(List<Credential> credentials, String label, String token) {
        if (token == null || token.isEmpty()) {
            return;
        }
        for (Credential credential : credentials) {
            if (credential.token.equals(token)) {
                return;
            }
        }
        credentials.add(new Credential(label, token));
    }

    private static boolean isHex32(String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f') && (c < 'A' || c > 'F')) {
                return false;
            }
        }
        return true;
    }

    private static void addVersion(List<String> versions, String version) {
        if (version != null && !version.isEmpty() && !versions.contains(version)) {
            versions.add(version);
        }
    }

    private void authenticateOnce(Target target, String serverId, NetEaseClient.Endpoint server,
                                 String gameVersion, String crcSalt, String launcherVersion,
                                 String token, boolean skip32, String rawUserId, String modInfo,
                                 boolean fetchMods, AtomicReference<String> modCache)
            throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(server.host, server.port), 10000);
            socket.setSoTimeout(30000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();

            byte[] context = readLeFrame(input);
            if (context.length != 272) {
                throw new IOException("网易认证握手长度错误：" + context.length);
            }
            byte[] remoteKey = Arrays.copyOf(context, 16);
            byte[] init = NetEaseCrypto.authHandshake(
                    Integer.parseInt(rawUserId), token, context, gameVersion,
                    launcherVersion, crcSalt, skip32);
            output.write(init);
            output.flush();
            byte[] status = readLeFrame(input);
            if (status.length == 0) {
                throw new IOException("网易认证握手被拒绝（空状态）");
            }
            if (status[0] != 0) {
                throw new AuthRejectedException(status[0] & 0xFF);
            }

            String authModInfo = modInfo;
            if (fetchMods) {
                String cached = modCache == null ? null : modCache.get();
                if (cached == null) {
                    try {
                        int mcVersionId = "1.7.10".equals(gameVersion) ? 1007010 : 1008009;
                        cached = NetEaseClient.fetchModsJson(
                                new NetEaseClient.Session(target.userId, token, "", target.launcherVersion),
                                mcVersionId, 2, target.serverId);
                        if (modCache != null) {
                            modCache.set(cached);
                        }
                        Logging.LOG.log(Level.INFO, "NetEase mods fetched after Yggdrasil init: "
                                + cached.length() + " chars");
                    } catch (Exception e) {
                        Logging.LOG.log(Level.WARNING, "NetEase mods fetch after init failed, using "
                                + modInfo.length() + " char fallback: " + e.getMessage());
                    }
                }
                if (cached != null) {
                    authModInfo = cached;
                }
            }
            NetEaseCrypto.ChaChaCipher encrypt = NetEaseCrypto.authCipher(token, remoteKey, true);
            NetEaseCrypto.ChaChaCipher decrypt = NetEaseCrypto.authCipher(token, remoteKey, false);
            byte[] body = NetEaseCrypto.authBody(serverId, Long.parseLong(target.serverId),
                    gameVersion, authModInfo, Integer.parseInt(rawUserId), remoteKey,
                    launcherVersion, crcSalt);
            try {
                output.write(NetEaseCrypto.chachaPack(encrypt, (byte) 9, body));
                output.flush();
                byte[] response = readLeFrame(input);
                byte[] plain = NetEaseCrypto.chachaUnpack(decrypt, response);
                Logging.LOG.log(Level.INFO, "NetEase auth body response: " + response.length
                        + " bytes, plain " + plain.length + " bytes"
                        + (plain.length > 0 ? ", first " + (plain[0] & 0xFF) : ""));
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase auth body failed: " + e);
                if (e instanceof IOException) {
                    throw (IOException) e;
                }
                throw new IOException(e);
            }
        }
    }

    private static final class AuthRejectedException extends IOException {
        final int code;

        AuthRejectedException(int code) {
            super("网易认证握手被拒绝（" + code + "）");
            this.code = code;
        }
    }

    private static void relay(InputStream input, OutputStream output, Socket client, Socket upstream) {
        byte[] buffer = new byte[8192];
        try {
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                output.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
            try {
                upstream.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static byte[] buildHandshake(int protocol, String host, int port) {
        PacketWriter writer = new PacketWriter();
        writer.writeVarInt(0);
        writer.writeVarInt(protocol);
        writer.writeString(host);
        writer.writeUnsignedShort(port);
        writer.writeVarInt(2);
        return writer.toByteArray();
    }

    private static byte[] buildLoginStart(String roleName) {
        PacketWriter writer = new PacketWriter();
        writer.writeVarInt(0);
        writer.writeString(roleName);
        return writer.toByteArray();
    }

    private static byte[] buildEncryptionResponse(int protocol, byte[] secret, byte[] verifyToken) {
        PacketWriter writer = new PacketWriter();
        writer.writeVarInt(1);
        if (protocol == 5) {
            writer.writeShortBytes(secret);
            writer.writeShortBytes(verifyToken);
        } else {
            writer.writeByteArray(secret);
            writer.writeByteArray(verifyToken);
        }
        return writer.toByteArray();
    }

    private static void sendLoginDisconnect(OutputStream output, String message) {
        try {
            JsonObject text = new JsonObject();
            text.addProperty("text", message);
            PacketWriter writer = new PacketWriter();
            writer.writeVarInt(0);
            writer.writeString(text.toString());
            writePacket(output, writer.toByteArray());
        } catch (Exception ignored) {
        }
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 160 ? message.substring(0, 160) : message;
    }

    private static MinecraftPacket readPacket(InputStream input) throws IOException {
        int length = readVarInt(input);
        if (length < 0 || length > 2 * 1024 * 1024) {
            throw new IOException("Invalid Minecraft packet length " + length);
        }
        byte[] data = new byte[length];
        readExact(input, data);
        if (length == 0) {
            throw new IOException("Empty Minecraft packet");
        }
        PacketReader reader = new PacketReader(data);
        int id = reader.readVarInt();
        return new MinecraftPacket(id, data);
    }

    private static void writePacket(OutputStream output, byte[] data) throws IOException {
        writeVarInt(output, data.length);
        output.write(data);
        output.flush();
    }

    private static int readVarInt(InputStream input) throws IOException {
        int value = 0;
        int position = 0;
        while (position < 35) {
            int current = input.read();
            if (current < 0) {
                throw new EOFException();
            }
            value |= (current & 0x7F) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
            position += 7;
        }
        throw new IOException("VarInt is too big");
    }

    private static void writeVarInt(OutputStream output, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            output.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        output.write(value);
    }

    private static void readExact(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int count = input.read(buffer, offset, buffer.length - offset);
            if (count < 0) {
                throw new EOFException();
            }
            offset += count;
        }
    }

    private static byte[] readLeFrame(InputStream input) throws IOException {
        int low = input.read();
        int high = input.read();
        if (low < 0 || high < 0) {
            throw new EOFException();
        }
        int length = low | (high << 8);
        byte[] data = new byte[length];
        readExact(input, data);
        return data;
    }

    private static final class MinecraftPacket {
        final int id;
        final byte[] data;

        MinecraftPacket(int id, byte[] data) {
            this.id = id;
            this.data = data;
        }
    }

    private static final class PacketReader {
        private final byte[] data;
        private int index;

        PacketReader(byte[] data) {
            this.data = data;
        }

        int readVarInt() throws IOException {
            int value = 0;
            int position = 0;
            while (position < 35) {
                if (index >= data.length) {
                    throw new EOFException();
                }
                int current = data[index++] & 0xFF;
                value |= (current & 0x7F) << position;
                if ((current & 0x80) == 0) {
                    return value;
                }
                position += 7;
            }
            throw new IOException("VarInt is too big");
        }

        String readString() throws IOException {
            int length = readVarInt();
            if (length < 0 || length > 32767 || index + length > data.length) {
                throw new IOException("Invalid Minecraft string length " + length);
            }
            String value = new String(data, index, length, StandardCharsets.UTF_8);
            index += length;
            return value;
        }

        int readUnsignedShort() throws IOException {
            if (index + 2 > data.length) {
                throw new EOFException();
            }
            int value = (data[index] & 0xFF) << 8 | (data[index + 1] & 0xFF);
            index += 2;
            return value;
        }

        byte[] readShortBytes() throws IOException {
            int length = readUnsignedShort();
            if (length > data.length - index) {
                throw new EOFException();
            }
            byte[] value = Arrays.copyOfRange(data, index, index + length);
            index += length;
            return value;
        }

        byte[] readByteArray() throws IOException {
            int length = readVarInt();
            if (length < 0 || length > data.length - index) {
                throw new EOFException();
            }
            byte[] value = Arrays.copyOfRange(data, index, index + length);
            index += length;
            return value;
        }
    }

    private static final class PacketWriter {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        void writeVarInt(int value) {
            while ((value & ~0x7F) != 0) {
                output.write((value & 0x7F) | 0x80);
                value >>>= 7;
            }
            output.write(value);
        }

        void writeString(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            writeVarInt(bytes.length);
            output.write(bytes, 0, bytes.length);
        }

        void writeUnsignedShort(int value) {
            output.write((value >>> 8) & 0xFF);
            output.write(value & 0xFF);
        }

        void writeShortBytes(byte[] value) {
            writeUnsignedShort(value.length);
            output.write(value, 0, value.length);
        }

        void writeByteArray(byte[] value) {
            writeVarInt(value.length);
            output.write(value, 0, value.length);
        }

        byte[] toByteArray() {
            return output.toByteArray();
        }
    }
}
