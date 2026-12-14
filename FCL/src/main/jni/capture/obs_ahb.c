/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_ahb.c —— 零拷贝送帧（游戏 JVM 侧）
 *
 * 缓冲由 ART 侧（FclAhbHost）分配，指针与帧序号放在一个 mmap 共享结构里，
 * 因为两个 Java VM 在同一个进程里但不能互相调用。
 * 本侧只做：把默认帧缓冲 blit 进共享缓冲，然后推进序号；ART 侧的线程负责发 Binder。
 */
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include "obs_ahb.h"

#define TAG "OBSAHB"
#define FCL_AHB_IPC_PATH "/storage/emulated/0/FCL/obs_ahb_ipc.bin"
#define FCL_AHB_MAGIC 0x46434C41u /* 'FCLA' */

/* GL 最小类型 */
typedef unsigned int gl_enum_t;
typedef int gl_int_t;
typedef unsigned int gl_uint_t;
typedef int gl_sizei_t;
typedef void *egl_display_t;
typedef void *egl_image_t;
typedef int egl_int_t;

#define GL_TEXTURE_2D 0x0DE1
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
typedef void (*p_gl_tex_param_t)(gl_enum_t, gl_enum_t, gl_int_t);
typedef void (*p_gl_fbo_tex_t)(gl_enum_t, gl_enum_t, gl_enum_t, gl_uint_t, gl_int_t);
typedef gl_enum_t (*p_gl_check_t)(gl_enum_t);
typedef void (*p_gl_blit_t)(gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t,
			    gl_enum_t, gl_enum_t);
typedef void (*p_gl_egl_image_tex_t)(gl_enum_t, void *);
typedef egl_image_t (*p_egl_create_image_t)(egl_display_t, void *, egl_int_t, void *, const int *);
typedef void *(*p_egl_native_buffer_t)(AHardwareBuffer *);
typedef void (*p_gl_read_t)(gl_int_t, gl_int_t, gl_sizei_t, gl_sizei_t, gl_enum_t, gl_enum_t, void *);
static p_gl_read_t p_read;
static int g_pixel_checked;

static p_gl_gen_t p_gen_tex;
static p_gl_gen_t p_gen_fbo;
static p_gl_bind_t p_bind_tex;
static p_gl_bind_t p_bind_fbo;
static p_gl_tex_param_t p_tex_param;
static p_gl_fbo_tex_t p_fbo_tex;
static p_gl_check_t p_check_fbo;
static p_gl_blit_t p_blit;
static p_gl_egl_image_tex_t p_egl_image_tex;
static p_egl_create_image_t p_egl_create_image;
static p_egl_native_buffer_t p_egl_native_buffer;

#define AHB_SLOTS 2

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

static int g_ready;
static int g_width;
static int g_height;
static int g_slot;
static struct fcl_ahb_ipc *g_ipc;
static gl_uint_t g_tex[AHB_SLOTS];
static gl_uint_t g_fbo[AHB_SLOTS];
static AHardwareBuffer *g_ahb[AHB_SLOTS];

static void ahb_log(const char *fmt, ...)
{
	char line[400];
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

static int load_syms(void)
{
	void *gles = dlopen("libGLESv2.so", RTLD_LAZY | RTLD_NOLOAD);
	if (gles == NULL)
		gles = dlopen("libGLESv2.so", RTLD_LAZY);
	void *egl = dlopen("libEGL.so", RTLD_LAZY | RTLD_NOLOAD);
	if (egl == NULL)
		egl = dlopen("libEGL.so", RTLD_LAZY);
	if (gles == NULL || egl == NULL)
		return 0;

	typedef void *(*get_proc_t)(const char *);
	get_proc_t get_proc = (get_proc_t)dlsym(egl, "eglGetProcAddress");

	p_gen_tex = (p_gl_gen_t)dlsym(gles, "glGenTextures");
	p_gen_fbo = (p_gl_gen_t)dlsym(gles, "glGenFramebuffers");
	p_bind_tex = (p_gl_bind_t)dlsym(gles, "glBindTexture");
	p_bind_fbo = (p_gl_bind_t)dlsym(gles, "glBindFramebuffer");
	p_tex_param = (p_gl_tex_param_t)dlsym(gles, "glTexParameteri");
	p_fbo_tex = (p_gl_fbo_tex_t)dlsym(gles, "glFramebufferTexture2D");
	p_check_fbo = (p_gl_check_t)dlsym(gles, "glCheckFramebufferStatus");

	p_blit = (p_gl_blit_t)dlsym(gles, "glBlitFramebufferEXT");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebufferEXT");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebufferNV");
	if (!p_blit && get_proc)
		p_blit = (p_gl_blit_t)get_proc("glBlitFramebuffer");

	p_egl_image_tex = (p_gl_egl_image_tex_t)dlsym(gles, "glEGLImageTargetTexture2DOES");
	if (!p_egl_image_tex && get_proc)
		p_egl_image_tex = (p_gl_egl_image_tex_t)get_proc("glEGLImageTargetTexture2DOES");

	p_egl_create_image = (p_egl_create_image_t)dlsym(egl, "eglCreateImageKHR");
	if (!p_egl_create_image && get_proc)
		p_egl_create_image = (p_egl_create_image_t)get_proc("eglCreateImageKHR");

	p_read = (p_gl_read_t)dlsym(gles, "glReadPixels");
	p_egl_native_buffer = (p_egl_native_buffer_t)dlsym(egl, "eglGetNativeClientBufferANDROID");
	if (!p_egl_native_buffer && get_proc)
		p_egl_native_buffer = (p_egl_native_buffer_t)get_proc("eglGetNativeClientBufferANDROID");

	if (!p_gen_tex || !p_gen_fbo || !p_bind_tex || !p_bind_fbo || !p_tex_param || !p_fbo_tex ||
	    !p_check_fbo || !p_blit || !p_egl_image_tex || !p_egl_create_image || !p_egl_native_buffer)
		return 0;
	return 1;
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

static int map_ipc(void)
{
	if (g_ipc)
		return 1;
	int fd = open(FCL_AHB_IPC_PATH, O_RDWR);
	if (fd < 0)
		return 0;
	void *p = mmap(NULL, sizeof(struct fcl_ahb_ipc), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
	close(fd);
	if (p == MAP_FAILED)
		return 0;
	g_ipc = (struct fcl_ahb_ipc *)p;
	if (g_ipc->magic != FCL_AHB_MAGIC)
		return 0;
	return 1;
}

static int create_slot(int slot)
{
	AHardwareBuffer *ahb = (AHardwareBuffer *)(uintptr_t)g_ipc->ptr[slot];
	if (!ahb)
		return 0;
	AHardwareBuffer_acquire(ahb);
	g_ahb[slot] = ahb;

	const egl_display_t dpy = current_display();
	const int attribs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
	void *client_buffer = p_egl_native_buffer(ahb);
	if (dpy == NULL || client_buffer == NULL)
		return 0;
	egl_image_t img = p_egl_create_image(dpy, NULL, EGL_NATIVE_BUFFER_ANDROID, client_buffer, attribs);
	if (img == NULL)
		return 0;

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
	return status == GL_FRAMEBUFFER_COMPLETE;
}

int obs_ahb_ready(void)
{
	return g_ready;
}

int obs_ahb_start(int width, int height)
{
	(void)width;
	(void)height;

	if (g_ready)
		return 1;
	if (!map_ipc() || !g_ipc->ready) {
		static int logged;
		if (!logged && g_ipc) {
			ahb_log("[ahb] 等待 ART 侧注册共享缓冲");
			logged = 1;
		}
		return 0;
	}
	if (!load_syms()) {
		static int logged2;
		if (!logged2) {
			ahb_log("[ahb] GL/EGL 入口不全，零拷贝不可用");
			logged2 = 1;
		}
		return 0;
	}

	g_width = (int)g_ipc->width;
	g_height = (int)g_ipc->height;
	for (int i = 0; i < AHB_SLOTS; i++) {
		if (!create_slot(i)) {
			ahb_log("[ahb] 第 %d 块共享缓冲挂载失败", i);
			return 0;
		}
	}
	g_ready = 1;
	ahb_log("[ahb] 零拷贝就绪：%dx%d（ART 侧注册的缓冲）", g_width, g_height);
	return 1;
}

int obs_ahb_send_frame(int src_w, int src_h, unsigned long long timestamp_ns)
{
	(void)timestamp_ns;
	if (!g_ready || src_w <= 0 || src_h <= 0)
		return 0;

	const int slot = g_slot;
	g_slot ^= 1;

	p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, 0);
	p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_fbo[slot]);
	p_blit(0, 0, src_w, src_h, 0, g_height, g_width, 0, GL_COLOR_BUFFER_BIT, GL_LINEAR);
	p_bind_fbo(GL_FRAMEBUFFER, 0);

	if (!g_pixel_checked && p_read) {
		g_pixel_checked = 1;
		p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, g_fbo[slot]);
		unsigned char px[4] = {0, 0, 0, 0};
		p_read(g_width / 2, g_height / 2, 1, 1, 0x1908 /* GL_RGBA */, 0x1401 /* UNSIGNED_BYTE */,
		       px);
		p_bind_fbo(GL_FRAMEBUFFER, 0);
		ahb_log("[ahb] blit 后中心像素 RGBA=%u,%u,%u,%u", px[0], px[1], px[2], px[3]);
	}

	g_ipc->slot = (uint32_t)slot;
	__atomic_add_fetch(&g_ipc->seq, 1, __ATOMIC_RELEASE);
	return 1;
}
