/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_ahb.h —— 零拷贝送帧：把画面渲染进 AHardwareBuffer，只把句柄交给 OBS。
 */
#pragma once

#ifdef __cplusplus
extern "C" {
#endif

/* 连接 OBS 侧的 unix socket 并建立共享缓冲；成功返回 1。 */
int obs_ahb_start(int width, int height);

/* 是否已就绪（已连接且缓冲可用）。 */
int obs_ahb_ready(void);

/* 把当前默认帧缓冲 blit 进共享缓冲并发送句柄；成功返回 1。 */
int obs_ahb_send_frame(int src_w, int src_h, unsigned long long timestamp_ns);

#ifdef __cplusplus
}
#endif
