package com.tungsten.fclcore.auth.netease;

import com.tungsten.fclcore.auth.Account;
import com.tungsten.fclcore.auth.AuthInfo;
import com.tungsten.fclcore.auth.AuthenticationException;
import com.tungsten.fclcore.util.Logging;
import com.tungsten.fclcore.util.gson.UUIDTypeAdapter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Level;

/** An X19 account bound to one server and one character for the Java 1.8.9 proxy flow. */
public final class NetEaseAccount extends Account {

    private static final long REFRESH_INTERVAL_MILLIS = 30L * 60L * 1000L;

    private NetEaseClient.Session session;
    private long lastRefreshTime;
    private final Object loginLock = new Object();
    private final String serverId;
    private final String serverName;
    private final String serverHost;
    private final int serverPort;
    private final String roleName;
    private final UUID uuid;

    public NetEaseAccount(NetEaseClient.Session session, String serverId, String serverName,
                          String serverHost, int serverPort, String roleName) {
        this.session = Objects.requireNonNull(session);
        this.serverId = Objects.requireNonNull(serverId);
        this.serverName = serverName == null || serverName.isEmpty() ? "网易服务器" : serverName;
        this.serverHost = Objects.requireNonNull(serverHost);
        this.serverPort = serverPort;
        this.roleName = Objects.requireNonNull(roleName);
        this.uuid = UUID.nameUUIDFromBytes((session.userId + ":" + roleName).getBytes(StandardCharsets.UTF_8));
    }

    public NetEaseClient.Session getSession() {
        return session;
    }

    public String getServerId() {
        return serverId;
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
                    try {
                        NetEaseClient.Session refreshed = NetEaseClient.refreshSession(session);
                        replaceSession(refreshed);
                        lastRefreshTime = now;
                    } catch (NetEaseClient.LoginExpiredException e) {
                        Logging.LOG.log(Level.WARNING, "NetEase login expired, trying to restore from Sauth", e);
                        try {
                            NetEaseClient.Session restored = restoreSession();
                            replaceSession(restored);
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
                address = NetEaseProxy.get().start(new NetEaseProxy.Target(
                        session.userId, session.token, session.launcherVersion, serverId, serverName,
                        serverHost, serverPort, roleName, "{\"mods\":[]}"));
            }
            return new NetEaseAuthInfo(roleName, uuid, UUIDTypeAdapter.fromUUID(UUID.randomUUID()),
                    AuthInfo.USER_TYPE_MSA, "{}", address);
        } catch (AuthenticationException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new AuthenticationException("Unable to start the NetEase proxy", e);
        }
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
        private final String proxyAddress;

        NetEaseAuthInfo(String username, UUID uuid, String accessToken, String userType, String userProperties,
                        String proxyAddress) {
            super(username, uuid, accessToken, userType, userProperties);
            this.proxyAddress = proxyAddress;
        }

        @Override
        public String getServerIpOverride() {
            return proxyAddress;
        }
    }
}
