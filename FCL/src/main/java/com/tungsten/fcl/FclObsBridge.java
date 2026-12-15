package com.tungsten.fcl;

import android.content.Context;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

/**
 * 零拷贝帧的发送端：把 AHardwareBuffer（以及可选的 GPU fence）通过 Binder（ContentProvider.call）
 * 交给 OBS。
 *
 * 不走 unix socket —— Android 的 SELinux 会拒绝跨应用连抽象 unix socket（EACCES）。
 */
public final class FclObsBridge {
    private static final String TAG = "FclObsBridge";
    private static final Uri URI = Uri.parse("content://com.obsproject.studio.fclcapture");
    private static long lastErrorLog;
    private static String sentOnce;

    private static void writeFile(String line) {
        try (java.io.FileWriter fw = new java.io.FileWriter(
                "/storage/emulated/0/FCL/obs_bridge.log", true)) {
            fw.write(line + System.lineSeparator());
        } catch (Throwable ignored) {
        }
    }

    private FclObsBridge() {}

    public static void sendFrame(HardwareBuffer buffer, int width, int height,
            ParcelFileDescriptor fence) {
        if (buffer == null || width <= 0 || height <= 0)
            return;
        try {
            Context ctx = FCLApp.getAppContext();
            Bundle extras = new Bundle();
            extras.putParcelable("buffer", buffer);
            extras.putInt("width", width);
            extras.putInt("height", height);
            if (fence != null)
                extras.putParcelable("fence", fence);
            ctx.getContentResolver().call(URI, "frame", null, extras);
            if (!"1".equals(sentOnce)) {
                sentOnce = "1";
                writeFile("发送成功：ContentResolver.call 返回");
            }
        } catch (Throwable t) {
            long now = System.currentTimeMillis();
            if (now - lastErrorLog > 5000) {
                lastErrorLog = now;
                Log.w(TAG, "向 OBS 发送帧失败", t);
                writeFile("发送失败：" + t);
            }
        }
    }
}
