package com.tungsten.fclcore.auth.netease;

import com.tungsten.fclcore.auth.Account;
import com.tungsten.fclcore.auth.AuthInfo;
import com.tungsten.fclcore.auth.AuthenticationException;
import com.tungsten.fclcore.game.Arguments;
import com.tungsten.fclcore.game.LaunchOptions;
import com.tungsten.fclauncher.utils.FCLPath;
import com.tungsten.fclcore.util.Logging;
import com.tungsten.fclcore.util.gson.UUIDTypeAdapter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;

/** An X19 account bound to one server and one character for the Java 1.8.9 proxy flow. */
public final class NetEaseAccount extends Account {

    private static final long REFRESH_INTERVAL_MILLIS = 30L * 60L * 1000L;

    private NetEaseClient.Session session;
    private long lastRefreshTime;
    private String alternateToken = "";
    private final Object loginLock = new Object();
    private final String serverId;
    private final String serverName;
    private final String serverHost;
    private final int serverPort;
    private final String roleName;
    private final String gameVersion;
    private final UUID uuid;

    public NetEaseAccount(NetEaseClient.Session session, String serverId, String serverName,
                          String serverHost, int serverPort, String roleName) {
        this(session, serverId, serverName, serverHost, serverPort, roleName, "1.8.9");
    }

    public NetEaseAccount(NetEaseClient.Session session, String serverId, String serverName,
                          String serverHost, int serverPort, String roleName, String gameVersion) {
        this.session = Objects.requireNonNull(session);
        this.serverId = Objects.requireNonNull(serverId);
        this.serverName = serverName == null || serverName.isEmpty() ? "网易服务器" : serverName;
        this.serverHost = Objects.requireNonNull(serverHost);
        this.serverPort = serverPort;
        this.roleName = Objects.requireNonNull(roleName);
        this.gameVersion = gameVersion == null || gameVersion.isEmpty() ? "1.8.9" : gameVersion;
        this.uuid = roleUuid(session.userId, roleName, this.gameVersion);
    }

    private static UUID roleUuid(String userId, String roleName, String gameVersion) {
        if ("1.21.11".equals(gameVersion)) {
            try {
                String hex = NetEaseCrypto.roleUuid(roleName, Long.parseLong(userId));
                return new UUID(Long.parseUnsignedLong(hex.substring(0, 16), 16),
                        Long.parseUnsignedLong(hex.substring(16), 16));
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase role uuid computation failed", e);
            }
        }
        return UUID.nameUUIDFromBytes((userId + ":" + roleName).getBytes(StandardCharsets.UTF_8));
    }

    public NetEaseClient.Session getSession() {
        return session;
    }

    public String getServerId() {
        return serverId;
    }

    public String getGameVersion() {
        return gameVersion;
    }

    public String getServerName() {
        return serverName;
    }

    public String getServerHost() {
        return serverHost;
    }

    public int getServerPort() {
        return serverPort;
    }

    @Override
    public String getUsername() {
        return serverName;
    }

    @Override
    public String getCharacter() {
        return roleName;
    }

    @Override
    public UUID getUUID() {
        return uuid;
    }

    @Override
    public String getIdentifier() {
        return "netease:" + session.userId + ":" + serverId + ":" + roleName;
    }

    @Override
    public AuthInfo logIn() throws AuthenticationException {
        try {
            String address;
            synchronized (loginLock) {
                long now = System.currentTimeMillis();
                if (lastRefreshTime == 0 || now - lastRefreshTime > REFRESH_INTERVAL_MILLIS) {
                    NetEaseClient.Session previous = session;
                    NetEaseClient.Session updated = null;
                    if (previous.sauth != null && !previous.sauth.isEmpty()) {
                        // A full login-otp/authentication-otp round issues the same kind of token
                        // the official launcher uses for Minecraft, while /authentication/update
                        // is only the HTTP refresh path. Prefer the full login and keep the old
                        // token as a fallback for the game auth server.
                        try {
                            NetEaseClient.Session fresh = NetEaseClient.loginWithSauth(previous.sauth);
                            if (fresh.userId.equals(previous.userId)) {
                                updated = fresh;
                                Logging.LOG.log(Level.INFO, "NetEase session refreshed from Sauth (token "
                                        + fresh.token.length() + " chars, changed="
                                        + !fresh.token.equals(previous.token) + ")");
                            } else {
                                Logging.LOG.log(Level.WARNING, "NetEase Sauth login returned a different account");
                            }
                        } catch (Exception e) {
                            Logging.LOG.log(Level.WARNING, "NetEase Sauth login failed, trying token refresh", e);
                        }
                    } else {
                        Logging.LOG.log(Level.WARNING, "NetEase account has no Sauth; using token refresh only");
                    }
                    if (updated == null) {
                        try {
                            updated = NetEaseClient.refreshSession(previous);
                        } catch (NetEaseClient.LoginExpiredException e) {
                            Logging.LOG.log(Level.WARNING, "NetEase login expired, trying to restore from Sauth", e);
                            try {
                                NetEaseClient.Session restored = restoreSession();
                                replaceSession(restored);
                                updated = restored;
                                lastRefreshTime = now;
                                Logging.LOG.log(Level.INFO, "NetEase session restored from Sauth");
                            } catch (Exception restoreError) {
                                Logging.LOG.log(Level.WARNING, "NetEase Sauth restore failed", restoreError);
                                throw new AuthenticationException("网易登录已过期，请在账户页删除该账号后重新登录", restoreError);
                            }
                        } catch (Exception e) {
                            Logging.LOG.log(Level.WARNING, "NetEase token refresh failed", e);
                        }
                    }
                    if (updated != null) {
                        if (!updated.token.equals(previous.token) && !previous.token.isEmpty()) {
                            alternateToken = previous.token;
                        }
                        replaceSession(updated);
                        lastRefreshTime = now;
                    }
                }
                if ("1.21.11".equals(gameVersion)) {
                    // Prepared lazily in NetEaseAuthInfo.getLaunchArguments so account-list
                    // refreshes do not fetch mods or rewrite the proxy config.
                    address = null;
                } else {
                    address = NetEaseProxy.get().start(new NetEaseProxy.Target(
                            session.userId, session.token, alternateToken, extraCredentials(session),
                            isHex32(session.sead) ? session.sead : "", session.aid, session.sdkUid,
                            session.launcherVersion, serverId, serverName, serverHost, serverPort, roleName,
                            "{\"mods\":[]}"));
                }
            }
            return new NetEaseAuthInfo(roleName, uuid, UUIDTypeAdapter.fromUUID(UUID.randomUUID()),
                    AuthInfo.USER_TYPE_MSA, "{}", address, "1.21.11".equals(gameVersion), this);
        } catch (AuthenticationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new AuthenticationException("Unable to start the NetEase proxy", e);
        }
    }

    private static List<NetEaseProxy.Credential> extraCredentials(NetEaseClient.Session session) {
        List<NetEaseProxy.Credential> result = new ArrayList<>();
        addExtraCredential(result, "access", session.accessToken);
        addExtraCredential(result, "sead", session.sead);
        addExtraCredential(result, "mpay", session.mpayToken);
        addExtraCredential(result, "sdkuid", session.sdkUid);
        return result;
    }

    private static void addExtraCredential(List<NetEaseProxy.Credential> result, String label, String token) {
        if (isUsableToken(token)) {
            result.add(new NetEaseProxy.Credential(label, token));
        }
    }

    private static boolean isUsableToken(String token) {
        if (token == null) {
            return false;
        }
        if (token.length() == 16) {
            for (int i = 0; i < token.length(); i++) {
                if (token.charAt(i) > 0x7F) {
                    return false;
                }
            }
            return true;
        }
        return isHex32(token);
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

    private NetEaseClient.Session restoreSession() throws IOException {
        if (session.sauth == null || session.sauth.isEmpty()) {
            throw new IOException("没有保存的 Sauth");
        }
        NetEaseClient.Session restored = NetEaseClient.loginWithSauth(session.sauth);
        if (!restored.userId.equals(session.userId)) {
            throw new IOException("Sauth 重新登录得到的账号与当前账号不一致");
        }
        return restored;
    }

    private void replaceSession(NetEaseClient.Session updated) {
        if (updated.token.equals(session.token) && updated.launcherVersion.equals(session.launcherVersion)
                && updated.sauth.equals(session.sauth)) {
            return;
        }
        session = updated;
        invalidate();
    }

    /** Fetches the mods list, extracts mod fingerprints and writes the agent config for 1.21.11. */
    private BjdProxy.Prepared prepareBjdProxy() throws IOException {
        File cache = NetEaseClient.getCacheDirectory();
        File workDir = cache == null
                ? new File(FCLPath.FILES_DIR, "netease-bjd")
                : new File(cache, "netease-bjd");
        Logging.LOG.log(Level.INFO, "BJD proxy: preparing, cache=" + cache + ", workDir=" + workDir);
        final NetEaseClient.Session launchSession = session;
        final int mcVersionId = NetEaseClient.mcVersionId(gameVersion);
        final String modsServerId = serverId;
        final String[] modsResult = {"{\"mods\":[]}"};
        Thread modsThread = new Thread(() -> {
            try {
                modsResult[0] = NetEaseClient.fetchModsJson(launchSession, mcVersionId, 2, modsServerId);
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase mods fetch failed, continuing with empty list", e);
            }
        }, "bjd-mods");
        modsThread.setDaemon(true);
        modsThread.start();
        try {
            modsThread.join(45000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (modsThread.isAlive()) {
            Logging.LOG.log(Level.WARNING, "NetEase mods fetch timed out after 45s; using empty list");
        }
        String mods = modsResult[0];
        Logging.LOG.log(Level.INFO, "BJD proxy: mods ready, " + mods.length() + " chars");
        try {
            int count = NetEaseClient.extractServerMods(serverId, cache == null ? workDir : cache);
            Logging.LOG.log(Level.INFO, "BJD proxy: extracted " + count + " server mod(s)");
        } catch (Exception e) {
            Logging.LOG.log(Level.WARNING, "BJD proxy: server pack extract failed", e);
        }
        String crcSalt = null;
        try {
            crcSalt = NetEaseClient.fetchCrcSalt();
        } catch (Exception e) {
            Logging.LOG.log(Level.WARNING, "BJD proxy: crc salt fetch failed", e);
        }
        BjdProxy.Prepared prepared = BjdProxy.prepare(session.userId, session.token, session.launcherVersion,
                serverId, serverName, serverHost, serverPort, roleName, gameVersion, mods, workDir, crcSalt);
        Logging.LOG.log(Level.INFO, "BJD proxy: agent ready at " + prepared.address);
        return prepared;
    }

    @Override
    public AuthInfo playOffline() throws AuthenticationException {
        return logIn();
    }

    @Override
    public Map<Object, Object> toStorage() {
        Map<Object, Object> storage = new HashMap<>();
        storage.put("userId", session.userId);
        storage.put("token", session.token);
        storage.put("accountName", session.accountName);
        storage.put("launcherVersion", session.launcherVersion);
        storage.put("sauth", session.sauth);
        storage.put("serverId", serverId);
        storage.put("serverName", serverName);
        storage.put("serverHost", serverHost);
        storage.put("serverPort", String.valueOf(serverPort));
        storage.put("roleName", roleName);
        storage.put("gameVersion", gameVersion);
        return storage;
    }

    @Override
    public int hashCode() {
        return getIdentifier().hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof NetEaseAccount)) {
            return false;
        }
        NetEaseAccount other = (NetEaseAccount) obj;
        return getIdentifier().equals(other.getIdentifier());
    }

    @Override
    public String toString() {
        return "NetEaseAccount[server=" + serverName + ", role=" + roleName + ", userId=" + session.userId + "]";
    }

    private static final class NetEaseAuthInfo extends AuthInfo {
        private volatile String proxyAddress;
        private final boolean bjd;
        private final NetEaseAccount owner;
        private boolean prepared;
        private String javaAgent;

        NetEaseAuthInfo(String username, UUID uuid, String accessToken, String userType, String userProperties,
                        String proxyAddress, boolean bjd, NetEaseAccount owner) {
            super(username, uuid, accessToken, userType, userProperties);
            this.proxyAddress = proxyAddress;
            this.bjd = bjd;
            this.owner = owner;
        }

        private synchronized void prepare() throws IOException {
            if (!bjd || prepared) {
                return;
            }
            BjdProxy.Prepared p = owner.prepareBjdProxy();
            proxyAddress = p.address;
            javaAgent = p.javaAgent;
            prepared = true;
        }

        @Override
        public String getServerIpOverride() {
            if (bjd && !prepared) {
                try {
                    prepare();
                } catch (IOException e) {
                    Logging.LOG.log(Level.WARNING, "BJD proxy: lazy prepare failed", e);
                }
            }
            return proxyAddress;
        }

        @Override
        public Arguments getLaunchArguments(LaunchOptions options) throws IOException {
            // The bundled -javaagent trips a C1 JIT crash in FCL's jre21 runtime, so the proxy
            // runs as a separate JVM (started outside the game) for now. prepare() still writes
            // the config and produces the loopback address used by getServerIpOverride().
            return null;
        }
    }
}
