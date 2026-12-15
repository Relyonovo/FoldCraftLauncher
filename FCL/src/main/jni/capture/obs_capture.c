/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_capture.c —— FCL 侧「客户端送帧」发送端
 *
 * 设计：
 *   · 帧在 eglSwapBuffers 之前读取（交换后后台缓冲失效）。
 *   · 走 TCP 127.0.0.1:39187，OBS 侧监听；同时接收 OBS 下发的控制包（帧率）。
 *   · 优先走 GPU 缩放：把默认帧缓冲 blit 到 1280 宽的目标纹理（GL_EXT_framebuffer_blit），
 *     再只回读这一小块，回读量约为原来的 1/4；扩展不可用时退回整屏回读 + CPU 最近邻缩放。
 *   · GL 入口全部 dlsym 取得，不引入链接期依赖。
 */
#include <android/log.h>
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "obs_capture.h"
#include "obs_ahb.h"

#define TAG "OBSCapture"

#define OBS_CAP_PORT 39187
#define OBS_CAP_MAGIC 0x4F425346u /* 'OBSF' */
#define OBS_CAP_VERSION 1u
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

typedef struct {
	uint32_t magic;
	uint32_t fps;
	uint32_t max_width; /* 0 = 不限 */
	uint32_t reserved;
} obs_ctl_t;

/* ---- GL 最小类型/常量（避免引入 GLES 头与链接期依赖） ---- */
typedef unsigned int cap_gl_enum_t;
typedef int cap_gl_int_t;
typedef unsigned int cap_gl_uint_t;
typedef int cap_gl_sizei_t;
typedef unsigned char cap_gl_ubyte_t;

#define GL_TEXTURE_2D 0x0DE1
#define GL_RGBA 0x1908
#define GL_UNSIGNED_BYTE 0x1401
#define GL_TEXTURE_MIN_FILTER 0x2801
#define GL_TEXTURE_MAG_FILTER 0x2800
#define GL_LINEAR 0x2601
#define GL_VIEWPORT 0x0BA2
#define GL_PACK_ALIGNMENT 0x0D05
#define GL_FRAMEBUFFER 0x8D40
#define GL_FRAMEBUFFER_BINDING 0x8CA6
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_READ_FRAMEBUFFER_EXT 0x8CA8
#define GL_DRAW_FRAMEBUFFER_EXT 0x8CA9
#define GL_COLOR_BUFFER_BIT 0x4000

typedef void (*cap_read_pixels_fn)(cap_gl_int_t, cap_gl_int_t, cap_gl_sizei_t, cap_gl_sizei_t,
				   cap_gl_enum_t, cap_gl_enum_t, void *);
typedef void (*cap_pixel_store_fn)(cap_gl_enum_t, cap_gl_int_t);
typedef void (*cap_get_int_fn)(cap_gl_enum_t, cap_gl_int_t *);
typedef void (*cap_gen_fn)(cap_gl_sizei_t, cap_gl_uint_t *);
typedef void (*cap_delete_fn)(cap_gl_sizei_t, const cap_gl_uint_t *);
typedef void (*cap_bind_tex_fn)(cap_gl_enum_t, cap_gl_uint_t);
typedef void (*cap_tex_image_fn)(cap_gl_enum_t, cap_gl_int_t, cap_gl_int_t, cap_gl_sizei_t, cap_gl_sizei_t,
				 cap_gl_int_t, cap_gl_enum_t, cap_gl_enum_t, const void *);
typedef void (*cap_tex_param_fn)(cap_gl_enum_t, cap_gl_enum_t, cap_gl_int_t);
typedef void (*cap_bind_fbo_fn)(cap_gl_enum_t, cap_gl_uint_t);
typedef void (*cap_fbo_tex_fn)(cap_gl_enum_t, cap_gl_enum_t, cap_gl_enum_t, cap_gl_uint_t, cap_gl_int_t);
typedef cap_gl_enum_t (*cap_check_fbo_fn)(cap_gl_enum_t);
typedef void (*cap_blit_fn)(cap_gl_int_t, cap_gl_int_t, cap_gl_int_t, cap_gl_int_t, cap_gl_int_t,
			    cap_gl_int_t, cap_gl_int_t, cap_gl_int_t, cap_gl_enum_t, cap_gl_enum_t);

static cap_read_pixels_fn p_read_pixels;
static cap_pixel_store_fn p_pixel_store;
static cap_get_int_fn p_get_int;
static cap_gen_fn p_gen_textures;
static cap_gen_fn p_gen_fbos;
static cap_delete_fn p_delete_textures;
static cap_delete_fn p_delete_fbos;
static cap_bind_tex_fn p_bind_texture;
static cap_tex_image_fn p_tex_image;
static cap_tex_param_fn p_tex_param;
static cap_bind_fbo_fn p_bind_fbo;
static cap_fbo_tex_fn p_fbo_texture;
static cap_check_fbo_fn p_check_fbo;
static cap_blit_fn p_blit;

static int g_fd = -1;
static int g_gl_state;
static uint64_t g_next_retry_ns;
static uint64_t g_last_send_ns;
static int g_target_fps = OBS_DEFAULT_FPS;
static int g_target_width = OBS_CAP_TARGET_W;
static uint8_t *g_read_buf;
static size_t g_read_cap;
static uint8_t *g_out_buf;
static size_t g_out_cap;
static int g_logged_viewport;
static int g_connect_fail_logged;
static int g_probe_count;
static int g_renderer_noted = -1;

/* GPU 缩放目标 */
static int g_blit_state; /* 0 未尝试, 1 可用, -1 不可用 */
static cap_gl_uint_t g_blit_tex;
static cap_gl_uint_t g_blit_fbo;
static int g_blit_w;
static int g_blit_h;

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

static void *load_sym(void *handle, const char *name)
{
	void *p = dlsym(handle, name);
	if (p == NULL)
		cap_log("[obs_capture] 缺少 GL 入口：%s", name);
	return p;
}

static void *load_sym_opt(void *handle, const char *name)
{
	return dlsym(handle, name);
}

static int load_gl(void)
{
	if (g_gl_state > 0)
		return 1;
	if (g_gl_state < 0)
		return 0;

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

	p_read_pixels = (cap_read_pixels_fn)load_sym(handle, "glReadPixels");
	p_pixel_store = (cap_pixel_store_fn)load_sym(handle, "glPixelStorei");
	p_get_int = (cap_get_int_fn)load_sym(handle, "glGetIntegerv");
	p_gen_textures = (cap_gen_fn)load_sym(handle, "glGenTextures");
	p_gen_fbos = (cap_gen_fn)load_sym(handle, "glGenFramebuffers");
	p_delete_textures = (cap_delete_fn)load_sym(handle, "glDeleteTextures");
	p_delete_fbos = (cap_delete_fn)load_sym(handle, "glDeleteFramebuffers");
	p_bind_texture = (cap_bind_tex_fn)load_sym(handle, "glBindTexture");
	p_tex_image = (cap_tex_image_fn)load_sym(handle, "glTexImage2D");
	p_tex_param = (cap_tex_param_fn)load_sym(handle, "glTexParameteri");
	p_bind_fbo = (cap_bind_fbo_fn)load_sym(handle, "glBindFramebuffer");
	p_fbo_texture = (cap_fbo_tex_fn)load_sym(handle, "glFramebufferTexture2D");
	p_check_fbo = (cap_check_fbo_fn)load_sym(handle, "glCheckFramebufferStatus");
	p_blit = (cap_blit_fn)load_sym_opt(handle, "glBlitFramebufferEXT");
	if (p_blit == NULL) {
		/* 扩展函数只能经 eglGetProcAddress 取。 */
		void *egl = dlopen("libEGL.so", RTLD_LAZY);
		if (egl != NULL) {
			void *(*get_proc)(const char *) = (void *(*)(const char *))dlsym(egl, "eglGetProcAddress");
			if (get_proc != NULL) {
				p_blit = (cap_blit_fn)get_proc("glBlitFramebufferEXT");
				if (p_blit == NULL)
					p_blit = (cap_blit_fn)get_proc("glBlitFramebufferNV");
				if (p_blit == NULL)
					p_blit = (cap_blit_fn)get_proc("glBlitFramebuffer");
			}
		}
		if (p_blit == NULL)
			cap_log("[obs_capture] 取不到 glBlitFramebufferEXT，GPU 缩放与零拷贝不可用");
	}

	if (p_read_pixels == NULL || p_pixel_store == NULL || p_get_int == NULL) {
		g_gl_state = -1;
		cap_log("[obs_capture] 必要 GL 入口缺失");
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
	uint64_t deadline = now_ns() + 50000000ull;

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
			if (ctl.magic != OBS_CTL_MAGIC)
				continue;
			if (ctl.fps >= 1 && ctl.fps <= 60 && (int)ctl.fps != g_target_fps) {
				g_target_fps = (int)ctl.fps;
				cap_log("[obs_capture] OBS 要求采集帧率 %d", g_target_fps);
			}
			if (ctl.max_width >= 240 && ctl.max_width <= 2048 &&
			    (int)ctl.max_width != g_target_width) {
				g_target_width = (int)ctl.max_width;
				cap_log("[obs_capture] OBS 要求采集宽度 %d", g_target_width);
			}
		}
	}
}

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

/* 建立/复用 GPU 缩放目标；成功返回 1。 */
static int ensure_blit_target(int dw, int dh)
{
	if (p_blit == NULL || p_gen_textures == NULL || p_gen_fbos == NULL || p_bind_texture == NULL ||
	    p_tex_image == NULL || p_tex_param == NULL || p_bind_fbo == NULL || p_fbo_texture == NULL ||
	    p_check_fbo == NULL) {
		if (g_blit_state == 0)
			cap_log("[obs_capture] 缺少 framebuffer_blit 相关入口，退回 CPU 缩放");
		g_blit_state = -1;
		return 0;
	}
	if (g_blit_state == 1 && g_blit_w == dw && g_blit_h == dh)
		return 1;

	if (g_blit_fbo) {
		p_delete_fbos(1, &g_blit_fbo);
		g_blit_fbo = 0;
	}
	if (g_blit_tex) {
		p_delete_textures(1, &g_blit_tex);
		g_blit_tex = 0;
	}

	p_gen_textures(1, &g_blit_tex);
	p_bind_texture(GL_TEXTURE_2D, g_blit_tex);
	p_tex_image(GL_TEXTURE_2D, 0, GL_RGBA, (cap_gl_sizei_t)dw, (cap_gl_sizei_t)dh, 0, GL_RGBA,
		    GL_UNSIGNED_BYTE, NULL);
	p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);

	p_gen_fbos(1, &g_blit_fbo);
	p_bind_fbo(GL_FRAMEBUFFER, g_blit_fbo);
	p_fbo_texture(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_blit_tex, 0);

	const cap_gl_enum_t status = p_check_fbo(GL_FRAMEBUFFER);
	p_bind_fbo(GL_FRAMEBUFFER, 0);
	p_bind_texture(GL_TEXTURE_2D, 0);

	if (status != GL_FRAMEBUFFER_COMPLETE) {
		cap_log("[obs_capture] 缩放 FBO 不完整（0x%x），退回 CPU 缩放", (unsigned)status);
		g_blit_state = -1;
		return 0;
	}

	g_blit_w = dw;
	g_blit_h = dh;
	g_blit_state = 1;
	cap_log("[obs_capture] GPU 缩放就绪：%dx%d", dw, dh);
	return 1;
}

/* GPU 缩放到目标纹理并回读（顺带垂直翻转）。成功返回 1。 */
static int read_via_blit(int sw, int sh, int dw, int dh)
{
	cap_gl_int_t prev_fbo = 0;
	if (p_get_int)
		p_get_int(GL_FRAMEBUFFER_BINDING, &prev_fbo);
	if (!ensure_blit_target(dw, dh))
		return 0;

	/* 同零拷贝路径：源取当前绑定的帧缓冲，而不是硬编码 0。 */
	p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, (cap_gl_uint_t)prev_fbo);
	p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_blit_fbo);
	p_blit(0, 0, sw, sh, 0, dh, dw, 0, GL_COLOR_BUFFER_BIT, GL_LINEAR);

	p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, g_blit_fbo);
	p_pixel_store(GL_PACK_ALIGNMENT, 1);
	p_read_pixels(0, 0, (cap_gl_sizei_t)dw, (cap_gl_sizei_t)dh, GL_RGBA, GL_UNSIGNED_BYTE, g_read_buf);

	p_bind_fbo(GL_FRAMEBUFFER, (cap_gl_uint_t)prev_fbo);
	return 1;
}

static void probe_frame(const char *tag)
{
	if (g_probe_count >= 4 || p_read_pixels == NULL)
		return;

	cap_gl_int_t viewport[4] = {0, 0, 0, 0};
	p_get_int(GL_VIEWPORT, viewport);
	const int w = (int)viewport[2];
	const int h = (int)viewport[3];
	if (w <= 0 || h <= 0)
		return;

	const size_t bytes = (size_t)w * (size_t)h * 4u;
	if (!ensure_capacity(&g_read_buf, &g_read_cap, bytes))
		return;

	p_pixel_store(GL_PACK_ALIGNMENT, 1);
	p_read_pixels(0, 0, (cap_gl_sizei_t)w, (cap_gl_sizei_t)h, GL_RGBA, GL_UNSIGNED_BYTE, g_read_buf);

	size_t nonzero = 0;
	for (size_t i = 0; i < bytes; i += 4096)
		if (g_read_buf[i] != 0)
			nonzero++;

	cap_log("[obs_capture] %s 探测 %dx%d 非零采样=%zu/%zu", tag, w, h, nonzero, bytes / 4096);
	g_probe_count++;
}

void obs_capture_note_renderer(int renderer)
{
	if (g_renderer_noted == renderer)
		return;
	g_renderer_noted = renderer;
	cap_log("[obs_capture] config_renderer=%d（1=GL4ES 2=VK_ZINK 4=VULKAN）", renderer);
}

void obs_capture_probe_after(void)
{
	if (g_fd < 0)
		return;
	if (!load_gl())
		return;
	if (g_probe_count < 4)
		probe_frame("swap 后");
}

void obs_capture_on_swap(void)
{
	if (g_fd < 0 && !try_connect())
		return;
	if (!load_gl())
		return;

	poll_ctl();

	const uint64_t now = now_ns();
	const uint64_t min_interval = 1000000000ull / (uint64_t)(g_target_fps > 0 ? g_target_fps : 1);
	if (now - g_last_send_ns < min_interval)
		return;

	cap_gl_int_t viewport[4] = {0, 0, 0, 0};
	p_get_int(GL_VIEWPORT, viewport);
	const int sw = (int)viewport[2];
	const int sh = (int)viewport[3];
	if (!g_logged_viewport) {
		cap_log("[obs_capture] 视口 %dx%d", sw, sh);
		g_logged_viewport = 1;
	}
	if (sw <= 0 || sh <= 0)
		return;

	int dw = sw;
	int dh = sh;
	if (sw > g_target_width) {
		dw = g_target_width;
		dh = (int)((long long)sh * g_target_width / sw);
	}
	if (dw <= 0 || dh <= 0)
		return;

	/* 优先走零拷贝：直接交句柄给 OBS，像素不回 CPU。失败则回落到回读路径。 */
	const int ahb_ok = obs_ahb_start(dw, dh) && obs_ahb_send_frame(sw, sh, now);
	if (!ahb_ok) {
		static int ahb_fallback_logged;
		if (!ahb_fallback_logged) {
			cap_log("[obs_capture] 零拷贝不可用，已回落到 CPU 回读路径（原因见上方 [ahb] 行）");
			ahb_fallback_logged = 1;
		}
	}
	if (ahb_ok) {
		g_last_send_ns = now;
		static unsigned long long ahb_frames;
		ahb_frames++;
		if (ahb_frames == 1)
			cap_log("[obs_capture] 零拷贝首帧已发送 %dx%d", dw, dh);
		else if (ahb_frames % 300 == 0)
			cap_log("[obs_capture] 零拷贝已发送 %llu 帧", ahb_frames);
		return;
	}

	const size_t out_bytes = (size_t)dw * (size_t)dh * 4u;
	if (!ensure_capacity(&g_out_buf, &g_out_cap, out_bytes))
		return;

	int gpu_scaled = 0;
	if (dw != sw && g_blit_state >= 0) {
		if (!ensure_capacity(&g_read_buf, &g_read_cap, out_bytes))
			return;
		gpu_scaled = read_via_blit(sw, sh, dw, dh);
	}

	if (!gpu_scaled) {
		const size_t read_bytes = (size_t)sw * (size_t)sh * 4u;
		if (!ensure_capacity(&g_read_buf, &g_read_cap, read_bytes))
			return;
		p_pixel_store(GL_PACK_ALIGNMENT, 1);
		p_read_pixels(0, 0, (cap_gl_sizei_t)sw, (cap_gl_sizei_t)sh, GL_RGBA, GL_UNSIGNED_BYTE,
			      g_read_buf);
		downsample_flip(g_read_buf, sw, sh, g_out_buf, dw, dh);
	}

	const uint8_t *payload_ptr = gpu_scaled ? g_read_buf : g_out_buf;
	const size_t payload = out_bytes;

	obs_capture_header_t hdr_storage;
	obs_capture_header_t *hdr = &hdr_storage;
	memset(hdr, 0, sizeof(*hdr));
	hdr->magic = OBS_CAP_MAGIC;
	hdr->version = OBS_CAP_VERSION;
	hdr->width = (uint32_t)dw;
	hdr->height = (uint32_t)dh;
	hdr->stride = (uint32_t)dw * 4u;
	hdr->payload = (uint32_t)payload;
	hdr->timestamp_ns = now;

	/* 帧头与负载分开发送：省掉一次整帧 memcpy。 */
	if (!send_all((const uint8_t *)hdr, sizeof(*hdr)) || !send_all(payload_ptr, payload)) {
		cap_log("[obs_capture] 发送失败（errno=%d），断开重连", errno);
		close_conn();
		g_next_retry_ns = now + OBS_CAP_RETRY_NS;
		return;
	}
	g_last_send_ns = now;

	static unsigned long long sent_frames;
	sent_frames++;
	if (sent_frames == 1)
		cap_log("[obs_capture] 已发出首帧 %dx%d（%s，%zu 字节）", dw, dh,
			gpu_scaled ? "GPU 缩放" : "CPU 缩放", payload);
	else if (sent_frames % 200 == 0)
		cap_log("[obs_capture] 已发送 %llu 帧（%s）", sent_frames, gpu_scaled ? "GPU" : "CPU");
}
