/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_ahb.c —— 零拷贝送帧（FCL 侧）
 *
 * 思路：把默认帧缓冲 blit 进一块 AHardwareBuffer（GPU 可采样 + 可渲染），
 * 然后把这块缓冲的句柄通过 unix socket 交给 OBS 进程；像素数据全程不经过 CPU。
 * 双缓冲轮换，避免 OBS 正在采样的那块被下一帧立刻覆盖。
 */
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include "obs_ahb.h"

#define TAG "OBSAHB"

#define AHB_SOCKET_NAME "fcl_ahb"
#define AHB_MAGIC 0x4F425341u /* 'OBSA' */
#define AHB_VERSION 1u

/* GL/EGL 最小类型 */
typedef unsigned int gl_enum_t;
typedef int gl_int_t;
typedef unsigned int gl_uint_t;
typedef int gl_sizei_t;
typedef void *egl_display_t;
typedef void *egl_image_t;
typedef unsigned int egl_boolean_t;
typedef int egl_int_t;

#define GL_TEXTURE_2D 0x0DE1
#define GL_RGBA 0x1908
#define GL_UNSIGNED_BYTE 0x1401
#define GL_TEXTURE_MIN_FILTER 0x2801
#define GL_TEXTURE_MAG_FILTER 0x2800
#define GL_LINEAR 0x2601
#define GL_FRAMEBUFFER 0x8D40
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_READ_FRAMEBUFFER_EXT 0x8CA8
#define GL_DRAW_FRAMEBUFFER_EXT 0x8CA9
#define GL_COLOR_BUFFER_BIT 0x4000
#define EGL_TRUE 1
#define EGL_NATIVE_BUFFER_ANDROID 0x3140
#define EGL_IMAGE_PRESERVED_KHR 0x30D2
#define EGL_NONE 0x3038

typedef void (*p_gl_gen_t)(gl_sizei_t, gl_uint_t *);
typedef void (*p_gl_bind_t)(gl_enum_t, gl_uint_t);
typedef void (*p_gl_tex_image_t)(gl_enum_t, gl_int_t, gl_int_t, gl_sizei_t, gl_sizei_t, gl_int_t, gl_enum_t,
				 gl_enum_t, const void *);
typedef void (*p_gl_tex_param_t)(gl_enum_t, gl_enum_t, gl_int_t);
typedef void (*p_gl_fbo_tex_t)(gl_enum_t, gl_enum_t, gl_enum_t, gl_uint_t, gl_int_t);
typedef gl_enum_t (*p_gl_check_t)(gl_enum_t);
typedef void (*p_gl_blit_t)(gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t,
			    gl_enum_t, gl_enum_t);
typedef void (*p_gl_egl_image_tex_t)(gl_enum_t, void *);
typedef egl_image_t (*p_egl_create_image_t)(egl_display_t, void *, egl_int_t, void *, const int *);
typedef void *(*p_egl_native_buffer_t)(AHardwareBuffer *);

static p_gl_gen_t p_gen_tex;
static p_gl_gen_t p_gen_fbo;
static p_gl_bind_t p_bind_tex;
static p_gl_bind_t p_bind_fbo;
static p_gl_tex_image_t p_tex_image;
static p_gl_tex_param_t p_tex_param;
static p_gl_fbo_tex_t p_fbo_tex;
static p_gl_check_t p_check_fbo;
static p_gl_blit_t p_blit;
static p_gl_egl_image_tex_t p_egl_image_tex;
static p_egl_create_image_t p_egl_create_image;
static p_egl_native_buffer_t p_egl_native_buffer;

#define AHB_SLOTS 2

static int g_ready;
static int g_fd = -1;
static int g_width;
static int g_height;
static int g_slot;
static AHardwareBuffer *g_ahb[AHB_SLOTS];
static gl_uint_t g_tex[AHB_SLOTS];
static gl_uint_t g_fbo[AHB_SLOTS];

struct ahb_header {
	uint32_t magic;
	uint32_t version;
	uint32_t width;
	uint32_t height;
	uint32_t stride;
	uint32_t payload;
	uint64_t timestamp_ns;
};

static void ahb_log(const char *fmt, ...)
{
	char line[400];
	va_list args;
	va_start(args, fmt);
	vsnprintf(line, sizeof(line), fmt, args);
	va_end(args);
	__android_log_print(ANDROID_LOG_INFO, TAG, "%s", line);

	/* 同时落盘：用户拿不到 logcat，只能看这个文件。 */
	FILE *fp = fopen("/storage/emulated/0/FCL/obs_capture.log", "a");
	if (fp) {
		fprintf(fp, "%s\n", line);
		fclose(fp);
	}
}

static int load_syms(void)
{
	void *gles = dlopen("libGLESv2.so", RTLD_LAZY | RTLD_NOLOAD);
	if (gles == NULL)
		gles = dlopen("libGLESv2.so", RTLD_LAZY);
	void *egl = dlopen("libEGL.so", RTLD_LAZY | RTLD_NOLOAD);
	if (egl == NULL)
		egl = dlopen("libEGL.so", RTLD_LAZY);
	if (gles == NULL || egl == NULL) {
		ahb_log("[ahb] 无法加载 GLES/EGL 库");
		return 0;
	}

	p_gen_tex = (p_gl_gen_t)dlsym(gles, "glGenTextures");
	p_gen_fbo = (p_gl_gen_t)dlsym(gles, "glGenFramebuffers");
	p_bind_tex = (p_gl_bind_t)dlsym(gles, "glBindTexture");
	p_bind_fbo = (p_gl_bind_t)dlsym(gles, "glBindFramebuffer");
	p_tex_image = (p_gl_tex_image_t)dlsym(gles, "glTexImage2D");
	p_tex_param = (p_gl_tex_param_t)dlsym(gles, "glTexParameteri");
	p_fbo_tex = (p_gl_fbo_tex_t)dlsym(gles, "glFramebufferTexture2D");
	p_check_fbo = (p_gl_check_t)dlsym(gles, "glCheckFramebufferStatus");
	/* GLES 扩展函数不在 .so 的导出符号表里，必须经 eglGetProcAddress 取；
	 * 之前用 dlsym 拿到 NULL，导致 blit 与零拷贝全部回落。 */
	typedef void *(*p_get_proc_t)(const char *);
	p_get_proc_t get_proc = (p_get_proc_t)dlsym(egl, "eglGetProcAddress");

	/* 依次尝试：EXT 扩展、NV 扩展、ES3 核心入口。 */
	p_blit = (p_gl_blit_t)dlsym(gles, "glBlitFramebufferEXT");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebufferEXT");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebufferNV");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebuffer");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)dlsym(gles, "glBlitFramebuffer");

	{
		typedef const unsigned char *(*p_get_string_t)(unsigned int);
		p_get_string_t get_string = (p_get_string_t)dlsym(gles, "glGetString");
		if (get_string) {
			const char *ver = (const char *)get_string(0x1F02); /* GL_VERSION */
			const char *ren = (const char *)get_string(0x1F01); /* GL_RENDERER */
			ahb_log("[ahb] GL_VERSION=%s GL_RENDERER=%s", ver ? ver : "?", ren ? ren : "?");
		}
	}

	p_egl_image_tex = (p_gl_egl_image_tex_t)dlsym(gles, "glEGLImageTargetTexture2DOES");
	if (!p_egl_image_tex && get_proc)
		p_egl_image_tex = (p_gl_egl_image_tex_t)get_proc("glEGLImageTargetTexture2DOES");

	p_egl_create_image = (p_egl_create_image_t)dlsym(egl, "eglCreateImageKHR");
	if (!p_egl_create_image && get_proc)
		p_egl_create_image = (p_egl_create_image_t)get_proc("eglCreateImageKHR");

	p_egl_native_buffer = (p_egl_native_buffer_t)dlsym(egl, "eglGetNativeClientBufferANDROID");
	if (!p_egl_native_buffer && get_proc)
		p_egl_native_buffer = (p_egl_native_buffer_t)get_proc("eglGetNativeClientBufferANDROID");

	if (!p_gen_tex || !p_gen_fbo || !p_bind_tex || !p_bind_fbo || !p_tex_param || !p_fbo_tex ||
	    !p_check_fbo || !p_blit || !p_egl_image_tex || !p_egl_create_image || !p_egl_native_buffer) {
		ahb_log("[ahb] 缺少 GL/EGL 入口（blit=%p image=%p nativebuf=%p）", (void *)p_blit,
			(void *)p_egl_create_image, (void *)p_egl_native_buffer);
		return 0;
	}
	return 1;
}

static int connect_socket(void)
{
	int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	if (fd < 0)
		return -1;

	struct sockaddr_un addr;
	memset(&addr, 0, sizeof(addr));
	addr.sun_family = AF_UNIX;
	addr.sun_path[0] = '\0'; /* abstract namespace */
	memcpy(addr.sun_path + 1, AHB_SOCKET_NAME, strlen(AHB_SOCKET_NAME));

	const socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(AHB_SOCKET_NAME));
	if (connect(fd, (struct sockaddr *)&addr, len) != 0) {
		close(fd);
		return -1;
	}
	return fd;
}

static egl_display_t current_display(void)
{
	typedef egl_display_t (*p_get_display_t)(void);
	void *egl = dlopen("libEGL.so", RTLD_LAZY | RTLD_NOLOAD);
	if (egl == NULL)
		egl = dlopen("libEGL.so", RTLD_LAZY);
	if (egl == NULL)
		return NULL;
	p_get_display_t get_display = (p_get_display_t)dlsym(egl, "eglGetCurrentDisplay");
	return get_display ? get_display() : NULL;
}

static int create_slot(int slot)
{
	AHardwareBuffer_Desc desc;
	memset(&desc, 0, sizeof(desc));
	desc.width = (uint32_t)g_width;
	desc.height = (uint32_t)g_height;
	desc.layers = 1;
	desc.format = AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
	desc.usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE | AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER;

	if (AHardwareBuffer_allocate(&desc, &g_ahb[slot]) != 0 || g_ahb[slot] == NULL) {
		ahb_log("[ahb] AHardwareBuffer_allocate 失败（%dx%d）", g_width, g_height);
		return 0;
	}

	const egl_display_t dpy = current_display();
	const int attribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
	void *client_buffer = p_egl_native_buffer(g_ahb[slot]);
	if (dpy == NULL || client_buffer == NULL) {
		ahb_log("[ahb] 取得 native client buffer 失败");
		return 0;
	}
	egl_image_t img = p_egl_create_image(dpy, NULL, EGL_NATIVE_BUFFER_ANDROID, client_buffer, attribs);
	if (img == NULL) {
		ahb_log("[ahb] eglCreateImageKHR 失败");
		return 0;
	}

	p_gen_tex(1, &g_tex[slot]);
	p_bind_tex(GL_TEXTURE_2D, g_tex[slot]);
	p_egl_image_tex(GL_TEXTURE_2D, img);
	p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);

	p_gen_fbo(1, &g_fbo[slot]);
	p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
	p_fbo_tex(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_tex[slot], 0);
	const gl_enum_t status = p_check_fbo(GL_FRAMEBUFFER);
	p_bind_fbo(GL_FRAMEBUFFER, 0);
	p_bind_tex(GL_TEXTURE_2D, 0);

	if (status != GL_FRAMEBUFFER_COMPLETE) {
		ahb_log("[ahb] FBO 不完整 0x%x", (unsigned)status);
		return 0;
	}
	return 1;
}

int obs_ahb_ready(void)
{
	return g_ready;
}

int obs_ahb_start(int width, int height)
{
	if (g_ready && g_width == width && g_height == height)
		return 1;

	g_width = width;
	g_height = height;

	if (!load_syms())
		return 0;

	if (g_fd < 0) {
		g_fd = connect_socket();
		if (g_fd < 0) {
			static int logged;
			if (!logged) {
				ahb_log("[ahb] 连接 OBS 的 unix socket 失败（%s），回落到 TCP 回读", strerror(errno));
				logged = 1;
			}
			return 0;
		}
		ahb_log("[ahb] 已连接 OBS 零拷贝通道");
	}

	for (int i = 0; i < AHB_SLOTS; i++) {
		if (!create_slot(i)) {
			/* 释放已建好的槽位，整体退回回读路径 */
			for (int j = 0; j < AHB_SLOTS; j++) {
				if (g_ahb[j]) {
					AHardwareBuffer_release(g_ahb[j]);
					g_ahb[j] = NULL;
				}
			}
			close(g_fd);
			g_fd = -1;
			return 0;
		}
	}

	g_ready = 1;
	ahb_log("[ahb] 零拷贝就绪：%dx%d", g_width, g_height);
	return 1;
}

int obs_ahb_send_frame(int src_w, int src_h, unsigned long long timestamp_ns)
{
	if (!g_ready)
		return 0;

	const int slot = g_slot;
	g_slot ^= 1;

	p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, 0);
	p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_fbo[slot]);
	p_blit(0, 0, src_w, src_h, 0, g_height, g_width, 0, GL_COLOR_BUFFER_BIT, GL_LINEAR);
	p_bind_fbo(GL_FRAMEBUFFER, 0);

	struct ahb_header hdr;
	memset(&hdr, 0, sizeof(hdr));
	hdr.magic = AHB_MAGIC;
	hdr.version = AHB_VERSION;
	hdr.width = (uint32_t)g_width;
	hdr.height = (uint32_t)g_height;
	hdr.stride = (uint32_t)g_width * 4u;
	hdr.timestamp_ns = timestamp_ns;

	if (send(g_fd, &hdr, sizeof(hdr), MSG_NOSIGNAL) != (ssize_t)sizeof(hdr))
		return 0;
	if (AHardwareBuffer_sendHandleToUnixSocket(g_ahb[slot], g_fd) != 0) {
		ahb_log("[ahb] 发送句柄失败（%s）", strerror(errno));
		return 0;
	}
	return 1;
}
