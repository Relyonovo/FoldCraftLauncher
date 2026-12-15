package com.tungsten.fcl;

import android.hardware.HardwareBuffer;
import android.os.ParcelFileDescriptor;
import android.util.Log;

/**
 * ART 侧的零拷贝宿主：按游戏侧要求的尺寸分配 HardwareBuffer，在后台线程把新帧的
 * 句柄（和 GPU fence）经 Binder 发给 OBS。
 *
 * FCL 的游戏跑在独立的 Java VM（HotSpot）里，那里找不到 Android 类，所以缓冲的创建
 * 与发送都在这里做；与游戏侧只通过一个 mmap 文件交换指针、尺寸与序号。
 */
public final class FclAhbHost {
    private static final String TAG = "FclAhbHost";
    private static final int SLOT_COUNT = 3;

    private static boolean started;

    private static native int nativeBeginRealloc();
    private static native long nativeRegister(int slot, HardwareBuffer buffer);
    private static native long nativePublish(int width, int height);
    private static native int nativeWantW();
    private static native int nativeWantH();
    private static native long nativeWaitFrame(long lastSeq);
    private static native long nativeSeq();
    private static native int nativeSlot();
    private static native int nativeTakeFence(int slot);
    private static native void nativeResetSession();
    private static native void nativeCloseFd(int fd);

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
            /* 清掉上次会话留下的 seq/指针：否则开机就会把旧缓冲当新帧发出去（那帧没有 fence）。 */
            nativeResetSession();
            HardwareBuffer[] buffers = null;
            int aw = 0, ah = 0;
            long lastSeq = 0;
            while (true) {
                /* 游戏侧把 OBS 要的采集尺寸写进 IPC；变了就重新分配。 */
                final int ww = nativeWantW();
                final int wh = nativeWantH();
                if (ww > 0 && wh > 0 && (buffers == null || ww != aw || wh != ah)) {
                    nativeBeginRealloc();
                    HardwareBuffer[] next = new HardwareBuffer[SLOT_COUNT];
                    for (int i = 0; i < SLOT_COUNT; i++) {
                        /* 0x200 = AHardwareBuffer_UsageFlags.GPU_FRAMEBUFFER（Java 侧没有这个常量） */
                        next[i] = HardwareBuffer.create(ww, wh, HardwareBuffer.RGBA_8888, 1,
                                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | 0x200);
                        nativeRegister(i, next[i]);
                    }
                    nativePublish(ww, wh);
                    buffers = next;
                    aw = ww;
                    ah = wh;
                    Log.i(TAG, "零拷贝缓冲已分配 " + ww + "x" + wh);
                    continue;
                }
                if (buffers == null) {
                    Thread.sleep(10);
                    continue;
                }
                final long seq = nativeWaitFrame(lastSeq);
                if (seq == lastSeq)
                    continue;
                lastSeq = seq;
                final int slot = nativeSlot() % SLOT_COUNT;
                final int fence = nativeTakeFence(slot);
                ParcelFileDescriptor pfd = null;
                if (fence >= 0) {
                    try {
                        pfd = ParcelFileDescriptor.fromFd(fence);
                    } catch (Throwable t) {
                        pfd = null;
                    }
                    nativeCloseFd(fence);
                }
                FclObsBridge.sendFrame(buffers[slot], aw, ah, pfd);
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "零拷贝宿主启动失败", t);
        }
    }
}
