package com.tungsten.fclcore.auth.netease;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.tungsten.fclcore.util.Logging;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

/** Minimal X19 client for the account, server and role APIs needed by the 1.8.9 unboxed flow. */
public final class NetEaseClient {

    private static final String CORE = "https://x19obtcore.nie.netease.com:8443";
    private static final String GATEWAY = "https://x19apigatewayobt.nie.netease.com";
    private static final String MCL = "https://x19mclobt.nie.netease.com";
    private static final String MGB_SDK = "https://mgbsdk.matrix.netease.com";
    private static final String PATCH_LIST = "https://x19.update.netease.com/pl/x19_java_patchlist";
    private static final String AUTH_SERVERS = "https://x19.update.netease.com/authserver.list";
    private static final String CRC_SALT_URL = "http://191.40.41.220/api/crc_salt.txt";
    private static final String SERVICE = "https://service.mkey.163.com";
    private static final String MPAY_PROJECT = "aecfrxodyqaaaajp-g-x19";
    private static final String OPT_FIELDS = "nickname,avatar,realname_status,mobile_bind_status,mask_related_mobile,related_login_status";
    private static final String FALLBACK_LAUNCHER_VERSION = "1.15.37.26894";
    private static final Pattern PATCH_KEY = Pattern.compile("\"([0-9][0-9.]*)\"\\s*:");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static volatile String cachedLauncherVersion;
    private static final String MPAY_DEVICE_FILE = "netease-mpay-device.json";
    private static volatile MpayDevice cachedMpayDevice;
    private static volatile File cacheDirectory;
    private static volatile File mpayDeviceDirectory;

    private NetEaseClient() {
    }

    /** Root directory for the server resource-pack cache (set by the launcher before game start). */
    public static void setCacheDirectory(File directory) {
        cacheDirectory = directory;
    }

    public static File getCacheDirectory() {
        return cacheDirectory;
    }

    /** X19 mc_version_id from a Minecraft version name (e.g. 1.21.11 -> 1021011). */
    public static int mcVersionId(String version) {
        if (version == null) {
            return 0;
        }
        String value = version.trim();
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') {
                digits.append(c);
            } else {
                break;
            }
        }
        String[] parts = digits.toString().split("\\.");
        if (parts.length < 2) {
            return 0;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            int patch = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;
            return major * 1000000 + minor * 1000 + patch;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Extracts the server pack's .minecraft/mods jars into the two cache layouts the
     * Heypixel fingerprint builder reads: .game_cache/GameMods/[gameId] and
     * .game_cache/Game/[gameId]/.minecraft/mods. Returns the number of jars copied.
     */
    public static int extractServerMods(String gameId, File workDir) throws IOException {
        if (cacheDirectory == null) {
            throw new IOException("服务器资源包缓存目录未设置");
        }
        File pack = new File(new File(cacheDirectory, "netease-server-packs"), gameId + ".7z");
        if (!pack.isFile()) {
            return 0;
        }
        File shared = new File(workDir, ".game_cache/GameMods/" + gameId);
        File instance = new File(workDir, ".game_cache/Game/" + gameId + "/.minecraft/mods");
        File marker = new File(workDir, ".game_cache/.mods-" + gameId + ".marker");
        String fingerprint = pack.length() + ":" + pack.lastModified();
        if (marker.isFile() && shared.isDirectory() && instance.isDirectory()) {
            try {
                String[] parts = readText(marker).trim().split(":");
                if (parts.length >= 3 && (parts[0] + ":" + parts[1]).equals(fingerprint)) {
                    return Integer.parseInt(parts[2]);
                }
            } catch (Exception ignored) {
            }
        }
        if (!shared.isDirectory() && !shared.mkdirs()) {
            throw new IOException("无法创建 GameMods 目录");
        }
        if (!instance.isDirectory() && !instance.mkdirs()) {
            throw new IOException("无法创建 mods 目录");
        }
        int count = 0;
        try (SevenZFile archive = SevenZFile.builder().setFile(pack).get()) {
            SevenZArchiveEntry entry;
            while ((entry = archive.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                String lower = name.toLowerCase(Locale.ROOT);
                if (entry.isDirectory() || !lower.contains(".minecraft/mods/") || !lower.endsWith(".jar")) {
                    continue;
                }
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                File targetShared = new File(shared, fileName);
                File targetInstance = new File(instance, fileName);
                long expected = entry.getSize();
                if (targetShared.isFile() && targetInstance.isFile()
                        && (expected < 0 || (targetShared.length() == expected && targetInstance.length() == expected))) {
                    count++;
                    continue;
                }
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream input = archive.getInputStream(entry)) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = input.read(buffer)) > 0) {
                        bytes.write(buffer, 0, n);
                    }
                }
                writeFile(targetShared, bytes.toByteArray());
                writeFile(targetInstance, bytes.toByteArray());
                count++;
            }
        }
        try {
            writeText(marker, fingerprint + ":" + count);
        } catch (Exception ignored) {
        }
        return count;
    }

    private static void writeFile(File file, byte[] data) throws IOException {
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(data);
        }
    }

    /** Directory where the MPay device identity is persisted across launches. */
    public static void setMpayDeviceDirectory(File directory) {
        mpayDeviceDirectory = directory;
    }

    public static final class Session {
        public final String userId;
        public final String token;
        public final String accountName;
        public final String launcherVersion;
        public final String sauth;
        /** Optional extra tokens from the login response, tried only as fallbacks. */
        public final String accessToken;
        public final String sead;
        public final String mpayToken;
        /** Other account identifiers returned by authentication-otp, tried only as auth-id fallbacks. */
        public final String aid;
        public final String sdkUid;

        public Session(String userId, String token, String accountName, String launcherVersion) {
            this(userId, token, accountName, launcherVersion, "", "", "", "", "", "");
        }

        public Session(String userId, String token, String accountName, String launcherVersion, String sauth) {
            this(userId, token, accountName, launcherVersion, sauth, "", "", "", "", "");
        }

        public Session(String userId, String token, String accountName, String launcherVersion, String sauth,
                       String accessToken, String sead, String mpayToken) {
            this(userId, token, accountName, launcherVersion, sauth, accessToken, sead, mpayToken, "", "");
        }

        public Session(String userId, String token, String accountName, String launcherVersion, String sauth,
                       String accessToken, String sead, String mpayToken, String aid, String sdkUid) {
            this.userId = userId;
            this.token = token;
            this.accountName = accountName == null ? "" : accountName;
            this.launcherVersion = launcherVersion;
            this.sauth = sauth == null ? "" : sauth;
            this.accessToken = accessToken == null ? "" : accessToken;
            this.sead = sead == null ? "" : sead;
            this.mpayToken = mpayToken == null ? "" : mpayToken;
            this.aid = aid == null ? "" : aid;
            this.sdkUid = sdkUid == null ? "" : sdkUid;
        }
    }

    /** The stored X19 token can no longer be refreshed and the account must log in again. */
    public static final class LoginExpiredException extends IOException {
        public LoginExpiredException(String message) {
            super(message);
        }
    }

    public static final class MpayDevice {
        public final String id;
        public final String uniqueId;
        public final String key;

        MpayDevice(String id, String uniqueId, String key) {
            this.id = id;
            this.uniqueId = uniqueId;
            this.key = key;
        }
    }

    /** Result of requesting an SMS login code. */
    public static final class SmsRequest {
        public final boolean codeSent;
        public final String ticket;
        public final String smsContent;
        public final String smsNumber;
        public final String tips;
        public final String verifyUrl;

        private SmsRequest(boolean codeSent, String ticket, String smsContent,
                           String smsNumber, String tips, String verifyUrl) {
            this.codeSent = codeSent;
            this.ticket = ticket;
            this.smsContent = smsContent;
            this.smsNumber = smsNumber;
            this.tips = tips;
            this.verifyUrl = verifyUrl;
        }

        static SmsRequest codeSent() {
            return new SmsRequest(true, "", "", "", "", "");
        }

        static SmsRequest ticket(String ticket) {
            return new SmsRequest(false, ticket, "", "", "", "");
        }

        static SmsRequest upSms(String content, String number, String tips, String verifyUrl) {
            return new SmsRequest(false, "", content, number, tips, verifyUrl);
        }

        /** True when NetEase wants the account's phone to send an up-SMS (上行短信). */
        public boolean needsUpSms() {
            return smsContent != null && !smsContent.isEmpty()
                    && smsNumber != null && !smsNumber.isEmpty();
        }
    }

    public static final class Server {
        public final String id;
        public final String name;
        public final String summary;
        public final String online;

        Server(String id, String name, String summary, String online) {
            this.id = id;
            this.name = name;
            this.summary = summary;
            this.online = online;
        }

        @Override
        public String toString() {
            if (online == null || online.isEmpty() || "0".equals(online)) {
                return name;
            }
            return name + "  ·  " + online + " 人在线";
        }
    }

    public static final class ServerInfo {
        public final String name;
        public final Set<String> versions;
        public final String fallbackHost;
        public final int fallbackPort;

        ServerInfo(String name, Set<String> versions, String fallbackHost, int fallbackPort) {
            this.name = name;
            this.versions = versions;
            this.fallbackHost = fallbackHost;
            this.fallbackPort = fallbackPort;
        }
    }

    public static final class Endpoint {
        public final String host;
        public final int port;

        public Endpoint(String host, int port) {
            this.host = host;
            this.port = port;
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }

    public static String latestLauncherVersion() {
        String version = cachedLauncherVersion;
        if (version != null) {
            return version;
        }
        synchronized (NetEaseClient.class) {
            if (cachedLauncherVersion != null) {
                return cachedLauncherVersion;
            }
            try {
                String text = new String(get(PATCH_LIST, "WPFLauncher/0.0.0.0"), StandardCharsets.UTF_8);
                Matcher matcher = PATCH_KEY.matcher(text);
                String latest = null;
                while (matcher.find()) {
                    latest = matcher.group(1);
                }
                if (latest != null) {
                    cachedLauncherVersion = latest;
                    return latest;
                }
            } catch (Exception ignored) {
                // Fall back to the last known launcher version instead of making login impossible offline.
            }
            cachedLauncherVersion = FALLBACK_LAUNCHER_VERSION;
            return cachedLauncherVersion;
        }
    }

    /**
     * Fetches the launcher CRC salt that is currently accepted by the game auth servers. NetEase
     * rotates the salt with launcher updates, so it cannot be a compile-time constant. Returns
     * null when the endpoint is unavailable or returns an unexpected value; the proxy then falls
     * back to the static list in {@link NetEaseCrypto#CRC_SALT_CANDIDATES}.
     */
    public static String fetchCrcSalt() {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(CRC_SALT_URL).openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(6000);
            connection.setRequestProperty("User-Agent", "WPFLauncher/" + latestLauncherVersion());
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                return null;
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                byte[] chunk = new byte[512];
                int count;
                while ((count = input.read(chunk)) != -1) {
                    buffer.write(chunk, 0, count);
                    if (buffer.size() > 4096) {
                        return null;
                    }
                }
                String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8).trim();
                if (text.startsWith("{")) {
                    JsonObject json = JsonParser.parseString(text).getAsJsonObject();
                    text = string(json, "salt", string(json, "crcSalt", ""));
                }
                if (!isHex32(text)) {
                    return null;
                }
                String salt = text.toUpperCase(Locale.ROOT);
                Logging.LOG.log(Level.INFO, "NetEase salt fetched: " + salt.substring(0, 8) + "…");
                return salt;
            }
        } catch (Exception e) {
            Logging.LOG.log(Level.INFO, "NetEase salt endpoint unavailable: " + e.getMessage());
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static boolean isLoginExpiredResponse(JsonObject response) {
        int code = intValue(response.get("code"), 0);
        if (code == 10 || code == 22) {
            return true;
        }
        String message = string(response, "message", "");
        return message.contains("请先登录") || message.contains("登录已过期")
                || message.contains("账号被顶");
    }

    private static boolean isHex32(String value) {
        if (value == null || value.length() != 32) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f') && !(c >= 'A' && c <= 'F')) {
                return false;
            }
        }
        return true;
    }

    public static Session loginWithSauth(String rawInput) throws IOException {
        String launcherVersion = latestLauncherVersion();
        JsonObject cookie = parseSauth(rawInput);
        String loginChannel = string(cookie, "login_channel", "netease");
        String appChannel = string(cookie, "app_channel", "netease");
        if (string(cookie, "client_login_sn", "").isEmpty()) {
            cookie.addProperty("client_login_sn", randomHex(16).toUpperCase(Locale.ROOT));
        }
        if (string(cookie, "udid", "").isEmpty()) {
            cookie.addProperty("udid", "0000000000000000" + randomHex(8).toUpperCase(Locale.ROOT));
        }
        if (string(cookie, "mac_addr", "").isEmpty()) {
            cookie.addProperty("mac_addr", randomMac());
        }
        if (string(cookie, "disk", "").isEmpty()) {
            cookie.addProperty("disk", randomHex(8).toUpperCase(Locale.ROOT));
        }
        addCookieString(cookie, "gas_token", "");
        addCookieString(cookie, "extra_channel", "");
        addCookieString(cookie, "source_platform", "pc");
        addCookieString(cookie, "ip", "");
        addCookieString(cookie, "get_access_token", "1");
        if (!"netease".equals(loginChannel)) {
            uniSauth(cookie, launcherVersion);
        }

        String inner = cookie.toString();
        JsonObject loginRequest = new JsonObject();
        loginRequest.addProperty("sauth_json", inner);
        JsonObject loginResponse = postJson(CORE, "/login-otp", loginRequest.toString(), launcherVersion, null);
        checkSuccess(loginResponse, "login-otp");
        JsonObject otp = requireObject(loginResponse, "entity");
        String aid = scalar(otp.get("aid"), "");
        String otpToken = string(otp, "otp_token", "");
        int loginVerifyStatus = intValue(otp.get("verify_status"), 0);
        if (aid.isEmpty() || otpToken.isEmpty()) {
            throw new IOException("网易登录响应缺少 aid/otp_token");
        }
        Logging.LOG.log(Level.INFO, "NetEase login-otp: aid=" + aid + " verify_status=" + loginVerifyStatus
                + " lock_time=" + scalar(otp.get("lock_time"), ""));

        String udid = officialDeviceUdid(
                string(cookie, "udid", ""),
                string(cookie, "deviceid", ""),
                string(cookie, "sdkuid", ""));
        JsonObject device = new JsonObject();
        device.addProperty("os_name", "windows");
        device.addProperty("os_ver", "Microsoft Windows 11 专业版");
        device.addProperty("mac_addr", string(cookie, "mac_addr", randomMac()));
        device.addProperty("udid", udid);
        device.addProperty("app_ver", launcherVersion);
        device.addProperty("sdk_ver", "");
        device.addProperty("network", "");
        device.addProperty("disk", string(cookie, "disk", randomHex(8).toUpperCase(Locale.ROOT)));
        device.addProperty("is64bit", "1");
        device.addProperty("video_card1", "Microsoft Hyper-V 视频");
        device.addProperty("video_card2", "Microsoft Remote Display Adapter");
        device.addProperty("video_card3", "");
        device.addProperty("video_card4", "");
        device.addProperty("launcher_type", "PC_java");
        device.addProperty("pay_channel", appChannel);
        device.addProperty("dotnet_ver", "4.8.0");
        device.addProperty("cpu_type", "Intel(R) Core(TM) i9-14900KF");
        device.addProperty("ram_size", "8589934592");
        device.addProperty("device_width", "1920");
        device.addProperty("device_height", "1080");
        device.addProperty("os_detail", "10.0.22621");

        JsonObject version = new JsonObject();
        version.addProperty("version", launcherVersion);
        version.addProperty("launcher_md5", "");
        version.addProperty("updater_md5", "");
        JsonObject auth = new JsonObject();
        auth.addProperty("sa_data", device.toString());
        auth.addProperty("sauth_json", inner);
        auth.add("version", version);
        auth.addProperty("aid", aid);
        auth.addProperty("hasMessage", false);
        auth.addProperty("hasGmail", false);
        auth.addProperty("otp_token", otpToken);
        auth.addProperty("lock_time", 0);
        auth.addProperty("verify_status", loginVerifyStatus);
        auth.addProperty("is_register", true);

        byte[] encrypted = NetEaseCrypto.httpEncrypt(auth.toString().getBytes(StandardCharsets.UTF_8));
        byte[] responseBytes = postBytes(CORE, "/authentication-otp", encrypted, launcherVersion, null, "application/octet-stream");
        byte[] decrypted = NetEaseCrypto.httpDecrypt(responseBytes);
        JsonObject authResponse = JsonParser.parseString(new String(decrypted, StandardCharsets.UTF_8)).getAsJsonObject();
        checkSuccess(authResponse, "authentication-otp");
        JsonObject user = requireObject(authResponse, "entity");
        String userId = string(user, "entity_id", "");
        String token = string(user, "token", "");
        if (userId.isEmpty() || token.isEmpty()) {
            throw new IOException("网易登录响应缺少 entity_id/token");
        }
        String account = string(user, "account", "");
        String sead = string(user, "sead", "");
        String accessToken = string(user, "access_token", "");
        String mpayToken = string(cookie, "sessionid", "");
        String authAid = string(user, "aid", aid);
        String sdkUid = string(user, "sdkuid", "");
        Logging.LOG.log(Level.INFO, "NetEase auth-otp: entity_id=" + userId + " aid=" + authAid
                + " sdkuid=" + sdkUid + " is_register=" + scalar(user.get("is_register"), "")
                + " verify_status=" + scalar(user.get("verify_status"), "")
                + " hasMessage=" + scalar(user.get("hasMessage"), "")
                + " hasGmail=" + scalar(user.get("hasGmail"), "")
                + " env=" + scalar(user.get("env"), "")
                + " min_engine=" + scalar(user.get("min_engine_version"), "")
                + " min_patch=" + scalar(user.get("min_patch_version"), "")
                + " autopatch_len=" + (user.get("autopatch") == null ? 0 : user.get("autopatch").toString().length())
                + " token=" + token.length() + " sead=" + sead.length()
                + " access_token=" + accessToken.length() + " mpay=" + mpayToken.length()
                + " entity_fields=" + user.keySet());
        Session session = new Session(userId, token, account, launcherVersion, inner, accessToken, sead,
                mpayToken, authAid, sdkUid);
        try {
            interconnLoginStart(session);
        } catch (Exception ignored) {
            // The login-start notification is not required for a local proxy session.
        }
        return session;
    }

    private static void addCookieString(JsonObject cookie, String name, String value) {
        if (!cookie.has(name)) {
            cookie.addProperty(name, value);
        }
    }

    /**
     * Refreshes the stored X19 login token. The wrapper keeps sessions alive by calling
     * /authentication/update periodically; game authentication rejects a token that has been
     * left stale. The request body is encrypted, while the user-token signature is computed
     * over the plaintext JSON (as in the official client).
     */
    public static Session refreshSession(Session session) throws IOException {
        JsonObject request = new JsonObject();
        request.addProperty("entity_id", session.userId);
        request.addProperty("is_register", true);
        String plainBody = request.toString();
        String[] token = NetEaseCrypto.dynamicTokenHeaders("/authentication/update", plainBody,
                session.userId, session.token);
        Map<String, String> headers = new HashMap<>();
        headers.put("user-id", token[0]);
        headers.put("user-token", token[1]);
        byte[] encrypted = NetEaseCrypto.httpEncrypt(plainBody.getBytes(StandardCharsets.UTF_8));
        byte[] responseBytes = postBytes(CORE, "/authentication/update", encrypted,
                session.launcherVersion, headers, "application/json; charset=utf-8");
        JsonObject response = JsonParser.parseString(
                new String(NetEaseCrypto.httpDecrypt(responseBytes), StandardCharsets.UTF_8)).getAsJsonObject();
        if (isLoginExpiredResponse(response)) {
            throw new LoginExpiredException("网易登录已过期："
                    + string(response, "message", "请重新登录"));
        }
        checkSuccess(response, "续期登录");
        JsonObject entity = requireObject(response, "entity");
        String newToken = string(entity, "token", "");
        if (newToken.length() != 16 && !(newToken.length() == 32 && newToken.matches("[0-9a-fA-F]{32}"))) {
            throw new IOException("网易续期响应 token 长度异常");
        }
        if (!newToken.equals(session.token)) {
            Logging.LOG.log(Level.INFO, "NetEase login token refreshed");
        }
        return new Session(session.userId, newToken, session.accountName, session.launcherVersion,
                session.sauth, session.accessToken, session.sead, session.mpayToken, session.aid, session.sdkUid);
    }

    /** Logs in with a NetEase phone number or e-mail and password, then runs the normal X19 login. */
    public static Session loginWithCredentials(String account, String password) throws IOException {
        String username = account == null ? "" : account.trim();
        if (username.isEmpty()) {
            throw new IOException("请输入网易手机号或邮箱");
        }
        if (password == null || password.isEmpty()) {
            throw new IOException("请输入密码");
        }
        MpayDevice device = getMpayDevice();
        JsonObject user = isPhoneNumber(username)
                ? loginByPhonePassword(device, normalizePhone(username), password)
                : loginByEmailPassword(device, username, password);
        return completeMpayLogin(user, device);
    }

    /** Requests a login SMS for the given mainland China mobile number. */
    public static void sendLoginSmsCode(String phone) throws IOException {
        String normalized = requirePhone(phone);
        MpayDevice device = getMpayDevice();
        Map<String, String> form = mpayBaseParams(false);
        form.put("device_id", device.id);
        form.put("mobile", normalized);
        postForm(SERVICE + "/mpay/api/users/login/mobile/get_sms", form);
    }

    /**
     * Requests an SMS login. NetEase may answer with either a downlink code, an up-SMS
     * challenge (reply_sms: the user sends that content to that number and then confirms),
     * or a ticket when an earlier up-SMS already passed.
     */
    public static SmsRequest requestLoginSms(String phone) throws IOException {
        String normalized = requirePhone(phone);
        MpayDevice device = getMpayDevice();
        Map<String, String> form = mpayBaseParams(false);
        form.put("device_id", device.id);
        form.put("mobile", normalized);
        RawResponse response = postFormRaw(
                SERVICE + "/mpay/api/users/login/mobile/get_sms", form);
        JsonObject json = parseObjectQuietly(response.body);
        if (response.code >= 200 && response.code < 300) {
            String ticket = string(json, "ticket", "");
            if (!ticket.isEmpty()) {
                Logging.LOG.log(Level.INFO, "NetEase get_sms returned ticket");
                return SmsRequest.ticket(ticket);
            }
            Logging.LOG.log(Level.INFO, "NetEase get_sms sent a code");
            return SmsRequest.codeSent();
        }
        String reason = string(json, "reason", string(json, "message", ""));
        JsonElement reply = json.get("reply_sms");
        if (reply != null && reply.isJsonObject()) {
            JsonObject replyObject = reply.getAsJsonObject();
            String content = string(replyObject, "content", "");
            String number = string(replyObject, "number", "");
            String tips = string(replyObject, "tips", reason);
            String verifyUrl = string(json, "verify_url", string(replyObject, "verify_url", ""));
            if (!content.isEmpty() && !number.isEmpty()) {
                Logging.LOG.log(Level.INFO, "NetEase get_sms requires up-SMS: content=" + content
                        + " number=" + number + " code=" + intValue(json.get("code"), response.code));
                return SmsRequest.upSms(content, number, tips, verifyUrl);
            }
        }
        throw new IOException("发送验证码失败：" + (reason.isEmpty() ? "HTTP " + response.code : reason));
    }

    /** Confirms that the user sent the up-SMS; returns the game Session once NetEase has received it. */
    public static Session confirmLoginSmsUp(String phone, String upContent) throws IOException {
        String normalized = requirePhone(phone);
        if (upContent == null || upContent.trim().isEmpty()) {
            throw new IOException("缺少短信验证内容");
        }
        MpayDevice device = getMpayDevice();
        IOException lastError = null;
        for (int attempt = 0; attempt < 6; attempt++) {
            Map<String, String> form = mpayBaseParams(false);
            form.put("device_id", device.id);
            form.put("mobile", normalized);
            form.put("smscode", "");
            form.put("up_content", upContent.trim());
            RawResponse response = postFormRaw(
                    SERVICE + "/mpay/api/users/login/mobile/verify_sms", form);
            JsonObject json = parseObjectQuietly(response.body);
            String ticket = string(json, "ticket", "");
            if (response.code >= 200 && response.code < 300 && !ticket.isEmpty()) {
                Logging.LOG.log(Level.INFO, "NetEase up-SMS confirmed on attempt " + (attempt + 1));
                JsonObject user = finishPhoneLogin(device, normalized, ticket);
                return completeMpayLogin(user, device);
            }
            String reason = string(json, "reason", string(json, "message", ""));
            int code = intValue(json.get("code"), response.code);
            lastError = new IOException("短信上行验证未通过："
                    + (reason.isEmpty() ? "HTTP " + response.code : reason));
            // NetEase can take a few seconds to receive the user's SMS; retry before giving up.
            boolean retryable = response.code >= 200 && response.code < 300
                    || code == 1373
                    || reason.contains("未收到")
                    || reason.contains("请发送")
                    || reason.contains("稍后");
            if (!retryable || attempt == 5) {
                throw lastError;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("短信上行验证被中断", e);
            }
        }
        throw lastError == null ? new IOException("短信上行验证失败") : lastError;
    }

    /** Finishes a login for a ticket returned directly by get_sms (up-SMS already verified). */
    public static Session loginWithLoginSmsTicket(String phone, String ticket) throws IOException {
        String normalized = requirePhone(phone);
        if (ticket == null || ticket.trim().isEmpty()) {
            throw new IOException("无效的短信验证票据");
        }
        MpayDevice device = getMpayDevice();
        JsonObject user = finishPhoneLogin(device, normalized, ticket.trim());
        return completeMpayLogin(user, device);
    }

    /** Phone number + SMS code login. */
    public static Session loginWithPhoneSms(String phone, String code) throws IOException {
        String normalized = requirePhone(phone);
        if (code == null || code.trim().isEmpty()) {
            throw new IOException("请输入短信验证码");
        }
        MpayDevice device = getMpayDevice();
        Map<String, String> form = mpayBaseParams(false);
        form.put("device_id", device.id);
        form.put("mobile", normalized);
        form.put("smscode", code.trim());
        form.put("up_content", "");
        JsonObject verifyRoot = parseObject(postForm(
                SERVICE + "/mpay/api/users/login/mobile/verify_sms", form));
        JsonObject user = finishPhoneLogin(device, normalized, extractTicket(verifyRoot));
        return completeMpayLogin(user, device);
    }

    private static Session completeMpayLogin(JsonObject user, MpayDevice device) throws IOException {
        String userId = string(user, "id", "");
        String userToken = string(user, "token", "");
        if (userId.isEmpty() || userToken.isEmpty()) {
            throw new IOException("网易登录响应缺少用户信息");
        }

        JsonObject cookie = new JsonObject();
        cookie.addProperty("aim_info", "{\"aim\":\"127.0.0.1\",\"country\":\"CN\",\"tz\":\"+0800\",\"tzid\":\"\"}");
        cookie.addProperty("realname", "{\"realname_type\":2}");
        cookie.addProperty("gameid", "x19");
        cookie.addProperty("app_channel", "netease");
        cookie.addProperty("login_channel", "netease");
        cookie.addProperty("platform", "pc");
        cookie.addProperty("sdk_version", "4.2.0");
        cookie.addProperty("sdkuid", userId);
        cookie.addProperty("sessionid", userToken);
        cookie.addProperty("timestamp", "null");
        cookie.addProperty("userid", "null");
        cookie.addProperty("udid", NetEaseCrypto.randomAscii(16));
        cookie.addProperty("deviceid", device.id);
        cookie.addProperty("mac_addr", randomMac());
        cookie.addProperty("disk", randomHex(8).toUpperCase(Locale.ROOT));
        cookie.addProperty("client_login_sn", NetEaseCrypto.randomAscii(16));
        return loginWithSauth(cookie.toString());
    }

    private static MpayDevice getMpayDevice() throws IOException {
        MpayDevice existing = cachedMpayDevice;
        if (existing != null) {
            return existing;
        }
        synchronized (NetEaseClient.class) {
            if (cachedMpayDevice != null) {
                return cachedMpayDevice;
            }
            MpayDevice saved = loadMpayDevice();
            if (saved != null) {
                cachedMpayDevice = saved;
                return saved;
            }
            String uniqueId = UUID.randomUUID().toString().replace("-", "");
            Map<String, String> form = mpayBaseParams(false);
            form.put("unique_id", uniqueId);
            form.put("brand", "Microsoft");
            form.put("device_model", "pc_mode");
            form.put("device_name", "PC-" + NetEaseCrypto.randomAscii(12));
            form.put("device_type", "Computer");
            form.put("init_urs_device", "0");
            form.put("mac", randomMac());
            form.put("resolution", "1920x1080");
            form.put("system_name", "windows");
            form.put("system_version", "10.0.22621");
            JsonObject root = parseObject(postForm(SERVICE + "/mpay/games/" + MPAY_PROJECT + "/devices", form));
            JsonElement element = root.get("device");
            if (element == null || !element.isJsonObject()) {
                throw new IOException("网易设备注册响应缺少 device");
            }
            JsonObject device = element.getAsJsonObject();
            String id = string(device, "id", "");
            String key = string(device, "key", "");
            if (id.isEmpty() || key.isEmpty()) {
                throw new IOException("网易设备注册响应缺少 id/key");
            }
            MpayDevice mpayDevice = new MpayDevice(id, uniqueId, key);
            cachedMpayDevice = mpayDevice;
            saveMpayDevice(mpayDevice);
            return mpayDevice;
        }
    }

    /** Loads the MPay device saved by an earlier launch, or null when there is none yet. */
    private static MpayDevice loadMpayDevice() {
        File directory = mpayDeviceDirectory;
        if (directory == null) {
            return null;
        }
        File file = new File(directory, MPAY_DEVICE_FILE);
        if (!file.isFile()) {
            return null;
        }
        try (InputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            JsonObject object = JsonParser.parseString(
                    new String(output.toByteArray(), StandardCharsets.UTF_8)).getAsJsonObject();
            String id = string(object, "id", "");
            String uniqueId = string(object, "unique_id", "");
            String key = string(object, "key", "");
            if (!id.isEmpty() && !uniqueId.isEmpty() && !key.isEmpty()) {
                return new MpayDevice(id, uniqueId, key);
            }
        } catch (Exception e) {
            Logging.LOG.log(Level.WARNING, "读取网易 MPay 设备失败，重新注册设备", e);
        }
        return null;
    }

    /** Persists the MPay device so NetEase sees the same device after the app restarts. */
    private static void saveMpayDevice(MpayDevice device) {
        File directory = mpayDeviceDirectory;
        if (directory == null) {
            return;
        }
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("无法创建网易 MPay 设备缓存目录：" + directory);
            }
            JsonObject object = new JsonObject();
            object.addProperty("id", device.id);
            object.addProperty("unique_id", device.uniqueId);
            object.addProperty("key", device.key);
            try (OutputStream output = new FileOutputStream(new File(directory, MPAY_DEVICE_FILE))) {
                output.write(object.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Logging.LOG.log(Level.WARNING, "保存网易 MPay 设备失败", e);
        }
    }

    private static JsonObject loginByEmailPassword(MpayDevice device, String email, String password) throws IOException {
        JsonObject parameters = new JsonObject();
        parameters.addProperty("password", NetEaseCrypto.md5Hex(password));
        parameters.addProperty("unique_id", device.uniqueId);
        parameters.addProperty("username", email);
        Map<String, String> form = mpayBaseParams(false);
        form.put("opt_fields", OPT_FIELDS);
        form.put("params", NetEaseCrypto.aesEcbPkcs5Hex(parameters.toString(), device.key));
        form.put("un", base64(email));
        JsonObject root = parseObject(postForm(
                SERVICE + "/mpay/games/" + MPAY_PROJECT + "/devices/" + device.id + "/users", form));
        return requireUser(root);
    }

    private static JsonObject loginByPhonePassword(MpayDevice device, String phone, String password) throws IOException {
        String encodedPhone = urlEncode(base64(phone));
        Map<String, String> form = mpayBaseParams(true);
        form.put("device_id", device.id);
        form.put("login_for", "1");
        form.put("mobile", phone);
        form.put("opt_fields", OPT_FIELDS);
        form.put("password", NetEaseCrypto.md5Hex(password));
        form.put("up_content", "");
        long now = System.currentTimeMillis();
        form.put("transid", device.uniqueId + "_" + now + "_100022997");
        form.put("uni_transaction_id", device.uniqueId + "_" + now + "_100023001");
        form.put("urs_udid", device.uniqueId);
        JsonObject verifyRoot = parseObject(postForm(
                SERVICE + "/mpay/api/users/login/mobile/verify_pwd?un=" + encodedPhone, form));
        if (verifyRoot.has("user") && verifyRoot.get("user").isJsonObject()) {
            return requireUser(verifyRoot);
        }
        return finishPhoneLogin(device, phone, extractTicket(verifyRoot));
    }

    private static JsonObject finishPhoneLogin(MpayDevice device, String phone, String ticket) throws IOException {
        Map<String, String> finish = mpayBaseParams(false);
        finish.put("device_id", device.id);
        finish.put("opt_fields", OPT_FIELDS);
        finish.put("ticket", ticket);
        JsonObject finishRoot = parseObject(postForm(
                SERVICE + "/mpay/api/users/login/mobile/finish?un=" + urlEncode(base64(phone)), finish));
        return requireUser(finishRoot);
    }

    private static String extractTicket(JsonObject root) throws IOException {
        String ticket = string(root, "ticket", "");
        if (ticket.isEmpty() && root.has("entity") && root.get("entity").isJsonObject()) {
            ticket = string(root.getAsJsonObject("entity"), "ticket", "");
        }
        if (ticket.isEmpty()) {
            throw new IOException("网易手机号登录响应缺少 ticket");
        }
        return ticket;
    }

    private static JsonObject requireUser(JsonObject root) throws IOException {
        JsonElement user = root.get("user");
        if (user != null && user.isJsonObject()) {
            return user.getAsJsonObject();
        }
        if (root.has("id") && root.has("token")) {
            return root;
        }
        JsonElement entity = root.get("entity");
        if (entity != null && entity.isJsonObject()) {
            JsonObject object = entity.getAsJsonObject();
            JsonElement nested = object.get("user");
            if (nested != null && nested.isJsonObject()) {
                return nested.getAsJsonObject();
            }
            if (object.has("id") && object.has("token")) {
                return object;
            }
        }
        throw new IOException("网易登录响应缺少 user");
    }

    private static Map<String, String> mpayBaseParams(boolean phoneVerify) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("app_channel", "netease");
        params.put("app_mode", "2");
        params.put("app_type", "games");
        params.put("arch", "win_x64");
        params.put("cv", "c4.2.0");
        params.put("mcount_app_key", "EEkEEXLymcNjM42yLY3Bn6AO15aGy4yq");
        params.put("mcount_transaction_id", phoneVerify ? "3" : "0");
        params.put("process_id", "5555");
        params.put("sv", "10.0.22621");
        params.put("updater_cv", "c1.0.0");
        params.put("game_id", MPAY_PROJECT);
        params.put("gv", latestLauncherVersion());
        return params;
    }

    private static String requirePhone(String value) throws IOException {
        String normalized = normalizePhone(value);
        if (!normalized.matches("1\\d{10}")) {
            throw new IOException("请输入正确的手机号");
        }
        return normalized;
    }

    public static boolean isPhoneLogin(String value) {
        return isPhoneNumber(value);
    }

    private static boolean isPhoneNumber(String value) {
        String normalized = normalizePhone(value);
        return normalized.matches("1\\d{10}");
    }

    private static String normalizePhone(String value) {
        String result = value == null ? "" : value.trim().replace(" ", "").replace("-", "");
        if (result.startsWith("+86")) {
            result = result.substring(3);
        } else if (result.startsWith("86") && result.length() == 13) {
            result = result.substring(2);
        }
        return result;
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomMac() {
        byte[] bytes = new byte[6];
        SECURE_RANDOM.nextBytes(bytes);
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) {
                builder.append(':');
            }
            builder.append(String.format(Locale.ROOT, "%02X", bytes[i] & 0xFF));
        }
        return builder.toString();
    }

    private static String randomHex(int length) {
        String alphabet = "0123456789ABCDEF";
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(alphabet.charAt(SECURE_RANDOM.nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    private static String officialDeviceUdid(String cookieUdid, String deviceId, String sdkUid) {
        if (cookieUdid.startsWith("0000000000000000") && cookieUdid.length() <= 32) {
            return cookieUdid;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((cookieUdid + "|" + deviceId + "|" + sdkUid)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder suffix = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                suffix.append(String.format(Locale.ROOT, "%02X", hash[i] & 0xFF));
            }
            return "0000000000000000" + suffix;
        } catch (Exception e) {
            return "0000000000000000" + randomHex(8).toUpperCase(Locale.ROOT);
        }
    }

    private static byte[] postForm(String url, Map<String, String> parameters) throws IOException {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            if (builder.length() > 0) {
                builder.append('&');
            }
            builder.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        byte[] body = builder.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = open(url, latestLauncherVersion(), null);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body);
        }
        return readResponse(connection, url);
    }

    private static final class RawResponse {
        final int code;
        final byte[] body;

        RawResponse(int code, byte[] body) {
            this.code = code;
            this.body = body;
        }
    }

    /** Posts a form and returns the status/body without throwing on non-2xx responses. */
    private static RawResponse postFormRaw(String url, Map<String, String> parameters) throws IOException {
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            if (builder.length() > 0) {
                builder.append('&');
            }
            builder.append(urlEncode(entry.getKey())).append('=').append(urlEncode(entry.getValue()));
        }
        byte[] body = builder.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = open(url, latestLauncherVersion(), null);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body);
        }
        int code = connection.getResponseCode();
        InputStream input = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (input != null) {
            try (InputStream stream = input) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    bytes.write(buffer, 0, count);
                }
            }
        }
        connection.disconnect();
        return new RawResponse(code, bytes.toByteArray());
    }

    private static JsonObject parseObjectQuietly(byte[] bytes) {
        try {
            return parseObject(bytes);
        } catch (IOException e) {
            return new JsonObject();
        }
    }

    private static JsonObject parseObject(byte[] bytes) throws IOException {
        try {
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (Exception e) {
            throw new IOException("网易接口返回了非 JSON 内容", e);
        }
    }

    private static void uniSauth(JsonObject cookie, String launcherVersion) throws IOException {
        JsonObject body = cookie.deepCopy();
        body.addProperty("client_login_sn", NetEaseCrypto.randomAscii(16));
        JsonObject response = postJson(MGB_SDK, "/x19/sdk/uni_sauth", body.toString(), launcherVersion, null);
        JsonElement code = response.get("code");
        if (code == null || !"200".equals(scalar(code, ""))) {
            String message = string(response, "msg", string(response, "status", "未知错误"));
            throw new IOException("网易 SDK 登录失败：" + message);
        }
    }

    public static List<Server> searchServers(Session session, String keyword) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("is_has", false);
        body.addProperty("is_sync", 0);
        body.addProperty("item_type", 1);
        body.addProperty("keyword", keyword);
        body.addProperty("length", 24);
        body.addProperty("master_type_id", "2");
        body.addProperty("network_tag", false);
        body.addProperty("offset", 0);
        body.addProperty("order", 0);
        body.addProperty("secondary_type_id", "");
        body.addProperty("sort_type", 2);
        body.addProperty("year", 0);
        JsonObject response = postSigned(GATEWAY, "/item/query/search-by-keyword", body.toString(), session);
        checkSuccess(response, "搜索服务器");
        JsonArray entities = response.has("entities") && response.get("entities").isJsonArray()
                ? response.getAsJsonArray("entities")
                : new JsonArray();
        List<Server> result = new ArrayList<>();
        for (JsonElement element : entities) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            result.add(new Server(
                    string(item, "entity_id", ""),
                    string(item, "name", ""),
                    string(item, "brief_summary", ""),
                    scalar(item.get("online_count"), "")));
        }
        return result;
    }

    public static ServerInfo fetchServerInfo(Session session, String serverId) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("item_id", serverId);
        JsonObject response = postSigned(GATEWAY, "/item-details/get_v2", body.toString(), session);
        checkSuccess(response, "查询服务器");
        JsonObject entity = requireObject(response, "entity");
        Set<String> versions = new HashSet<>();
        JsonElement list = entity.get("mc_version_list");
        if (list != null && list.isJsonArray()) {
            for (JsonElement element : list.getAsJsonArray()) {
                if (element.isJsonObject()) {
                    String name = string(element.getAsJsonObject(), "name", "");
                    if (!name.isEmpty()) {
                        versions.add(name);
                    }
                }
            }
        }
        return new ServerInfo(
                string(entity, "name", ""),
                versions,
                string(entity, "server_address", ""),
                intValue(entity.get("server_port"), 0));
    }

    public static List<String> fetchRoles(Session session, String serverId) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("offset", 0);
        body.addProperty("length", 10);
        body.addProperty("user_id", session.userId);
        body.addProperty("game_id", serverId);
        body.addProperty("game_type", "2");
        JsonObject response = postSigned(GATEWAY, "/game-character/query/user-game-characters", body.toString(), session);
        checkSuccess(response, "查询角色");
        return extractNames(response, "name");
    }

    public static void createRole(Session session, String serverId, String name) throws IOException {
        String roleName = name == null ? "" : name.trim();
        if (roleName.isEmpty()) {
            throw new IOException("请输入角色名");
        }
        if (roleName.length() > 16) {
            throw new IOException("角色名不能超过 16 个字符");
        }
        JsonObject body = new JsonObject();
        body.addProperty("entity_id", "0");
        body.addProperty("game_id", serverId);
        body.addProperty("game_type", 2);
        body.addProperty("user_id", session.userId);
        body.addProperty("name", roleName);
        body.addProperty("create_time", 555555);
        JsonObject response = postSigned(GATEWAY, "/game-character", body.toString(), session);
        checkSuccess(response, "创建角色");
    }

    public static Endpoint fetchServerAddress(Session session, String serverId) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("item_id", serverId);
        JsonObject response = postSigned(GATEWAY, "/item-address/get", body.toString(), session);
        checkSuccess(response, "查询服务器地址");
        JsonObject entity = requireObject(response, "entity");
        String host = string(entity, "ip", "");
        int port = intValue(entity.get("port"), 0);
        if (host.isEmpty() || port <= 0) {
            throw new IOException("服务器未返回可用地址");
        }
        return new Endpoint(host, port);
    }

    public static List<Endpoint> fetchAuthServers() throws IOException {
        String text = new String(get(AUTH_SERVERS, "WPFLauncher/0.0.0.0"), StandardCharsets.UTF_8);
        JsonArray array = JsonParser.parseString(text).getAsJsonArray();
        List<Endpoint> result = new ArrayList<>();
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            String host = string(item, "IP", string(item, "ip", ""));
            int port = intValue(item.has("Port") ? item.get("Port") : item.get("port"), 0);
            if (!host.isEmpty() && port > 0) {
                result.add(new Endpoint(host, port));
            }
        }
        Collections.shuffle(result);
        return result;
    }

    /**
     * Fetches the game-auth item list and builds the same {"mods":[...]} string the official
     * launcher passes in the Yggdrasil join payload. The reference wrapper fetches this after
     * the game session starts and before the Yggdrasil handshake; an empty list can make the
     * server reject the session.
     */
    public static String fetchModsJson(Session session, int mcVersionId, int gameType, String gameId)
            throws IOException {
        File modsCache = modsCacheFile(mcVersionId, gameId);
        if (modsCache != null && modsCache.isFile()
                && System.currentTimeMillis() - modsCache.lastModified() < 6L * 60L * 60L * 1000L) {
            try {
                String cached = readText(modsCache);
                if (cached.contains("\"mods\"") && !cached.contains("\"mods\":[]")) {
                    Logging.LOG.log(Level.INFO, "NetEase mods from disk cache: " + cached.length() + " chars");
                    return cached;
                }
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase mods disk cache read failed", e);
            }
        }
        JsonObject query = new JsonObject();
        query.addProperty("mc_version_id", mcVersionId);
        query.addProperty("game_type", gameType);
        JsonObject response = postSigned(GATEWAY, "/game-auth-item-list/query/search-by-game",
                query.toString(), session);
        checkSuccess(response, "查询游戏资源");
        JsonElement entityElement = response.get("entity");
        if (entityElement == null || !entityElement.isJsonObject()) {
            Logging.LOG.log(Level.INFO, "NetEase mods: no entity");
            return "{\"mods\":[]}";
        }
        JsonElement iidElement = entityElement.getAsJsonObject().get("iid_list");
        if (iidElement == null || !iidElement.isJsonArray() || iidElement.getAsJsonArray().size() == 0) {
            Logging.LOG.log(Level.INFO, "NetEase mods: empty iid_list");
            return "{\"mods\":[]}";
        }
        JsonArray itemIds = new JsonArray();
        for (JsonElement iid : iidElement.getAsJsonArray()) {
            itemIds.add(iid);
        }
        JsonObject detailRequest = new JsonObject();
        detailRequest.add("item_id_list", itemIds);
        JsonObject detail = postSigned(GATEWAY, "/user-item-download-v2/get-list",
                detailRequest.toString(), session);
        checkSuccess(detail, "查询资源详情");
        JsonArray mods = new JsonArray();
        JsonElement entities = detail.get("entities");
        if (entities != null && entities.isJsonArray()) {
            for (JsonElement entity : entities.getAsJsonArray()) {
                if (!entity.isJsonObject()) {
                    continue;
                }
                JsonObject item = entity.getAsJsonObject();
                String itemId = scalar(item.get("item_id"), "");
                int mtypeid = intValue(item.get("mtypeid"), 0);
                JsonElement subEntities = item.get("sub_entities");
                if (subEntities == null || !subEntities.isJsonArray()) {
                    continue;
                }
                for (JsonElement subEntity : subEntities.getAsJsonArray()) {
                    if (!subEntity.isJsonObject()) {
                        continue;
                    }
                    String jarMd5 = scalar(subEntity.getAsJsonObject().get("jar_md5"), "");
                    String modPath = itemId + "@" + mtypeid + "@0.jar";
                    JsonObject mod = new JsonObject();
                    mod.addProperty("modPath", modPath);
                    mod.addProperty("name", "");
                    mod.addProperty("id", modPath);
                    mod.addProperty("iid", itemId);
                    mod.addProperty("md5", jarMd5.toUpperCase(Locale.ROOT));
                    mod.addProperty("version", "");
                    mods.add(mod);
                }
            }
        }
        // The join-server modInfo also contains the server resource pack's .minecraft/mods jars
        // (WtfNel ModInfoProvider step 2). The core item list alone is not enough.
        // If the pack is already cached, read it locally: the MCL metadata request can take
        // longer than the Minecraft connection timeout (it was observed timing out for 30s
        // and making the client fail with "Failed to connect ... Timed out").
        File packRoot = cacheDirectory == null ? null : new File(cacheDirectory, "netease-server-packs");
        File cachedPack = packRoot == null ? null : new File(packRoot, gameId + ".7z");
        File cachedPackMd5 = packRoot == null ? null : new File(packRoot, gameId + ".md5");
        if (cachedPack != null && cachedPack.isFile() && cachedPackMd5 != null && cachedPackMd5.isFile()) {
            try {
                List<JsonObject> serverMods = fetchServerMods("", readText(cachedPackMd5).trim(), gameId);
                for (JsonObject mod : serverMods) {
                    mods.add(mod);
                }
                Logging.LOG.log(Level.INFO, "NetEase server mods from cache: " + serverMods.size()
                        + " mod(s)");
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase server mods cache read failed: " + e.getMessage());
            }
        } else {
            try {
                JsonObject packQuery = new JsonObject();
                packQuery.addProperty("item_id", gameId);
                packQuery.addProperty("length", 0);
                packQuery.addProperty("offset", 0);
                JsonObject packResponse = postSigned(MCL, "/user-item-download-v2",
                        packQuery.toString(), session);
                checkSuccess(packResponse, "查询服务器客户端资源");
                JsonElement packEntity = packResponse.get("entity");
                if (packEntity != null && packEntity.isJsonObject()) {
                    JsonElement packSubs = packEntity.getAsJsonObject().get("sub_entities");
                    if (packSubs != null && packSubs.isJsonArray()) {
                        for (JsonElement packSub : packSubs.getAsJsonArray()) {
                            if (!packSub.isJsonObject()) {
                                continue;
                            }
                            JsonObject pack = packSub.getAsJsonObject();
                            String resUrl = scalar(pack.get("res_url"), "");
                            String resMd5 = scalar(pack.get("res_md5"), "");
                            if (resUrl.isEmpty()) {
                                continue;
                            }
                            List<JsonObject> serverMods = fetchServerMods(resUrl, resMd5, gameId);
                            for (JsonObject mod : serverMods) {
                                mods.add(mod);
                            }
                            Logging.LOG.log(Level.INFO, "NetEase server mods: " + serverMods.size()
                                    + " mod(s)");
                        }
                    }
                }
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase server mods fetch failed: " + e.getMessage());
            }
        }
        JsonObject result = new JsonObject();
        result.add("mods", mods);
        String modsJson = result.toString();
        Logging.LOG.log(Level.INFO, "NetEase mods: " + mods.size() + " mod(s), "
                + modsJson.length() + " chars");
        if (!mods.isEmpty() && modsCache != null) {
            try {
                writeText(modsCache, modsJson);
            } catch (Exception e) {
                Logging.LOG.log(Level.WARNING, "NetEase mods disk cache write failed", e);
            }
        }
        return modsJson;
    }

    private static File modsCacheFile(int mcVersionId, String gameId) {
        if (cacheDirectory == null) {
            return null;
        }
        return new File(cacheDirectory, "netease-mods-" + gameId + "-" + mcVersionId + ".json");
    }

    private static List<JsonObject> fetchServerMods(String resUrl, String resMd5, String gameId)
            throws IOException {
        if (cacheDirectory == null) {
            throw new IOException("服务器资源包缓存目录未设置");
        }
        File cacheRoot = new File(cacheDirectory, "netease-server-packs");
        if (!cacheRoot.isDirectory() && !cacheRoot.mkdirs()) {
            throw new IOException("无法创建服务器资源包缓存目录");
        }
        File packFile = new File(cacheRoot, gameId + ".7z");
        File md5File = new File(cacheRoot, gameId + ".md5");
        String wanted = resMd5 == null ? "" : resMd5.toLowerCase(Locale.ROOT);
        boolean reuse = packFile.isFile() && md5File.isFile()
                && wanted.equals(readText(md5File).trim().toLowerCase(Locale.ROOT));
        if (!reuse) {
            downloadServerPack(resUrl, packFile);
            if (!wanted.isEmpty() && !wanted.equals(md5Hex(packFile))) {
                throw new IOException("服务器资源包 MD5 不匹配");
            }
            writeText(md5File, wanted);
        }
        List<JsonObject> serverMods = new ArrayList<>();
        try (SevenZFile zf = SevenZFile.builder().setFile(packFile).get()) {
            SevenZArchiveEntry entry;
            while ((entry = zf.getNextEntry()) != null) {
                String name = entry.getName().replace('\\', '/');
                String lower = name.toLowerCase(Locale.ROOT);
                if (entry.isDirectory() || !lower.contains(".minecraft/mods/")
                        || !lower.endsWith(".jar")) {
                    continue;
                }
                MessageDigest digest = MessageDigest.getInstance("MD5");
                try (InputStream input = zf.getInputStream(entry)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) > 0) {
                        digest.update(buffer, 0, count);
                    }
                }
                String fileName = name.substring(name.lastIndexOf('/') + 1);
                JsonObject mod = new JsonObject();
                mod.addProperty("modPath", fileName);
                mod.addProperty("name", "");
                mod.addProperty("id", fileName);
                mod.addProperty("iid", fileName.contains("@")
                        ? fileName.substring(0, fileName.indexOf('@')) : fileName);
                mod.addProperty("md5", hex(digest.digest()).toUpperCase(Locale.ROOT));
                mod.addProperty("version", "");
                serverMods.add(mod);
            }
        } catch (Exception e) {
            throw new IOException("读取服务器资源包失败: " + e.getMessage(), e);
        }
        serverMods.sort(Comparator.comparing(o -> o.get("modPath").getAsString()));
        return serverMods;
    }

    private static void downloadServerPack(String url, File target) throws IOException {
        HttpURLConnection connection = null;
        File temp = new File(target.getAbsolutePath() + ".part");
        try {
            connection = open(url, latestLauncherVersion(), null);
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) > 0) {
                    output.write(buffer, 0, count);
                }
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("无法删除旧的服务器资源包");
        }
        if (!temp.renameTo(target)) {
            throw new IOException("无法保存服务器资源包");
        }
    }

    private static String readText(File file) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) > 0) {
                bytes.write(buffer, 0, count);
            }
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeText(File file, String text) throws IOException {
        try (OutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String md5Hex(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("MD5");
        } catch (Exception e) {
            throw new IOException(e);
        }
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) > 0) {
                digest.update(buffer, 0, count);
            }
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] data) {
        StringBuilder builder = new StringBuilder(data.length * 2);
        for (byte b : data) {
            builder.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return builder.toString();
    }

    private static List<String> extractNames(JsonObject response, String field) {
        JsonArray entities = response.has("entities") && response.get("entities").isJsonArray()
                ? response.getAsJsonArray("entities")
                : new JsonArray();
        List<String> result = new ArrayList<>();
        for (JsonElement element : entities) {
            if (element.isJsonObject()) {
                String name = string(element.getAsJsonObject(), field, "");
                if (!name.isEmpty()) {
                    result.add(name);
                }
            }
        }
        return result;
    }

    public static void interconnLoginStart(Session session) throws IOException {
        checkSuccess(postSigned(CORE, "/interconn/web/game-play-v2/login-start",
                "{\"strict_mode\":true}", session), "登录状态");
    }

    public static void interconnGameStart(Session session, String serverId) throws IOException {
        // The wrapper starts a new game session for every join: login-start, then start.
        // Calling only start after a token refresh makes the auth server reject the game
        // handshake even though the token itself is valid.
        interconnLoginStart(session);
        JsonObject body = new JsonObject();
        body.addProperty("game_id", serverId);
        body.addProperty("game_type", "2");
        body.addProperty("strict_mode", true);
        JsonArray itemList = new JsonArray();
        itemList.add("10000");
        body.add("item_list", itemList);
        JsonObject response = postSigned(CORE, "/interconn/web/game-play-v2/start", body.toString(), session);
        checkSuccess(response, "启动游戏会话");
        JsonElement entityElement = response.get("entity");
        if (entityElement != null && entityElement.isJsonObject()) {
            JsonObject entity = entityElement.getAsJsonObject();
            Logging.LOG.log(Level.INFO, "NetEase game session started: " + serverId
                    + ", is_anti_addiction=" + entity.get("is_anti_addiction")
                    + ", anti_addiction_info=" + entity.get("anti_addiction_info"));
        } else {
            Logging.LOG.log(Level.INFO, "NetEase game session started: " + serverId);
        }
    }

    private static JsonObject postSigned(String base, String path, String body, Session session) throws IOException {
        Map<String, String> headers = new HashMap<>();
        String[] token = NetEaseCrypto.dynamicTokenHeaders(path, body, session.userId, session.token);
        headers.put("user-id", token[0]);
        headers.put("user-token", token[1]);
        return postJson(base, path, body, session.launcherVersion, headers);
    }

    private static JsonObject postJson(String base, String path, String body, String launcherVersion,
                                       Map<String, String> extraHeaders) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        byte[] response = postBytes(base, path, bytes, launcherVersion, extraHeaders, "application/json");
        return JsonParser.parseString(new String(response, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static byte[] postBytes(String base, String path, byte[] body, String launcherVersion,
                                    Map<String, String> extraHeaders, String contentType) throws IOException {
        HttpURLConnection connection = open(base + path, launcherVersion, extraHeaders);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type", contentType);
        try (OutputStream output = connection.getOutputStream()) {
            output.write(body);
        }
        return readResponse(connection, base + path);
    }

    private static byte[] get(String url, String launcherVersion) throws IOException {
        HttpURLConnection connection = open(url, launcherVersion, null);
        connection.setRequestMethod("GET");
        return readResponse(connection, url);
    }

    private static HttpURLConnection open(String url, String launcherVersion, Map<String, String> headers)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", "WPFLauncher/" + launcherVersion);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }
        return connection;
    }

    private static byte[] readResponse(HttpURLConnection connection, String url) throws IOException {
        int code = connection.getResponseCode();
        InputStream input = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (input != null) {
            try (InputStream stream = input) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    bytes.write(buffer, 0, count);
                }
            }
        }
        connection.disconnect();
        byte[] body = bytes.toByteArray();
        if (code < 200 || code >= 300) {
            String message = new String(body, StandardCharsets.UTF_8);
            String detail = message;
            try {
                JsonObject error = JsonParser.parseString(message).getAsJsonObject();
                String reason = string(error, "reason", "");
                if (reason.isEmpty()) {
                    reason = string(error, "message", "");
                }
                if (!reason.isEmpty()) {
                    detail = reason;
                }
            } catch (Exception ignored) {
            }
            throw new IOException("网易接口请求失败（" + url + "），HTTP " + code
                    + (detail.isEmpty() ? "" : "：" + detail));
        }
        return body;
    }

    private static void checkSuccess(JsonObject response, String action) throws IOException {
        JsonElement code = response.get("code");
        if (code != null && intValue(code, 0) != 0) {
            String message = string(response, "message", "");
            if (message.isEmpty()) {
                message = string(response, "msg", "");
            }
            if (message.isEmpty()) {
                message = response.toString();
            }
            throw new IOException("网易接口返回错误（" + action + "）：" + message);
        }
    }

    private static JsonObject requireObject(JsonObject parent, String name) throws IOException {
        JsonElement element = parent.get(name);
        if (element == null || !element.isJsonObject()) {
            throw new IOException("网易接口响应缺少 " + name);
        }
        return element.getAsJsonObject();
    }

    private static JsonObject parseSauth(String rawInput) throws IOException {
        String raw = rawInput == null ? "" : rawInput.trim();
        if (raw.isEmpty()) {
            throw new IOException("请粘贴 Sauth/Cookie 数据");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (Exception e) {
            throw new IOException("Sauth/Cookie 不是合法 JSON", e);
        }
        JsonElement inner = parsed;
        if (parsed.isJsonObject() && parsed.getAsJsonObject().has("sauth_json")) {
            inner = parsed.getAsJsonObject().get("sauth_json");
        }
        for (int i = 0; i < 2 && inner != null && inner.isJsonPrimitive(); i++) {
            String text = inner.getAsString();
            if (!text.trim().startsWith("{") && !text.trim().startsWith("\"")) {
                break;
            }
            inner = JsonParser.parseString(text);
        }
        if (inner == null || !inner.isJsonObject()) {
            throw new IOException("Sauth/Cookie 中找不到 sauth_json");
        }
        JsonObject cookie = inner.getAsJsonObject();
        if (string(cookie, "sdkuid", "").isEmpty() || string(cookie, "sessionid", "").isEmpty()) {
            throw new IOException("Sauth/Cookie 缺少 sdkuid 或 sessionid");
        }
        addIfMissing(cookie, "gameid", "x19");
        addIfMissing(cookie, "login_channel", "netease");
        addIfMissing(cookie, "app_channel", "netease");
        addIfMissing(cookie, "platform", "pc");
        addIfMissing(cookie, "sdk_version", "4.2.0");
        if (string(cookie, "udid", "").isEmpty()) {
            cookie.addProperty("udid", NetEaseCrypto.randomAscii(16).toUpperCase());
        }
        if (string(cookie, "deviceid", "").isEmpty()) {
            cookie.addProperty("deviceid", NetEaseCrypto.randomAscii(13) + "-d");
        }
        addIfMissing(cookie, "aim_info", "{\"aim\":\"127.0.0.1\",\"country\":\"CN\",\"tz\":\"+0800\",\"tzid\":\"\"}");
        return cookie;
    }

    private static void addIfMissing(JsonObject object, String name, String value) {
        if (!object.has(name) || object.get(name).isJsonNull()) {
            object.addProperty(name, value);
        }
    }

    private static String string(JsonObject object, String name, String fallback) {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsString();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String scalar(JsonElement element, String fallback) {
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsString();
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int intValue(JsonElement element, int fallback) {
        if (element == null || element.isJsonNull()) {
            return fallback;
        }
        try {
            return element.getAsInt();
        } catch (Exception e) {
            try {
                return Integer.parseInt(element.getAsString().trim());
            } catch (Exception ignored) {
                return fallback;
            }
        }
    }
}
