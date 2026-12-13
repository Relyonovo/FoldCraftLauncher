/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_capture.c —— FCL 侧「客户端送帧」发送端（Phase 1 原型）
 *
 * 设计取舍：
 *   · 帧在 eglSwapBuffers 之前读取，此时后台缓冲内容完整；读完后由 FCL 正常交换。
 *   · 走 TCP 127.0.0.1，OBS 侧监听同一端口；连接不上就退避，不影响游戏本身。
 *   · Phase 1 用 glReadPixels 走 CPU 回读，并按最近邻缩到不超过 1280 宽，
 *     仅用于验证链路；Phase 2 换成 AHardwareBuffer 共享，不再回读。
 *   · GL 入口全部 dlsym 取得，不引入链接期依赖（本模块与 EGL 加载器解耦）。
 */
#include <android/log.h>
#include <stdarg.h>
#include <stdio.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "obs_capture.h"

#define TAG "OBSCapture"

#define OBS_CAP_PORT 39187
#define OBS_CAP_MAGIC 0x4F425346u /* 'OBSF' */
#define OBS_CAP_VERSION 1u
#define OBS_CAP_MAX_FPS 30
#define OBS_CAP_MAX_W 2560
#define OBS_CAP_MAX_H 1440
#define OBS_CAP_TARGET_W 1280
#define OBS_CAP_RETRY_NS (3ull * 1000000000ull)
#define OBS_CTL_MAGIC 0x4F425343u /* 'OBSC'：OBS 下发的控制包 */
#define OBS_DEFAULT_FPS 30

typedef struct {
	uint32_t magic;
	uint32_t version;
	uint32_t width;
	uint32_t height;
	uint32_t stride;
	uint32_t payload;
	uint64_t timestamp_ns;
} obs_capture_header_t;

/* 最小 GL 类型与常量，避免把 GLES 头文件/库引进来 */
typedef unsigned int cap_gl_enum_t;
typedef int cap_gl_int_t;
typedef int cap_gl_sizei_t;
typedef void (*cap_read_pixels_fn)(cap_gl_int_t, cap_gl_int_t, cap_gl_sizei_t, cap_gl_sizei_t,
				   cap_gl_enum_t, cap_gl_enum_t, void *);
typedef void (*cap_pixel_store_fn)(cap_gl_enum_t, cap_gl_int_t);
typedef void (*cap_get_int_fn)(cap_gl_enum_t, cap_gl_int_t *);

#define CAP_GL_VIEWPORT 0x0BA2
#define CAP_GL_PACK_ALIGNMENT 0x0D05
#define CAP_GL_RGBA 0x1908
#define CAP_GL_UNSIGNED_BYTE 0x1401

static int g_fd = -1;
static int g_gl_state; /* 0 = 未尝试, 1 = 可用, -1 = 不可用 */
static uint64_t g_next_retry_ns;
static uint64_t g_last_send_ns;
static uint8_t *g_read_buf;
static size_t g_read_cap;
static uint8_t *g_out_buf;
static size_t g_out_cap;
static uint8_t *g_tx_buf;
static size_t g_tx_cap;

static void cap_log(const char *fmt, ...)
{
	char line[512];
	va_list args;
	va_start(args, fmt);
	vsnprintf(line, sizeof(line), fmt, args);
	va_end(args);
	__android_log_print(ANDROID_LOG_INFO, TAG, "%s", line);

	FILE *fp = fopen("/storage/emulated/0/FCL/obs_capture.log", "a");
	if (fp) {
		fprintf(fp, "%s\n", line);
		fclose(fp);
	}
}

static int g_logged_viewport;
static int g_target_fps = OBS_DEFAULT_FPS;

typedef struct {
	uint32_t magic;
	uint32_t fps;
} obs_ctl_t;

/* 非阻塞读取 OBS 下发的控制包（目前只有帧率）。 */
static void poll_ctl(void)
{
	if (g_fd < 0)
		return;

	uint8_t buf[64];
	for (;;) {
		ssize_t n = recv(g_fd, buf, sizeof(buf), MSG_DONTWAIT);
		if (n <= 0)
			return;
		if (n >= (ssize_t)sizeof(obs_ctl_t)) {
			obs_ctl_t ctl;
			memcpy(&ctl, buf, sizeof(ctl));
			if (ctl.magic == OBS_CTL_MAGIC && ctl.fps >= 1 && ctl.fps <= 60 &&
			    (int)ctl.fps != g_target_fps) {
				g_target_fps = (int)ctl.fps;
				cap_log("[obs_capture] OBS 要求采集帧率 %d", g_target_fps);
			}
		}
	}
}
static int g_connect_fail_logged;

static cap_read_pixels_fn p_read_pixels;
static cap_pixel_store_fn p_pixel_store;
static cap_get_int_fn p_get_int;
typedef cap_gl_enum_t (*cap_get_error_fn)(void);
static cap_get_error_fn p_get_error;

static int g_probe_count;

static uint64_t now_ns(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000000ull + (uint64_t)ts.tv_nsec;
}

static void close_conn(void)
{
	if (g_fd >= 0) {
		close(g_fd);
		g_fd = -1;
	}
}

static int try_connect(void)
{
	const uint64_t now = now_ns();
	if (now < g_next_retry_ns)
		return 0;

	int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0) {
		g_next_retry_ns = now + OBS_CAP_RETRY_NS;
		return 0;
	}

	struct sockaddr_in addr;
	memset(&addr, 0, sizeof(addr));
	addr.sin_family = AF_INET;
	addr.sin_port = htons(OBS_CAP_PORT);
	addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

	if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
		const int err = errno;
		if (g_connect_fail_logged < 5) {
			cap_log("[obs_capture] 连接 127.0.0.1:%d 失败：%s（errno=%d）", OBS_CAP_PORT,
				strerror(err), err);
			g_connect_fail_logged++;
		}
		close(fd);
		g_next_retry_ns = now + OBS_CAP_RETRY_NS;
		return 0;
	}

	int one = 1;
	setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
	int flags = fcntl(fd, F_GETFL, 0);
	if (flags >= 0)
		fcntl(fd, F_SETFL, flags | O_NONBLOCK);

	g_fd = fd;
	cap_log("[obs_capture] 已连接 OBS 侧 127.0.0.1:%d", OBS_CAP_PORT);
	return 1;
}

static int load_gl(void)
{
	if (g_gl_state > 0)
		return 1;
	if (g_gl_state < 0)
		return 0;

	/* Zink/VirGL 下进程内实际加载的 GL 库可能与系统 libGLESv2 不同，逐个试。 */
	static const char *candidates[] = {"libGLESv2.so", "libGLESv3.so", "libGLESv2_adreno.so",
					   "libGLES_mali.so", NULL};
	void *handle = NULL;
	for (int i = 0; candidates[i] != NULL && handle == NULL; i++) {
		handle = dlopen(candidates[i], RTLD_LAZY | RTLD_NOLOAD);
		if (handle == NULL)
			handle = dlopen(candidates[i], RTLD_LAZY);
		if (handle != NULL) {
			cap_log("[obs_capture] GL 库：%s", candidates[i]);
			break;
		}
	}
	if (handle == NULL) {
		g_gl_state = -1;
		cap_log("[obs_capture] 无法加载任何 GLES 库：%s", dlerror());
		return 0;
	}

	p_read_pixels = (cap_read_pixels_fn)dlsym(handle, "glReadPixels");
	p_pixel_store = (cap_pixel_store_fn)dlsym(handle, "glPixelStorei");
	p_get_int = (cap_get_int_fn)dlsym(handle, "glGetIntegerv");

	/* 再兜一层：经 eglGetProcAddress 取入口（部分驱动只从这里暴露）。 */
	if (p_read_pixels == NULL || p_pixel_store == NULL || p_get_int == NULL) {
		void *egl = dlopen("libEGL.so", RTLD_LAZY);
		if (egl != NULL) {
			void *(*get_proc)(const char *) = (void *(*)(const char *))dlsym(egl, "eglGetProcAddress");
			if (get_proc != NULL) {
				if (p_read_pixels == NULL)
					p_read_pixels = (cap_read_pixels_fn)get_proc("glReadPixels");
				if (p_pixel_store == NULL)
					p_pixel_store = (cap_pixel_store_fn)get_proc("glPixelStorei");
				if (p_get_int == NULL)
					p_get_int = (cap_get_int_fn)get_proc("glGetIntegerv");
			}
		}
	}

	p_get_error = (cap_get_error_fn)dlsym(handle, "glGetError");

	if (p_read_pixels == NULL || p_pixel_store == NULL || p_get_int == NULL) {
		g_gl_state = -1;
		cap_log("[obs_capture] GL 入口缺失：read=%p store=%p get=%p", (void *)p_read_pixels,
			(void *)p_pixel_store, (void *)p_get_int);
		return 0;
	}

	g_gl_state = 1;
	return 1;
}

static int ensure_capacity(uint8_t **buf, size_t *cap, size_t need)
{
	if (*cap >= need)
		return 1;
	uint8_t *next = realloc(*buf, need);
	if (next == NULL)
		return 0;
	*buf = next;
	*cap = need;
	return 1;
}

static int send_all(const uint8_t *data, size_t size)
{
	size_t sent = 0;
	uint64_t deadline = now_ns() + 50000000ull; /* 50ms 上限，超时就断链丢帧 */

	while (sent < size) {
		ssize_t n = send(g_fd, data + sent, size - sent, MSG_NOSIGNAL);
		if (n > 0) {
			sent += (size_t)n;
			continue;
		}
		if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
			if (now_ns() > deadline)
				return 0;
			struct pollfd pfd = {.fd = g_fd, .events = POLLOUT, .revents = 0};
			poll(&pfd, 1, 5);
			continue;
		}
		return 0;
	}
	return 1;
}

/* 最近邻缩放到目标宽度并垂直翻转：OBS 侧的 RGBA 帧按自上而下解释。 */
static void downsample_flip(const uint8_t *src, int sw, int sh, uint8_t *dst, int dw, int dh)
{
	for (int y = 0; y < dh; y++) {
		const int sy = (int)((long long)(dh - 1 - y) * sh / dh);
		const uint32_t *srow = (const uint32_t *)(src + (size_t)sy * (size_t)sw * 4u);
		uint32_t *drow = (uint32_t *)(dst + (size_t)y * (size_t)dw * 4u);
		for (int x = 0; x < dw; x++)
			drow[x] = srow[(size_t)x * (size_t)sw / (size_t)dw];
	}
}

static int g_renderer_noted = -1;

void obs_capture_note_renderer(int renderer)
{
	if (g_renderer_noted == renderer)
		return;
	g_renderer_noted = renderer;
	cap_log("[obs_capture] 当前渲染桥 config_renderer=%d（0=GL4ES 1=VK_ZINK 2=VIRGL，以 FCL 枚举为准）",
		renderer);
}

/* 读一帧并统计非零字节与 GL 错误，用于判断“读到的是不是黑屏”。 */
static void probe_frame(const char *tag)
{
	if (g_probe_count >= 5 || p_read_pixels == NULL)
		return;

	cap_gl_int_t viewport[4] = {0, 0, 0, 0};
	p_get_int(CAP_GL_VIEWPORT, viewport);
	const int w = (int)viewport[2];
	const int h = (int)viewport[3];
	if (w <= 0 || h <= 0)
		return;

	const size_t bytes = (size_t)w * (size_t)h * 4u;
	if (!ensure_capacity(&g_read_buf, &g_read_cap, bytes))
		return;

	p_pixel_store(CAP_GL_PACK_ALIGNMENT, 1);
	p_read_pixels(0, 0, (cap_gl_sizei_t)w, (cap_gl_sizei_t)h, CAP_GL_RGBA, CAP_GL_UNSIGNED_BYTE,
		      g_read_buf);
	const unsigned int err = p_get_error ? (unsigned int)p_get_error() : 0u;

	size_t nonzero = 0;
	for (size_t i = 0; i < bytes; i += 4096)
		if (g_read_buf[i] != 0)
			nonzero++;

	cap_log("[obs_capture] %s 探测 %dx%d glErr=0x%x 非零采样=%zu/%zu", tag, w, h, err, nonzero,
		bytes / 4096);
	g_probe_count++;
}

void obs_capture_probe_after(void)
{
	if (g_fd < 0)
		return;
	if (!load_gl())
		return;
	probe_frame("swap 后");
}

void obs_capture_on_swap(void)
{
	static int entered;
	if (!entered) {
		cap_log("[obs_capture] 首次进入 obs_capture_on_swap：钩子已生效");
		entered = 1;
	}

	if (g_fd < 0 && !try_connect())
		return;
	if (!load_gl())
		return;

	if (g_probe_count < 5)
		probe_frame("swap 前");

	poll_ctl();

	const uint64_t now = now_ns();
	const uint64_t min_interval = 1000000000ull / (uint64_t)(g_target_fps > 0 ? g_target_fps : 1);
	if (now - g_last_send_ns < min_interval)
		return;

	cap_gl_int_t viewport[4] = {0, 0, 0, 0};
	p_get_int(CAP_GL_VIEWPORT, viewport);
	const int sw = (int)viewport[2];
	const int sh = (int)viewport[3];

	if (!g_logged_viewport) {
		cap_log("[obs_capture] 视口 %dx%d（上限按内存 %d MB 计）", sw, sh, 64);
		g_logged_viewport = 1;
	}
	if (sw <= 0 || sh <= 0)
		return;
	if ((long long)sw * (long long)sh * 4LL > 64LL * 1024 * 1024)
		return;

	const size_t read_bytes = (size_t)sw * (size_t)sh * 4u;
	if (!ensure_capacity(&g_read_buf, &g_read_cap, read_bytes))
		return;

	p_pixel_store(CAP_GL_PACK_ALIGNMENT, 1);
	p_read_pixels(0, 0, (cap_gl_sizei_t)sw, (cap_gl_sizei_t)sh, CAP_GL_RGBA, CAP_GL_UNSIGNED_BYTE,
		      g_read_buf);

	static int dumped;
	if (!dumped) {
		dumped = 1;
		const int tw = 640;
		const int th = sh * tw / sw;
		FILE *fp = fopen("/storage/emulated/0/FCL/frame_dump.ppm", "wb");
		if (fp && th > 0) {
			fprintf(fp, "P6\n%d %d\n255\n", tw, th);
			for (int y = 0; y < th; y++) {
				const int sy = (int)((long long)(th - 1 - y) * sh / th);
				const uint8_t *row = g_read_buf + (size_t)sy * (size_t)sw * 4u;
				for (int x = 0; x < tw; x++) {
					const uint8_t *px = row + (size_t)((long long)x * sw / tw) * 4u;
					fwrite(px, 1, 3, fp);
				}
			}
			fclose(fp);
			cap_log("[obs_capture] 已导出首帧缩略图 /storage/emulated/0/FCL/frame_dump.ppm");
		}
	}

	int dw = sw;
	int dh = sh;
	if (sw > OBS_CAP_TARGET_W) {
		dw = OBS_CAP_TARGET_W;
		dh = (int)((long long)sh * OBS_CAP_TARGET_W / sw);
		if (dh <= 0)
			return;
	}

	const size_t out_bytes = (size_t)dw * (size_t)dh * 4u;
	if (!ensure_capacity(&g_out_buf, &g_out_cap, out_bytes))
		return;
	downsample_flip(g_read_buf, sw, sh, g_out_buf, dw, dh);

	const size_t payload = out_bytes;
	const size_t total = sizeof(obs_capture_header_t) + payload;
	if (!ensure_capacity(&g_tx_buf, &g_tx_cap, total))
		return;

	obs_capture_header_t *hdr = (obs_capture_header_t *)g_tx_buf;
	memset(hdr, 0, sizeof(*hdr));
	hdr->magic = OBS_CAP_MAGIC;
	hdr->version = OBS_CAP_VERSION;
	hdr->width = (uint32_t)dw;
	hdr->height = (uint32_t)dh;
	hdr->stride = (uint32_t)dw * 4u;
	hdr->payload = (uint32_t)payload;
	hdr->timestamp_ns = now;
	memcpy(g_tx_buf + sizeof(*hdr), g_out_buf, payload);

	if (!send_all(g_tx_buf, total)) {
		cap_log("[obs_capture] 发送失败（errno=%d），断开重连", errno);
		close_conn();
		g_next_retry_ns = now + OBS_CAP_RETRY_NS;
		return;
	}
	g_last_send_ns = now;

	static unsigned long long sent_frames;
	sent_frames++;
	if (sent_frames == 1)
		cap_log("[obs_capture] 已发出首帧 %dx%d（%zu 字节）", dw, dh, payload);
	else if (sent_frames % 100 == 0)
		cap_log("[obs_capture] 已发送 %llu 帧，最近 %dx%d", sent_frames, dw, dh);
}
