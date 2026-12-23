package com.tungsten.fclcore.auth.netease;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.AssetFileDescriptor;

import com.google.gson.JsonObject;
import com.tungsten.fcl.FCLApp;
import com.tungsten.fclauncher.utils.FCLPath;
import com.tungsten.fclcore.util.Logging;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.logging.Level;

/**
 * Starts the bundled bjdproxy JVM (Codexus interceptor + Heypixel 1.21.11 protocol plugins) for
 * one NetEase server session. The child process binds 127.0.0.1 and prints BJD_PROXY_PORT.
 */
public final class BjdProxy {

    private static final String ASSET_NAME = "bjdproxy.jar";
    private static final Object LOCK = new Object();
    private static Process current;

    private BjdProxy() {
    }

    public static String start(String userId, String token, String launcherVersion,
                               String serverId, String serverName, String serverHost, int serverPort,
                               String roleName, String gameVersion, String modsJson, File workDir,
                               String crcSalt) throws IOException {
        synchronized (LOCK) {
            stopLocked();
            Context context = FCLApp.getAppContext();
            File jar = new File(FCLPath.FILES_DIR, ASSET_NAME);
            ensureJar(context, jar);
            File javaExe = findJava();
            if (!workDir.isDirectory() && !workDir.mkdirs()) {
                throw new IOException("无法创建代理目录：" + workDir);
            }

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
            config.addProperty("listenPort", 25566);
            config.addProperty("crcSalt", crcSalt == null ? "" : crcSalt);
            config.addProperty("launcherVersion", launcherVersion == null ? "" : launcherVersion);
            File configFile = new File(workDir, "bjd-config.json");
            writeText(configFile, config.toString());

            ProcessBuilder builder = new ProcessBuilder(javaExe.getAbsolutePath(), "-cp",
                    jar.getAbsolutePath(), "bjd.Main", configFile.getAbsolutePath());
            builder.directory(workDir);
            builder.redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            String javaHome = javaExe.getParentFile().getParentFile().getAbsolutePath();
            env.put("JAVA_HOME", javaHome);
            env.put("HOME", FCLPath.FILES_DIR);
            env.put("TMPDIR", context.getCacheDir().getAbsolutePath());
            String oldPath = env.get("PATH");
            env.put("PATH", javaHome + "/bin" + (oldPath == null || oldPath.isEmpty() ? "" : ":" + oldPath));
            String oldLd = env.get("LD_LIBRARY_PATH");
            StringBuilder ld = new StringBuilder();
            ld.append(javaHome).append("/lib:").append(javaHome).append("/lib/server:");
            ld.append(FCLPath.JNA_PATH).append(':').append(context.getApplicationInfo().nativeLibraryDir);
            if (oldLd != null && !oldLd.isEmpty()) {
                ld.append(':').append(oldLd);
            }
            env.put("LD_LIBRARY_PATH", ld.toString());

            Logging.LOG.log(Level.INFO, "BJD proxy: starting " + javaExe + " (gameVersion " + gameVersion
                    + ", server " + serverHost + ":" + serverPort + ")");
            final Process process = builder.start();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            FileOutputStream logStream = null;
            try {
                logStream = new FileOutputStream(new File(workDir, "bjd-proxy.log"), false);
            } catch (IOException ignored) {
            }
            final FileOutputStream logOut = logStream;
            Thread reader = new Thread(() -> {
                byte[] buffer = new byte[4096];
                try (InputStream in = process.getInputStream()) {
                    int count;
                    while ((count = in.read(buffer)) > 0) {
                        synchronized (output) {
                            output.write(buffer, 0, count);
                            if (logOut != null) {
                                try {
                                    logOut.write(buffer, 0, count);
                                    logOut.flush();
                                } catch (IOException ignored) {
                                }
                            }
                            output.notifyAll();
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    if (logOut != null) {
                        try {
                            logOut.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
            }, "bjdproxy-log");
            reader.setDaemon(true);
            reader.start();

            long deadline = System.currentTimeMillis() + 120_000L;
            String address = null;
            while (System.currentTimeMillis() < deadline) {
                synchronized (output) {
                    String text = output.toString(StandardCharsets.UTF_8.name());
                    int index = text.indexOf("BJD_PROXY_PORT=");
                    if (index >= 0) {
                        int end = text.indexOf('\n', index);
                        if (end > index) {
                            String port = text.substring(index + "BJD_PROXY_PORT=".length(), end).trim();
                            try {
                                address = "127.0.0.1:" + Integer.parseInt(port);
                            } catch (NumberFormatException ignored) {
                            }
                            if (address != null) {
                                break;
                            }
                        }
                    }
                    try {
                        output.wait(1000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (!process.isAlive()) {
                    break;
                }
            }
            if (address == null) {
                StringBuilder detail = new StringBuilder();
                synchronized (output) {
                    detail.append(output.toString(StandardCharsets.UTF_8.name()));
                }
                stopProcess(process);
                throw new IOException("布吉岛代理启动失败：" + tail(detail.toString(), 800));
            }
            current = process;
            Logging.LOG.log(Level.INFO, "BJD proxy: listening on " + address);
            return address;
        }
    }

    public static boolean isRunning() {
        synchronized (LOCK) {
            return current != null && current.isAlive();
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        if (current != null) {
            stopProcess(current);
            current = null;
        }
    }

    private static void stopProcess(Process process) {
        try {
            process.destroy();
            if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static File findJava() throws IOException {
        File[] candidates = {
                new File(FCLPath.JAVA_25_PATH, "bin/java"),
                new File(FCLPath.JAVA_21_PATH, "bin/java")
        };
        for (File candidate : candidates) {
            if (candidate.isFile()) {
                return candidate;
            }
        }
        throw new IOException("未找到可用的 Java 运行时（需要 25）");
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

    private static String tail(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(trimmed.length() - max);
    }
}
