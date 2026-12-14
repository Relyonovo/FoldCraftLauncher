package com.tungsten.fcl;

import android.hardware.HardwareBuffer;
import android.util.Log;

/**
 * ART 侧的零拷贝宿主：分配 HardwareBuffer、在后台线程把新帧的句柄经 Binder 发给 OBS。
 *
 * FCL 的游戏跑在独立的 Java VM（HotSpot）里，那里找不到 Android 类，所以缓冲的创建
 * 与发送都在这里做；与游戏侧只通过一个 mmap 文件交换指针与序号。
 */
public final class FclAhbHost {
    private static final String TAG = "FclAhbHost";
    public static final int WIDTH = 1280;
    public static final int HEIGHT = 720;

    private static boolean started;

    private FclAhbHost() {}

    private static native long nativeRegister(int slot, HardwareBuffer buffer);
    private static native long nativeSeq();
    private static native int nativeSlot();

    public static synchronized void start() {
        if (started)
            return;
        started = true;
        Thread t = new Thread(FclAhbHost::loop, "FclAhbHost");
        t.setDaemon(true);
        t.start();
    }

    private static void loop() {
        try {
            System.loadLibrary("fcl");
            HardwareBuffer[] buffers = new HardwareBuffer[2];
            for (int i = 0; i < buffers.length; i++) {
                // Java 的 HardwareBuffer 没有 USAGE_GPU_FRAMEBUFFER 常量，用 native 同名值 0x200。
                buffers[i] = HardwareBuffer.create(WIDTH, HEIGHT, HardwareBuffer.RGBA_8888, 1,
                        HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | 0x200L);
                nativeRegister(i, buffers[i]);
            }

            long lastSeq = 0;
            while (true) {
                long seq = nativeSeq();
                if (seq != lastSeq) {
                    lastSeq = seq;
                    int slot = nativeSlot() & 1;
                    FclObsBridge.sendFrame(buffers[slot], WIDTH, HEIGHT);
                }
                Thread.sleep(4);
            }
        } catch (Throwable t) {
            Log.w(TAG, "零拷贝宿主启动失败", t);
        }
    }
}
