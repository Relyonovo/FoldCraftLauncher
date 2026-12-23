package com.tungsten.fclcore.auth.netease;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.AssetFileDescriptor;

import com.google.gson.JsonObject;
import com.tungsten.fcl.FCLApp;
import com.tungsten.fclauncher.utils.FCLPath;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;

/**
 * Prepares the bundled bjdproxy (Codexus interceptor + Heypixel 1.21.11 protocol plugins) to run
 * inside the Minecraft JVM via -javaagent. Android does not allow the app to execve the bundled
 * java binary, and one process cannot host two JVMs, so the agent path is the only workable one.
 */
public final class BjdProxy {

    private static final String ASSET_NAME = "bjdproxy.jar";
    private static final Object LOCK = new Object();

    public static final class Prepared {
        public final String address;
        public final String javaAgent;

        Prepared(String address, String javaAgent) {
            this.address = address;
            this.javaAgent = javaAgent;
        }
    }

    private BjdProxy() {
    }

    public static Prepared prepare(String userId, String token, String launcherVersion,
                                   String serverId, String serverName, String serverHost, int serverPort,
                                   String roleName, String gameVersion, String modsJson, File workDir,
                                   String crcSalt) throws IOException {
        synchronized (LOCK) {
            Context context = FCLApp.getAppContext();
            File jar = new File(FCLPath.FILES_DIR, ASSET_NAME);
            ensureJar(context, jar);
            if (!workDir.isDirectory() && !workDir.mkdirs()) {
                throw new IOException("无法创建代理目录：" + workDir);
            }
            int port = findFreePort();

            JsonObject config = new JsonObject();
            config.addProperty("userId", userId);
            config.addProperty("token", token);
            config.addProperty("gameId", serverId);
            config.addProperty("gameVersion", gameVersion);
            config.addProperty("mods", modsJson);
            config.addProperty("roleName", roleName);
            config.addProperty("serverName", serverName);
            config.addProperty("host", serverHost);
            config.addProperty("port", serverPort);
            config.addProperty("listenPort", port);
            config.addProperty("crcSalt", crcSalt == null ? "" : crcSalt);
            config.addProperty("launcherVersion", launcherVersion == null ? "" : launcherVersion);
            File configFile = new File(workDir, "bjd-config.json");
            writeText(configFile, config.toString());

            String agent = "-javaagent:" + jar.getAbsolutePath() + "=" + configFile.getAbsolutePath();
            return new Prepared("127.0.0.1:" + port, agent);
        }
    }

    private static int findFreePort() throws IOException {
        IOException last = null;
        for (int port = 25566; port <= 35565; port++) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
                return port;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last == null ? new IOException("没有可用的本机端口") : last;
    }

    private static void ensureJar(Context context, File target) throws IOException {
        AssetManager assets = context.getAssets();
        long expected = -1;
        AssetFileDescriptor fd = null;
        try {
            fd = assets.openFd(ASSET_NAME);
            expected = fd.getLength();
        } catch (IOException ignored) {
        } finally {
            if (fd != null) {
                try {
                    fd.close();
                } catch (IOException ignored) {
                }
            }
        }
        if (target.isFile() && (expected < 0 || target.length() == expected)) {
            return;
        }
        File temp = new File(target.getAbsolutePath() + ".part");
        try (InputStream in = assets.open(ASSET_NAME);
             OutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[16384];
            int count;
            while ((count = in.read(buffer)) > 0) {
                out.write(buffer, 0, count);
            }
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("无法替换旧的 bjdproxy.jar");
        }
        if (!temp.renameTo(target)) {
            throw new IOException("无法保存 bjdproxy.jar");
        }
    }

    private static void writeText(File file, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
