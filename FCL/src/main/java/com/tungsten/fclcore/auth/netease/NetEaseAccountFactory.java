package com.tungsten.fclcore.auth.netease;

import com.tungsten.fclcore.auth.AccountFactory;
import com.tungsten.fclcore.auth.AuthenticationException;
import com.tungsten.fclcore.auth.CharacterSelector;

import java.util.Map;

public final class NetEaseAccountFactory extends AccountFactory<NetEaseAccount> {

    @Override
    public AccountLoginType getLoginType() {
        return AccountLoginType.NONE;
    }

    @Override
    public NetEaseAccount create(CharacterSelector selector, String username, String password,
                                 ProgressCallback progressCallback, Object additionalData) throws AuthenticationException {
        throw new UnsupportedOperationException("Use the NetEase account dialog");
    }

    @Override
    public NetEaseAccount fromStorage(Map<Object, Object> storage) {
        String userId = value(storage, "userId");
        String token = value(storage, "token");
        String serverId = value(storage, "serverId");
        String serverName = value(storage, "serverName");
        String serverHost = value(storage, "serverHost");
        String roleName = value(storage, "roleName");
        int serverPort = 0;
        Object portValue = storage.get("serverPort");
        if (portValue instanceof Number) {
            serverPort = ((Number) portValue).intValue();
        } else {
            try {
                serverPort = Integer.parseInt(value(storage, "serverPort"));
            } catch (NumberFormatException ignored) {
            }
        }
        if (userId.isEmpty() || token.isEmpty() || serverId.isEmpty() || serverHost.isEmpty()
                || roleName.isEmpty() || serverPort <= 0) {
            throw new IllegalArgumentException("Broken NetEase account data");
        }
        String launcherVersion = value(storage, "launcherVersion");
        if (launcherVersion.isEmpty()) {
            launcherVersion = NetEaseClient.latestLauncherVersion();
        }
        NetEaseClient.Session session = new NetEaseClient.Session(userId, token,
                value(storage, "accountName"), launcherVersion, value(storage, "sauth"));
        String gameVersion = value(storage, "gameVersion");
        return new NetEaseAccount(session, serverId, serverName, serverHost, serverPort, roleName,
                gameVersion.isEmpty() ? "1.8.9" : gameVersion);
    }

    private static String value(Map<Object, Object> storage, String key) {
        Object value = storage.get(key);
        return value == null ? "" : String.valueOf(value);
    }
}
