/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_ahb_bridge.c —— ART 侧（libfcl）与游戏侧（libpojavexec）共享的零拷贝 IPC。
 *
 * 两个 Java VM 共享同一进程地址空间，但不能互相调用；这里用一个 mmap 文件交换
 * 缓冲指针与帧序号：ART 侧注册缓冲，游戏侧渲染后推进序号，ART 侧轮询序号发帧。
 */
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define FCL_AHB_IPC_PATH "/storage/emulated/0/FCL/obs_ahb_ipc.bin"
#define FCL_AHB_MAGIC 0x46434C41u /* 'FCLA' */
#define FCL_AHB_VERSION 1u

struct fcl_ahb_ipc {
	uint32_t magic;
	uint32_t version;
	uint32_t width;
	uint32_t height;
	volatile uint32_t ready;
	volatile uint32_t slot;
	volatile uint64_t seq;
	volatile uint64_t ptr[2];
};

static struct fcl_ahb_ipc *g_ipc;

static void ensure_ipc(void)
{
	if (g_ipc)
		return;
	int fd = open(FCL_AHB_IPC_PATH, O_RDWR | O_CREAT, 0666);
	if (fd < 0)
		return;
	if (ftruncate(fd, (off_t)sizeof(struct fcl_ahb_ipc)) != 0) {
		close(fd);
		return;
	}
	void *p = mmap(NULL, sizeof(struct fcl_ahb_ipc), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	close(fd);
	if (p == MAP_FAILED)
		return;
	g_ipc = (struct fcl_ahb_ipc *)p;
	if (g_ipc->magic != FCL_AHB_MAGIC) {
		memset(g_ipc, 0, sizeof(*g_ipc));
		g_ipc->magic = FCL_AHB_MAGIC;
		g_ipc->version = FCL_AHB_VERSION;
	}
}

JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeRegister(JNIEnv *env, jclass clazz,
								       jint slot, jobject buffer)
{
	(void)clazz;
	ensure_ipc();
	if (!g_ipc || slot < 0 || slot > 1)
		return 0;

	AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, buffer);
	if (!ahb)
		return 0;
	AHardwareBuffer_acquire(ahb);

	g_ipc->ptr[slot] = (uint64_t)(uintptr_t)ahb;
	if (g_ipc->width == 0) {
		AHardwareBuffer_Desc desc;
		AHardwareBuffer_describe(ahb, &desc);
		g_ipc->width = desc.width;
		g_ipc->height = desc.height;
	}
	if (g_ipc->ptr[0] && g_ipc->ptr[1])
		g_ipc->ready = 1;
	return 1;
}

JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeSeq(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jlong)g_ipc->seq : 0;
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeSlot(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jint)g_ipc->slot : 0;
}
