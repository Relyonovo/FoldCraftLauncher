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
#include <limits.h>
#include <linux/futex.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "obs_ahb.h"

#define TAG "OBSAHB"
#define FCL_AHB_IPC_PATH "/storage/emulated/0/FCL/obs_ahb_ipc.bin"
#define FCL_AHB_MAGIC 0x46434C41u /* 'FCLA' */
#define FCL_AHB_VERSION 2u

/* GL 最小类型 */
typedef unsigned int gl_enum_t;
typedef int gl_int_t;
typedef unsigned int gl_uint_t;
typedef int gl_sizei_t;
typedef void *egl_display_t;
typedef void *egl_image_t;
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
#define EGL_SYNC_NATIVE_FENCE_ANDROID 0x3144
#define EGL_NO_NATIVE_FENCE_FD_ANDROID (-1)

typedef void (*p_gl_gen_t)(gl_sizei_t, gl_uint_t *);
typedef void (*p_gl_get_int_t)(gl_enum_t, gl_int_t *);
static p_gl_get_int_t p_get_int;
typedef void (*p_gl_tex_image_fn_t)(gl_enum_t, gl_int_t, gl_int_t, gl_sizei_t, gl_sizei_t, gl_int_t,
				   gl_enum_t, gl_enum_t, const void *);
static p_gl_tex_image_fn_t p_tex_image;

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

/* EGL native fence（GPU 写完 → OBS 再读） */
typedef void *egl_sync_t;
typedef egl_sync_t (*p_egl_create_sync_t)(egl_display_t, gl_enum_t, const int *);
typedef gl_int_t (*p_egl_dup_fence_t)(egl_display_t, egl_sync_t);
typedef void (*p_egl_destroy_sync_t)(egl_display_t, egl_sync_t);
typedef egl_display_t (*p_egl_get_display_fn_t)(void);
typedef void (*p_gl_flush_t)(void);
static p_egl_create_sync_t p_egl_create_sync;
static p_egl_dup_fence_t p_egl_dup_fence;
static p_egl_destroy_sync_t p_egl_destroy_sync;
static p_egl_get_display_fn_t p_egl_get_display;
static p_gl_flush_t p_gl_flush;

/* 状态保存/恢复与探针所需 */
typedef void (*p_gl_get_attrib_iv_t)(gl_uint_t, gl_enum_t, gl_int_t *);
typedef void (*p_gl_get_attrib_ptrv_t)(gl_uint_t, gl_enum_t, void **);
typedef void (*p_gl_disable_attrib_t)(gl_uint_t);
typedef gl_enum_t (*p_gl_get_error_t)(void);
static p_gl_get_attrib_iv_t p_get_vertex_attrib_iv;
static p_gl_get_attrib_ptrv_t p_get_vertex_attrib_ptr;
static p_gl_disable_attrib_t p_disable_vertex_attrib;
static p_gl_get_error_t p_get_error;

/* 着色器绘制所需（把窗口画面拷进纹理后画进共享缓冲） */
typedef unsigned int gl_uint_t2;
typedef void (*p_gl_shader_src_t)(gl_uint_t, int, const char *const *, const int *);
typedef gl_uint_t (*p_gl_create_t)(gl_enum_t);
typedef void (*p_gl_shader_iv_t)(gl_uint_t, gl_enum_t, gl_int_t *);
typedef void (*p_gl_attach_t)(gl_uint_t, gl_uint_t);
typedef void (*p_gl_link_t)(gl_uint_t);
typedef void (*p_gl_use_t)(gl_uint_t);
typedef gl_int_t (*p_gl_get_loc_t)(gl_uint_t, const char *);
typedef void (*p_gl_uniform1i_t)(gl_int_t, gl_int_t);
typedef void (*p_gl_attrib_ptr_t)(gl_uint_t, gl_int_t, gl_enum_t, unsigned char, gl_int_t, const void *);
typedef void (*p_gl_enable_attr_t)(gl_uint_t);
typedef void (*p_gl_gen_buf_t)(gl_sizei_t, gl_uint_t *);
typedef void (*p_gl_bind_buf_t)(gl_enum_t, gl_uint_t);
typedef void (*p_gl_buf_data_t)(gl_enum_t, long, const void *, gl_enum_t);
typedef void (*p_gl_draw_t)(gl_enum_t, gl_int_t, gl_int_t);
typedef void (*p_gl_viewport_t)(gl_int_t, gl_int_t, gl_sizei_t, gl_sizei_t);
typedef void (*p_gl_active_tex_t)(gl_enum_t);
typedef void (*p_gl_enable_t)(gl_enum_t);
typedef unsigned char (*p_gl_is_enabled_t)(gl_enum_t);
typedef void (*p_gl_copy_tex_sub_t)(gl_enum_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_int_t, gl_sizei_t,
				    gl_sizei_t);

static p_gl_create_t p_create_shader;
typedef void (*p_gl_compile_t)(gl_uint_t);
typedef void (*p_gl_attach_fn_t)(gl_uint_t, gl_uint_t);
static p_gl_compile_t p_compile_shader;
typedef gl_uint_t (*p_gl_create_prog_t)(void);
static p_gl_create_prog_t p_create_program;
static p_gl_attach_fn_t p_attach_shader;
static p_gl_shader_src_t p_shader_source;
static p_gl_shader_iv_t p_get_shader_iv;
static p_gl_link_t p_link_program;
static p_gl_shader_iv_t p_get_program_iv;
static p_gl_use_t p_use_program;
static p_gl_get_loc_t p_get_attrib_loc;
static p_gl_get_loc_t p_get_uniform_loc;
static p_gl_uniform1i_t p_uniform1i;
static p_gl_attrib_ptr_t p_vertex_attrib_ptr;
static p_gl_enable_attr_t p_enable_vertex_attrib;
static p_gl_gen_buf_t p_gen_buffer;
static p_gl_bind_buf_t p_bind_buffer;
static p_gl_buf_data_t p_buffer_data;
static p_gl_draw_t p_draw_arrays;
static p_gl_viewport_t p_viewport;
static p_gl_active_tex_t p_active_texture;
static p_gl_enable_t p_enable;
static p_gl_is_enabled_t p_is_enabled;
typedef void (*p_gl_disable_t)(gl_enum_t);
static p_gl_disable_t p_disable;
static p_gl_copy_tex_sub_t p_copy_tex_sub;

#define GL_VERTEX_SHADER 0x8B31
#define GL_FRAGMENT_SHADER 0x8B30
#define GL_COMPILE_STATUS 0x8B81
#define GL_LINK_STATUS 0x8B82
#define GL_ARRAY_BUFFER 0x8892
#define GL_STATIC_DRAW 0x88E4
#define GL_TRIANGLE_STRIP 0x0005
#define GL_FLOAT 0x1406
#define GL_DEPTH_TEST 0x0B71
#define GL_BLEND 0x0BE2
#define GL_CULL_FACE 0x0B44
#define GL_SCISSOR_TEST 0x0C11
#define GL_SAMPLES 0x80A9
#define GL_READ_BUFFER 0x0C02
#define GL_TEXTURE0 0x84C0
#define GL_CURRENT_PROGRAM 0x8B8D
#define GL_ARRAY_BUFFER_BINDING 0x8894
#define GL_TEXTURE_BINDING_2D 0x8069
#define GL_VIEWPORT 0x0BA2
#define GL_FRAMEBUFFER 0x8D40
#define GL_FRAMEBUFFER_BINDING 0x8CA6
#define GL_READ_FRAMEBUFFER_BINDING 0x8CAA
#define GL_ACTIVE_TEXTURE 0x84E0
#define GL_VERTEX_ATTRIB_ARRAY_ENABLED 0x8622
#define GL_VERTEX_ATTRIB_ARRAY_SIZE 0x8623
#define GL_VERTEX_ATTRIB_ARRAY_STRIDE 0x8624
#define GL_VERTEX_ATTRIB_ARRAY_TYPE 0x8625
#define GL_VERTEX_ATTRIB_ARRAY_NORMALIZED 0x886A
#define GL_VERTEX_ATTRIB_ARRAY_POINTER 0x8645
#define GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING 0x889F

static gl_uint_t g_quad_prog;
static gl_uint_t g_quad_vbo;
static gl_uint_t g_scale_tex;
static int g_scale_w;
static int g_scale_h;
/* blit 缩放路径（item3）：当前 READ 帧缓冲 → g_width×g_height 普通纹理 → quad 1:1 画进 AHB */
static gl_uint_t g_blit_tex;
static gl_uint_t g_blit_fbo;
static int g_blit_w;
static int g_blit_h;
/* 2026-12-15 实测：glBlitFramebuffer 从默认帧缓冲读源在这套 FCL/GL4ES/Mali 上下文里
 * 静默无效（samples=0、dst 两种方向都试过、glGetError=0，同一帧 glCopyTexSubImage2D 却有画面）。
 * 保留代码但默认关闭，走 copy→quad 路径。 */
static int g_blit_enabled = 0;
/* 0 = 目标矩形 (0,0,w,h)；1 = 翻转的 (0,h,w,0)（CPU GPU-缩放路径用的写法） */
static int g_blit_dst_flip;
static gl_int_t g_loc_pos = -1;
static gl_int_t g_loc_uv = -1;
static gl_int_t g_loc_tex = -1;

/* 把当前默认帧缓冲拷进普通纹理，再用四边形画进共享缓冲（blit 对 EGLImage 无效）。 */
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

#define AHB_SLOTS 3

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
	volatile uint64_t ptr[AHB_SLOTS];
	volatile int32_t fence_fd[AHB_SLOTS];
};

static int g_ready;
static int g_width;
static int g_height;
static int g_slot;
static struct fcl_ahb_ipc *g_ipc;
static gl_uint_t g_tex[AHB_SLOTS];
static gl_uint_t g_fbo[AHB_SLOTS];
static AHardwareBuffer *g_ahb[AHB_SLOTS];

static gl_uint_t g_probe_tex;
static gl_uint_t g_probe_fbo;
static int g_probe_next;
static unsigned long long g_frames_sent;

struct vao_attrib_state {
	gl_uint_t loc;
	gl_int_t enabled;
	gl_int_t size;
	gl_int_t type;
	gl_int_t normalized;
	gl_int_t stride;
	gl_int_t buffer;
	void *ptr;
};

static void save_attrib(struct vao_attrib_state *st, gl_uint_t loc)
{
	memset(st, 0, sizeof(*st));
	st->loc = loc;
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_ENABLED, &st->enabled);
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_SIZE, &st->size);
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_TYPE, &st->type);
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_NORMALIZED, &st->normalized);
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_STRIDE, &st->stride);
	p_get_vertex_attrib_iv(loc, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING, &st->buffer);
	p_get_vertex_attrib_ptr(loc, GL_VERTEX_ATTRIB_ARRAY_POINTER, &st->ptr);
}

static void restore_attrib(const struct vao_attrib_state *st)
{
	p_bind_buffer(GL_ARRAY_BUFFER, (gl_uint_t)st->buffer);
	p_vertex_attrib_ptr(st->loc, st->size, (gl_enum_t)st->type, (unsigned char)st->normalized,
			    st->stride, st->ptr);
	if (st->enabled)
		p_enable_vertex_attrib(st->loc);
	else if (p_disable_vertex_attrib)
		p_disable_vertex_attrib(st->loc);
}

static void ahb_log(const char *fmt, ...);

/* 从共享缓冲的中央取 1 像素：先在 GPU 内拷到普通纹理，再从普通 FBO 读回。
 * 不能直接对 AHardwareBuffer 的 FBO 调 glReadPixels —— 缓冲没有 CPU 读用途时会失败或读到 0。 */
static void probe_slot(int slot, unsigned long long frame)
{
	if (p_get_error) {
		for (int i = 0; i < 8; i++) {
			if (p_get_error() == 0)
				break;
		}
	}
	if (!p_read || !p_gen_tex || !p_tex_image || !p_gen_fbo || !p_fbo_tex || !p_check_fbo ||
	    !p_bind_tex || !p_bind_fbo || !p_copy_tex_sub)
		return;

	if (!g_probe_tex) {
		p_gen_tex(1, &g_probe_tex);
		p_bind_tex(GL_TEXTURE_2D, g_probe_tex);
		p_tex_image(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
		p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
		p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		p_gen_fbo(1, &g_probe_fbo);
		p_bind_fbo(GL_FRAMEBUFFER, g_probe_fbo);
		p_fbo_tex(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_probe_tex, 0);
		if (p_check_fbo(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
			ahb_log("[ahb] 探针 FBO 不完整");
			return;
		}
	}

	p_bind_tex(GL_TEXTURE_2D, g_probe_tex);
	p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
	p_copy_tex_sub(GL_TEXTURE_2D, 0, 0, 0, g_width / 2, g_height / 2, 1, 1);
	p_bind_fbo(GL_FRAMEBUFFER, g_probe_fbo);
	unsigned char px[4] = {0, 0, 0, 0};
	p_read(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	const gl_enum_t err = p_get_error ? p_get_error() : 0;
	ahb_log("[ahb] 第 %llu 帧中心像素 RGBA=%u,%u,%u,%u（glGetError=0x%x）", frame, px[0], px[1],
		px[2], px[3], err);
	p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
}

/* 从任意 FBO 读中心 1 像素（先 GPU 拷到 1x1 普通纹理再 readPixels，避开直接读 AHB 的问题）。 */
static int probe_read_pixel(int fbo, gl_int_t x, gl_int_t y, unsigned char px[4])
{
	if (!p_read || !p_gen_tex || !p_tex_image || !p_gen_fbo || !p_fbo_tex || !p_check_fbo ||
	    !p_bind_tex || !p_bind_fbo || !p_copy_tex_sub)
		return 0;
	if (!g_probe_tex) {
		p_gen_tex(1, &g_probe_tex);
		p_bind_tex(GL_TEXTURE_2D, g_probe_tex);
		p_tex_image(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
		p_gen_fbo(1, &g_probe_fbo);
		p_bind_fbo(GL_FRAMEBUFFER, g_probe_fbo);
		p_fbo_tex(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_probe_tex, 0);
		if (p_check_fbo(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
			return 0;
	}
	p_bind_tex(GL_TEXTURE_2D, g_probe_tex);
	p_bind_fbo(GL_FRAMEBUFFER, (gl_uint_t)fbo);
	p_copy_tex_sub(GL_TEXTURE_2D, 0, 0, 0, x, y, 1, 1);
	p_bind_fbo(GL_FRAMEBUFFER, g_probe_fbo);
	p_read(0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, px);
	return 1;
}

static int setup_quad(void);

static int draw_into_slot(int slot, int src_w, int src_h)
{
	if (!setup_quad() || !p_copy_tex_sub || !p_use_program || !p_bind_buffer ||
	    !p_vertex_attrib_ptr || !p_enable_vertex_attrib || !p_draw_arrays || !p_viewport ||
	    !p_get_int || !p_enable || !p_is_enabled || !p_gen_tex || !p_bind_tex ||
	    !p_tex_image || !p_tex_param || !p_active_texture || !p_uniform1i || !p_bind_fbo ||
	    !p_get_vertex_attrib_iv || !p_get_vertex_attrib_ptr || !p_disable_vertex_attrib ||
	    !p_get_error)
		return 0;

	/* 先把会被改动的 GL 状态全存下来：游戏（GL4ES）自己也缓存这些状态，
	 * 漏恢复任何一项都会在下一帧冒出花屏/闪烁。 */
	gl_int_t prev_prog = 0, prev_fbo = 0, prev_vp[4] = {0, 0, 0, 0};
	gl_int_t prev_active_tex = 0, prev_tex2d = 0, prev_array_buf = 0;
	p_get_int(GL_CURRENT_PROGRAM, &prev_prog);
	p_get_int(GL_FRAMEBUFFER_BINDING, &prev_fbo);
	/* ES3 有独立的 READ 绑定：GL4ES swap 时 DRAW=0 但 READ 可能是它的屏幕 FBO，
	 * 旧 copy 路径读的就是 READ，所以 blit 的源必须是这里的 READ 值，不是 DRAW。 */
	gl_int_t prev_read_fbo = prev_fbo;
	if (p_get_error) {
		p_get_int(GL_READ_FRAMEBUFFER_BINDING, &prev_read_fbo);
		if (p_get_error() != 0)
			prev_read_fbo = prev_fbo;
	}
	p_get_int(GL_VIEWPORT, prev_vp);
	p_get_int(GL_ACTIVE_TEXTURE, &prev_active_tex);
	p_active_texture(GL_TEXTURE0);
	p_get_int(GL_TEXTURE_BINDING_2D, &prev_tex2d);
	p_get_int(GL_ARRAY_BUFFER_BINDING, &prev_array_buf);

	struct vao_attrib_state attrib[2];
	save_attrib(&attrib[0], (gl_uint_t)g_loc_pos);
	save_attrib(&attrib[1], (gl_uint_t)g_loc_uv);

	const unsigned char had_depth = p_is_enabled(GL_DEPTH_TEST);
	const unsigned char had_blend = p_is_enabled(GL_BLEND);
	const unsigned char had_cull = p_is_enabled(GL_CULL_FACE);
	const unsigned char had_scissor = p_is_enabled(GL_SCISSOR_TEST);
	/* 画四边形期间关掉会干扰的状态；结束时按原样恢复。
	 * scissor 也关掉：glBlitFramebuffer 会被 scissor 裁剪。 */
	if (p_disable) {
		p_disable(GL_DEPTH_TEST);
		p_disable(GL_BLEND);
		p_disable(GL_CULL_FACE);
		p_disable(GL_SCISSOR_TEST);
	}

	/* 优先 blit 缩放：当前 READ 帧缓冲直接缩放进 g_width×g_height 的普通纹理（省整屏 copy）。
	 * FBO 不完整或第 600 帧采样全黑时自动回退到整屏 copy 路径（g_scale_tex）。 */
	int used_blit = 0;
	if (g_blit_enabled && p_blit) {
		if (!g_blit_tex) {
			p_gen_tex(1, &g_blit_tex);
			p_bind_tex(GL_TEXTURE_2D, g_blit_tex);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		}
		p_bind_tex(GL_TEXTURE_2D, g_blit_tex);
		if (g_blit_w != g_width || g_blit_h != g_height) {
			p_tex_image(GL_TEXTURE_2D, 0, GL_RGBA, (gl_sizei_t)g_width, (gl_sizei_t)g_height, 0,
				    GL_RGBA, GL_UNSIGNED_BYTE, NULL);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
			g_blit_w = g_width;
			g_blit_h = g_height;
		}
		if (!g_blit_fbo) {
			p_gen_fbo(1, &g_blit_fbo);
			p_bind_fbo(GL_FRAMEBUFFER, g_blit_fbo);
			p_fbo_tex(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_blit_tex, 0);
			if (p_check_fbo(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
				ahb_log("[ahb] blit 缩放 FBO 不完整，本会话回退 copy 路径");
				g_blit_enabled = 0;
			}
		}
		if (g_blit_enabled) {
			static int blit_info_logged;
			if (!blit_info_logged && p_get_int) {
				blit_info_logged = 1;
				gl_int_t samples = -1, read_buf = -1;
				p_get_int(GL_SAMPLES, &samples);
				p_get_int(GL_READ_BUFFER, &read_buf);
				ahb_log("[ahb] blit 环境：samples=%d read_buffer=0x%x（默认帧缓冲）",
					(int)samples, (unsigned)read_buf);
				if (p_get_error)
					while (p_get_error() != 0) {
					}
			}
			p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, (gl_uint_t)prev_read_fbo);
			p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_blit_fbo);
			if (p_get_error) {
				for (int i = 0; i < 8; i++)
					if (p_get_error() == 0)
						break;
			}
			if (g_blit_dst_flip)
				p_blit(0, 0, src_w, src_h, 0, g_height, g_width, 0, GL_COLOR_BUFFER_BIT,
				       GL_LINEAR);
			else
				p_blit(0, 0, src_w, src_h, 0, 0, g_width, g_height, GL_COLOR_BUFFER_BIT,
				       GL_LINEAR);
			used_blit = 1;
			if (p_get_error) {
				const gl_enum_t bit_err = p_get_error();
				static int blit_err_logged;
				if (bit_err != 0 && blit_err_logged < 3) {
					blit_err_logged++;
					gl_int_t samples = -1;
					if (p_get_int)
						p_get_int(GL_SAMPLES, &samples);
					while (p_get_error && p_get_error() != 0) {
					}
					ahb_log("[ahb] blit 报错 0x%x：src=%dx%d dst=%dx%d samples=%d read_fbo=%d",
						(unsigned)bit_err, src_w, src_h, g_width, g_height,
						(int)samples, (int)prev_read_fbo);
				}
			}
		}
	}

	if (!used_blit) {
		/* 已验证的 copy 路径：当前 READ 帧缓冲 → 整屏普通纹理，再由 quad 缩放进 AHB。 */
		if (!g_scale_tex) {
			p_gen_tex(1, &g_scale_tex);
			p_bind_tex(GL_TEXTURE_2D, g_scale_tex);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
			p_tex_param(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
		}
		p_bind_tex(GL_TEXTURE_2D, g_scale_tex);
		if (g_scale_w != src_w || g_scale_h != src_h) {
			p_tex_image(GL_TEXTURE_2D, 0, GL_RGBA, (gl_sizei_t)src_w, (gl_sizei_t)src_h, 0,
				    GL_RGBA, GL_UNSIGNED_BYTE, NULL);
			g_scale_w = src_w;
			g_scale_h = src_h;
		}
		p_copy_tex_sub(GL_TEXTURE_2D, 0, 0, 0, 0, 0, (gl_sizei_t)src_w, (gl_sizei_t)src_h);
	}

	p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
	p_viewport(0, 0, (gl_sizei_t)g_width, (gl_sizei_t)g_height);
	p_use_program(g_quad_prog);
	p_active_texture(GL_TEXTURE0);
	p_bind_tex(GL_TEXTURE_2D, used_blit ? g_blit_tex : g_scale_tex);
	p_uniform1i(g_loc_tex, 0);
	p_bind_buffer(GL_ARRAY_BUFFER, g_quad_vbo);
	p_vertex_attrib_ptr((gl_uint_t)g_loc_pos, 2, GL_FLOAT, 0, 16, (const void *)0);
	p_vertex_attrib_ptr((gl_uint_t)g_loc_uv, 2, GL_FLOAT, 0, 16, (const void *)(uintptr_t)8);
	p_enable_vertex_attrib((gl_uint_t)g_loc_pos);
	p_enable_vertex_attrib((gl_uint_t)g_loc_uv);
	p_draw_arrays(GL_TRIANGLE_STRIP, 0, 4);

	g_frames_sent++;
	if (used_blit && (g_frames_sent == 60 || g_frames_sent == 120 || g_frames_sent == 600 ||
			  g_frames_sent == 1200 || g_frames_sent == 2400)) {
		unsigned char spx[4] = {0, 0, 0, 0};
		unsigned char bpx[4] = {0, 0, 0, 0};
		probe_read_pixel(prev_read_fbo, src_w / 2, src_h / 2, spx);
		probe_read_pixel((int)g_blit_fbo, g_blit_w / 2, g_blit_h / 2, bpx);
		ahb_log("[ahb] blit 对比第 %llu 帧：源 RGBA=%u,%u,%u,%u / blit RGBA=%u,%u,%u,%u",
			g_frames_sent, spx[0], spx[1], spx[2], spx[3], bpx[0], bpx[1], bpx[2], bpx[3]);
		p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
		/* 只有「源有画面、blit 全黑」才算 blit 失败（加载画面时两者都是黑的，不判） */
		if ((spx[0] | spx[1] | spx[2]) != 0 && (bpx[0] | bpx[1] | bpx[2]) == 0) {
			/* 先试另一种目标矩形写法（翻转 y），看是不是 dst 方向的问题 */
			unsigned char apx[4] = {0, 0, 0, 0};
			p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, (gl_uint_t)prev_read_fbo);
			p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_blit_fbo);
			if (g_blit_dst_flip)
				p_blit(0, 0, src_w, src_h, 0, 0, g_width, g_height, GL_COLOR_BUFFER_BIT,
				       GL_LINEAR);
			else
				p_blit(0, 0, src_w, src_h, 0, g_height, g_width, 0, GL_COLOR_BUFFER_BIT,
				       GL_LINEAR);
			p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
			probe_read_pixel((int)g_blit_fbo, g_blit_w / 2, g_blit_h / 2, apx);
			ahb_log("[ahb] 翻转 dst 重试 blit：RGBA=%u,%u,%u,%u（原写法 flip=%d）", apx[0],
				apx[1], apx[2], apx[3], g_blit_dst_flip);
			p_bind_fbo(GL_FRAMEBUFFER, g_fbo[slot]);
			if ((apx[0] | apx[1] | apx[2]) != 0) {
				g_blit_dst_flip = !g_blit_dst_flip;
				ahb_log("[ahb] 改用 flip=%d 的 dst 矩形继续 blit", g_blit_dst_flip);
			} else {
				static int blit_zero_count;
				if (++blit_zero_count >= 2) {
					g_blit_enabled = 0;
					ahb_log("[ahb] 两种 dst 写法都全黑，本会话回退 copy 路径");
				}
			}
		}
	}
	static const unsigned long long probe_at[] = {120, 600, 1200, 2400};
	if (g_probe_next < (int)(sizeof(probe_at) / sizeof(probe_at[0])) &&
	    g_frames_sent >= probe_at[g_probe_next]) {
		probe_slot(slot, g_frames_sent);
		g_probe_next++;
	}

	if (p_enable) {
		if (had_depth)
			p_enable(GL_DEPTH_TEST);
		if (had_blend)
			p_enable(GL_BLEND);
		if (had_cull)
			p_enable(GL_CULL_FACE);
		if (had_scissor)
			p_enable(GL_SCISSOR_TEST);
	}

	restore_attrib(&attrib[0]);
	restore_attrib(&attrib[1]);
	p_bind_buffer(GL_ARRAY_BUFFER, (gl_uint_t)prev_array_buf);
	p_use_program((gl_uint_t)prev_prog);
	p_bind_fbo(GL_FRAMEBUFFER, (gl_uint_t)prev_fbo);
	if (prev_read_fbo != prev_fbo)
		p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, (gl_uint_t)prev_read_fbo);
	p_viewport(prev_vp[0], prev_vp[1], (gl_sizei_t)prev_vp[2], (gl_sizei_t)prev_vp[3]);
	p_bind_tex(GL_TEXTURE_2D, (gl_uint_t)prev_tex2d);
	p_active_texture((gl_uint_t)prev_active_tex);
	return 1;
}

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

	p_get_int = (p_gl_get_int_t)dlsym(gles, "glGetIntegerv");
	p_tex_image = (p_gl_tex_image_fn_t)dlsym(gles, "glTexImage2D");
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

	/* 着色器绘制所需的入口：缺失则退回 blit（虽然会黑，但不会崩） */
	p_create_shader = (p_gl_create_t)dlsym(gles, "glCreateShader");
	p_compile_shader = (p_gl_compile_t)dlsym(gles, "glCompileShader");
	p_create_program = (p_gl_create_prog_t)dlsym(gles, "glCreateProgram");
	p_attach_shader = (p_gl_attach_fn_t)dlsym(gles, "glAttachShader");
	p_shader_source = (p_gl_shader_src_t)dlsym(gles, "glShaderSource");
	p_get_shader_iv = (p_gl_shader_iv_t)dlsym(gles, "glGetShaderiv");
	p_link_program = (p_gl_link_t)dlsym(gles, "glLinkProgram");
	p_get_program_iv = (p_gl_shader_iv_t)dlsym(gles, "glGetProgramiv");
	p_use_program = (p_gl_use_t)dlsym(gles, "glUseProgram");
	p_get_attrib_loc = (p_gl_get_loc_t)dlsym(gles, "glGetAttribLocation");
	p_get_uniform_loc = (p_gl_get_loc_t)dlsym(gles, "glGetUniformLocation");
	p_uniform1i = (p_gl_uniform1i_t)dlsym(gles, "glUniform1i");
	p_vertex_attrib_ptr = (p_gl_attrib_ptr_t)dlsym(gles, "glVertexAttribPointer");
	p_enable_vertex_attrib = (p_gl_enable_attr_t)dlsym(gles, "glEnableVertexAttribArray");
	p_gen_buffer = (p_gl_gen_buf_t)dlsym(gles, "glGenBuffers");
	p_bind_buffer = (p_gl_bind_buf_t)dlsym(gles, "glBindBuffer");
	p_buffer_data = (p_gl_buf_data_t)dlsym(gles, "glBufferData");
	p_draw_arrays = (p_gl_draw_t)dlsym(gles, "glDrawArrays");
	p_viewport = (p_gl_viewport_t)dlsym(gles, "glViewport");
	p_active_texture = (p_gl_active_tex_t)dlsym(gles, "glActiveTexture");
	p_enable = (p_gl_enable_t)dlsym(gles, "glEnable");
	p_is_enabled = (p_gl_is_enabled_t)dlsym(gles, "glIsEnabled");
	p_disable = (p_gl_disable_t)dlsym(gles, "glDisable");
	p_copy_tex_sub = (p_gl_copy_tex_sub_t)dlsym(gles, "glCopyTexSubImage2D");
	p_get_vertex_attrib_iv = (p_gl_get_attrib_iv_t)dlsym(gles, "glGetVertexAttribiv");
	p_get_vertex_attrib_ptr = (p_gl_get_attrib_ptrv_t)dlsym(gles, "glGetVertexAttribPointerv");
	p_disable_vertex_attrib = (p_gl_disable_attrib_t)dlsym(gles, "glDisableVertexAttribArray");
	p_get_error = (p_gl_get_error_t)dlsym(gles, "glGetError");
	p_gl_flush = (p_gl_flush_t)dlsym(gles, "glFlush");
	if (get_proc) {
		p_egl_create_sync = (p_egl_create_sync_t)get_proc("eglCreateSyncKHR");
		p_egl_dup_fence = (p_egl_dup_fence_t)get_proc("eglDupNativeFenceFDANDROID");
		p_egl_destroy_sync = (p_egl_destroy_sync_t)get_proc("eglDestroySyncKHR");
	}
	if (!p_egl_create_sync)
		p_egl_create_sync = (p_egl_create_sync_t)dlsym(egl, "eglCreateSyncKHR");
	if (!p_egl_dup_fence)
		p_egl_dup_fence = (p_egl_dup_fence_t)dlsym(egl, "eglDupNativeFenceFDANDROID");
	if (!p_egl_destroy_sync)
		p_egl_destroy_sync = (p_egl_destroy_sync_t)dlsym(egl, "eglDestroySyncKHR");
	p_egl_get_display = (p_egl_get_display_fn_t)dlsym(egl, "eglGetCurrentDisplay");
	if (!p_create_shader || !p_create_program || !p_compile_shader || !p_attach_shader || !p_shader_source || !p_get_shader_iv || !p_link_program ||
	    !p_get_program_iv || !p_use_program || !p_get_attrib_loc || !p_get_uniform_loc ||
	    !p_uniform1i || !p_vertex_attrib_ptr || !p_enable_vertex_attrib || !p_gen_buffer ||
	    !p_bind_buffer || !p_buffer_data || !p_draw_arrays || !p_viewport || !p_active_texture ||
	    !p_enable || !p_copy_tex_sub || !p_get_vertex_attrib_iv || !p_get_vertex_attrib_ptr ||
	    !p_disable_vertex_attrib || !p_get_error)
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
	if (g_ipc->magic != FCL_AHB_MAGIC || g_ipc->version != FCL_AHB_VERSION)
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

static void futex_wake_seq(void)
{
	if (!g_ipc)
		return;
	syscall(SYS_futex, (uint32_t *)&g_ipc->seq, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
}

/* 在 GL 线程里建一个 EGL native fence：GPU 把这一帧写进共享缓冲后 fence 才 signal，
 * fd 放进 IPC 让 ART 线程随帧送到 OBS，OBS 采样前先等它。 */
static void publish_fence(int slot)
{
	int fd = -1;
	if (p_gl_flush && p_egl_create_sync && p_egl_dup_fence && p_egl_destroy_sync && p_egl_get_display) {
		const egl_display_t dpy = p_egl_get_display();
		if (dpy) {
			p_gl_flush();
			egl_sync_t sync = p_egl_create_sync(dpy, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
			if (sync) {
				fd = (int)p_egl_dup_fence(dpy, sync);
				p_egl_destroy_sync(dpy, sync);
				if (fd < 0)
					fd = -1;
			}
		}
	}
	if (g_ipc && slot >= 0 && slot < AHB_SLOTS) {
		const int old = __atomic_exchange_n(&g_ipc->fence_fd[slot], (int32_t)fd, __ATOMIC_ACQ_REL);
		if (old >= 0)
			close(old);
	}
}

static void release_slots(void)
{
	for (int i = 0; i < AHB_SLOTS; i++) {
		if (g_ahb[i]) {
			AHardwareBuffer_release(g_ahb[i]);
			g_ahb[i] = NULL;
		}
		g_tex[i] = 0;
		g_fbo[i] = 0;
	}
	g_ready = 0;
}

int obs_ahb_ready(void)
{
	return g_ready;
}

int obs_ahb_start(int width, int height)
{
	if (width <= 0 || height <= 0)
		return 0;
	if (!map_ipc())
		return 0;
	if (g_ipc->magic != FCL_AHB_MAGIC || g_ipc->version != FCL_AHB_VERSION)
		return 0;

	/* 把 OBS 要的采集尺寸（视口比例 × 最大宽度）告诉 ART 侧，让它按这个重新分配 AHB */
	const uint32_t ww = (uint32_t)width;
	const uint32_t wh = (uint32_t)height;
	if (g_ipc->want_w != ww || g_ipc->want_h != wh) {
		g_ipc->want_w = ww;
		g_ipc->want_h = wh;
		futex_wake_seq();
	}
	if (!g_ipc->ready || g_ipc->width == 0 || g_ipc->height == 0)
		return 0;
	if ((int)g_ipc->width != g_width || (int)g_ipc->height != g_height)
		release_slots();
	if (g_ready)
		return 1;
	if ((int)g_ipc->width != width || (int)g_ipc->height != height) {
		/* ART 还没按 want 尺寸重分配完 */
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

static const char *QUAD_VS = "attribute vec2 aPos;\n"
			     "attribute vec2 aUv;\n"
			     "varying vec2 vUv;\n"
			     "void main(){ vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }\n";
static const char *QUAD_FS = "precision mediump float;\n"
			     "varying vec2 vUv;\n"
			     "uniform sampler2D uTex;\n"
			     "void main(){ gl_FragColor = texture2D(uTex, vUv); }\n";

/* 编译全屏四边形程序；失败返回 0。 */
static int setup_quad(void)
{
	if (g_quad_prog)
		return 1;
	if (!p_create_shader || !p_compile_shader || !p_attach_shader || !p_shader_source ||
	    !p_get_shader_iv || !p_create_program || !p_link_program || !p_get_program_iv ||
	    !p_gen_buffer || !p_bind_buffer || !p_buffer_data || !p_get_attrib_loc ||
	    !p_vertex_attrib_ptr || !p_enable_vertex_attrib || !p_draw_arrays)
		return 0;

	gl_uint_t vs = p_create_shader(GL_VERTEX_SHADER);
	gl_uint_t fs = p_create_shader(GL_FRAGMENT_SHADER);
	if (!vs || !fs)
		return 0;
	p_shader_source(vs, 1, &QUAD_VS, NULL);
	p_shader_source(fs, 1, &QUAD_FS, NULL);
	p_compile_shader(vs);
	p_compile_shader(fs);

	gl_int_t ok = 0;
	p_get_shader_iv(fs, GL_COMPILE_STATUS, &ok);
	if (!ok) {
		ahb_log("[ahb] 片段着色器编译失败");
		return 0;
	}

	g_quad_prog = p_create_program();
	p_attach_shader(g_quad_prog, vs);
	p_attach_shader(g_quad_prog, fs);
	p_link_program(g_quad_prog);
	p_get_program_iv(g_quad_prog, GL_LINK_STATUS, &ok);
	if (!ok) {
		ahb_log("[ahb] 着色器程序链接失败");
		g_quad_prog = 0;
		return 0;
	}

	/* 首次建 VBO 时会把游戏的 ARRAY_BUFFER 绑定改掉，存好再还原。 */
	gl_int_t prev_buf = 0;
	if (p_get_int)
		p_get_int(GL_ARRAY_BUFFER_BINDING, &prev_buf);
	p_gen_buffer(1, &g_quad_vbo);
	p_bind_buffer(GL_ARRAY_BUFFER, g_quad_vbo);
	/* 三角形条：左下、右下、左上、右上（pos x,y + uv u,v）。
	 * 源纹理由 glCopyTexSubImage2D 取得，Y 方向已倒置，这里再翻回来。 */
	const float verts[] = {
		-1.0f, -1.0f, 0.0f, 1.0f,
		1.0f,  -1.0f, 1.0f, 1.0f,
		-1.0f, 1.0f,  0.0f, 0.0f,
		1.0f,  1.0f,  1.0f, 0.0f,
	};
	p_buffer_data(GL_ARRAY_BUFFER, (long)sizeof(verts), verts, GL_STATIC_DRAW);
	p_bind_buffer(GL_ARRAY_BUFFER, (gl_uint_t)prev_buf);
	g_loc_pos = p_get_attrib_loc ? p_get_attrib_loc(g_quad_prog, "aPos") : -1;
	g_loc_uv = p_get_attrib_loc ? p_get_attrib_loc(g_quad_prog, "aUv") : -1;
	g_loc_tex = p_get_uniform_loc ? p_get_uniform_loc(g_quad_prog, "uTex") : -1;
	if (g_loc_pos < 0 || g_loc_uv < 0 || g_loc_tex < 0) {
		ahb_log("[ahb] 着色器属性/统一变量定位失败");
		return 0;
	}
	return 1;
}

int obs_ahb_send_frame(int src_w, int src_h, unsigned long long timestamp_ns)
{
	(void)timestamp_ns;
	if (!g_ready || src_w <= 0 || src_h <= 0)
		return 0;

	const int slot = g_slot % AHB_SLOTS;
	g_slot = (g_slot + 1) % AHB_SLOTS;

	if (!draw_into_slot(slot, src_w, src_h)) {
		/* 着色器不可用：退回 blit（大概率仍是黑，但不至于崩） */
		p_bind_fbo(GL_READ_FRAMEBUFFER_EXT, 0);
		p_bind_fbo(GL_DRAW_FRAMEBUFFER_EXT, g_fbo[slot]);
		p_blit(0, 0, src_w, src_h, 0, g_height, g_width, 0, GL_COLOR_BUFFER_BIT, GL_LINEAR);
		p_bind_fbo(GL_FRAMEBUFFER, 0);
	}

	publish_fence(slot);
	g_ipc->slot = (uint32_t)slot;
	__atomic_add_fetch(&g_ipc->seq, 1, __ATOMIC_RELEASE);
	futex_wake_seq();
	return 1;
}
