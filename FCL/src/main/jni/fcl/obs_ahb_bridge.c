/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_ahb_bridge.c —— ART 侧（libfcl）与游戏侧（libpojavexec）共享的零拷贝 IPC。
 *
 * 两个 Java VM 共享同一进程地址空间，但不能互相调用；这里用一个 mmap 文件交换
 * 缓冲指针与帧序号：ART 侧注册缓冲，游戏侧渲染后推进序号，ART 侧等待序号变化发帧。
 * 尺寸协商：游戏侧把目标尺寸写进 want_w/want_h，ART 侧按它重新分配 AHB 再发布。
 */
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/futex.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define FCL_AHB_IPC_PATH "/storage/emulated/0/FCL/obs_ahb_ipc.bin"
#define FCL_AHB_MAGIC 0x46434C41u /* 'FCLA' */
#define FCL_AHB_VERSION 2u
#define FCL_AHB_SLOTS 3

struct fcl_ahb_ipc {
	uint32_t magic;
	uint32_t version;
	uint32_t width;
	uint32_t height;
	volatile uint32_t ready;
	volatile uint32_t slot;
	volatile uint64_t seq;
	uint32_t gen;
	uint32_t want_w;
	uint32_t want_h;
	volatile uint64_t ptr[FCL_AHB_SLOTS];
	volatile int32_t fence_fd[FCL_AHB_SLOTS];
};

static struct fcl_ahb_ipc *g_ipc;
/* 已注册给游戏侧的 AHB 各持有一个 native 引用，重注册时释放旧的 */
static AHardwareBuffer *g_registered[FCL_AHB_SLOTS];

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
	if (g_ipc->magic != FCL_AHB_MAGIC || g_ipc->version != FCL_AHB_VERSION) {
		memset(g_ipc, 0, sizeof(*g_ipc));
		g_ipc->magic = FCL_AHB_MAGIC;
		g_ipc->version = FCL_AHB_VERSION;
		for (int i = 0; i < FCL_AHB_SLOTS; i++)
			g_ipc->fence_fd[i] = -1;
	}
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeBeginRealloc(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	if (!g_ipc)
		return 0;
	__atomic_store_n(&g_ipc->ready, 0u, __ATOMIC_RELEASE);
	g_ipc->width = 0;
	g_ipc->height = 0;
	for (int i = 0; i < FCL_AHB_SLOTS; i++)
		__atomic_store_n(&g_ipc->ptr[i], (uint64_t)0, __ATOMIC_RELEASE);
	return 1;
}

JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeRegister(JNIEnv *env, jclass clazz, jint slot,
								       jobject buffer)
{
	(void)clazz;
	ensure_ipc();
	if (!g_ipc || slot < 0 || slot >= FCL_AHB_SLOTS)
		return 0;

	AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, buffer);
	if (!ahb)
		return 0;
	AHardwareBuffer_acquire(ahb);
	if (g_registered[slot])
		AHardwareBuffer_release(g_registered[slot]);
	g_registered[slot] = ahb;
	__atomic_store_n(&g_ipc->ptr[slot], (uint64_t)(uintptr_t)ahb, __ATOMIC_RELEASE);
	return 1;
}

JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativePublish(JNIEnv *env, jclass clazz, jint width,
								      jint height)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	if (!g_ipc || width <= 0 || height <= 0)
		return 0;
	g_ipc->width = (uint32_t)width;
	g_ipc->height = (uint32_t)height;
	g_ipc->gen++;
	g_ipc->slot = 0;
	for (int i = 0; i < FCL_AHB_SLOTS; i++)
		g_ipc->fence_fd[i] = -1;
	__atomic_store_n(&g_ipc->ready, 1u, __ATOMIC_RELEASE);
	return 1;
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeWantW(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jint)__atomic_load_n(&g_ipc->want_w, __ATOMIC_ACQUIRE) : 0;
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeWantH(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jint)__atomic_load_n(&g_ipc->want_h, __ATOMIC_ACQUIRE) : 0;
}

JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeSeq(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jlong)__atomic_load_n(&g_ipc->seq, __ATOMIC_ACQUIRE) : 0;
}

/* 等下一帧：seq 变化时立即返回；超时（10ms）也返回，让 Java 可以复查 want 尺寸。 */
JNIEXPORT jlong JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeWaitFrame(JNIEnv *env, jclass clazz,
									 jlong last_seq)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	if (!g_ipc)
		return last_seq;
	jlong seq = (jlong)__atomic_load_n(&g_ipc->seq, __ATOMIC_ACQUIRE);
	if (seq != last_seq)
		return seq;
	struct timespec ts;
	ts.tv_sec = 0;
	ts.tv_nsec = 5 * 1000 * 1000;
	syscall(SYS_futex, (uint32_t *)&g_ipc->seq, FUTEX_WAIT, (uint32_t)last_seq, &ts, NULL, 0);
	seq = (jlong)__atomic_load_n(&g_ipc->seq, __ATOMIC_ACQUIRE);
	return seq;
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeSlot(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	return g_ipc ? (jint)g_ipc->slot : 0;
}

JNIEXPORT jint JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeTakeFence(JNIEnv *env, jclass clazz, jint slot)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	if (!g_ipc || slot < 0 || slot >= FCL_AHB_SLOTS)
		return -1;
	return (jint)__atomic_exchange_n(&g_ipc->fence_fd[slot], (int32_t)-1, __ATOMIC_ACQ_REL);
}

JNIEXPORT void JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeCloseFd(JNIEnv *env, jclass clazz, jint fd)
{
	(void)env;
	(void)clazz;
	if (fd >= 0)
		close((int)fd);
}

/* 新会话开始：清掉上次进程留下的 seq/指针/want，避免 FclAhbHost 开机就把旧缓冲当新帧发
 * （那一帧没有 fence，OBS 日志里就是「无 fence」）。 */
JNIEXPORT void JNICALL Java_com_tungsten_fcl_FclAhbHost_nativeResetSession(JNIEnv *env, jclass clazz)
{
	(void)env;
	(void)clazz;
	ensure_ipc();
	if (!g_ipc)
		return;
	for (int i = 0; i < FCL_AHB_SLOTS; i++) {
		if (g_registered[i]) {
			AHardwareBuffer_release(g_registered[i]);
			g_registered[i] = NULL;
		}
	}
	memset(g_ipc, 0, sizeof(*g_ipc));
	g_ipc->magic = FCL_AHB_MAGIC;
	g_ipc->version = FCL_AHB_VERSION;
	for (int i = 0; i < FCL_AHB_SLOTS; i++)
		g_ipc->fence_fd[i] = -1;
}
