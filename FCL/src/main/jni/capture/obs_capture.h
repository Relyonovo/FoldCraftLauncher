/* SPDX-License-Identifier: GPL-3.0-or-later */
/*
 * obs_capture.h —— FCL 侧「客户端送帧」发送端（Phase 1 原型）
 *
 * 在每次 eglSwapBuffers 之前把后台缓冲读出来，按固定帧头经 TCP localhost
 * 发给 OBS Android 端的「FCL 游戏源」。Phase 1 只求通道打通，走 CPU 回读。
 */
#pragma once

#ifdef __cplusplus
extern "C" {
#endif

/* 在桥接的 eglSwapBuffers 之前调用：采集当前后台缓冲并发送。 */
void obs_capture_on_swap(void);

/* 记录当前渲染桥标识（pojav_environ->config_renderer），仅用于诊断落盘一次。 */
void obs_capture_note_renderer(int renderer);

/* 诊断用：交换之后再读一次，只统计非零像素比例并落盘（前 5 帧），不发帧。 */
void obs_capture_probe_after(void);

#ifdef __cplusplus
}
#endif
