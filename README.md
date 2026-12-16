> 本文档由 AI 生成，未经人工审查。

# Fold Craft Launcher（FCL-OBS 分支）

本仓库是 [FCL-Team/FoldCraftLauncher](https://github.com/FCL-Team/FoldCraftLauncher) 1.3.5.2 的分支，在保留原版功能的基础上新增游戏画面采集桥，与 [OBS-Android-PT](https://github.com/Relyonovo/OBS-Android-PT) 的「FCL 游戏源」配套使用。

- 应用包名：`com.tungsten.fcl`；本分支 debug 变体为 `com.tungsten.fcl.debug`
- 当前版本：1.3.5.2
- 支持架构：`arm64-v8a`
- 系统要求：Android 8.0（API 26）及以上

## 本分支改动

### OBS 采集桥

- 应用启动时在 ART 侧启动采集宿主（`FclAhbHost`），由后台线程分配 3 个 `AHardwareBuffer`，并通过 mmap 文件与游戏侧（HotSpot VM）共享指针、尺寸与序号。
- 游戏侧在 `eglSwapBuffers` 处取帧，相关代码位于 `FCL/src/main/jni/capture/` 与 `FCL/src/main/jni/fcl/obs_ahb_bridge.c`。
- 零拷贝路径：游戏侧把帧写入共享缓冲并附带 GPU fence；ART 侧通过 Binder（`ContentResolver.call`，authority `com.obsproject.studio.fclcapture`）把 `HardwareBuffer` 与 fence 交给 OBS。
- 回退路径：零拷贝不可用时，经 TCP `127.0.0.1:39187` 以 RGBA 帧发送到 OBS。
- 帧率与采集宽度由 OBS「FCL 游戏源」下发：帧率 1–60，宽度上限 320–1920；默认 30 fps、1280 宽。FCL 内无需额外设置。
- 需与配套的 OBS 分支同时使用，原版 OBS 无法接收帧。

### 登录

- 设备码登录适配 v1 端点：`login.live.com/oauth20_connect.srf` 与 `login.live.com/oauth20_token.srf`。
- 设备码请求显式携带 `response_type=device_code`，换令牌时使用 `device_code` 参数。
- 未配置时默认使用公开的 Minecraft 启动器 client ID；可通过 `local.properties` 的 `oauth.api.key` 或环境变量 `OAUTH_API_KEY` 覆盖为自建 Azure 应用的 client ID。

### 构建

- GitHub Actions 仅构建 `arm64-v8a`。
- 调试构建使用 `-Djre=none`，不打包内置 Java 运行时（约 93 MB），用于生成瘦身 debug 包。

### 原版功能

启动器、Minecraft 全版本与模组加载器支持、多版本 Java 运行时、虚拟鼠标与自定义按键映射、渲染器插件、光影支持、资源管理、主题定制等功能保持不变，详见 [上游仓库](https://github.com/FCL-Team/FoldCraftLauncher)。

## 构建与安装（GitHub Actions）

1. 打开 Actions → `Build` → `Run workflow` 手动触发（也可以在 push 或 PR 时自动触发）。
2. 在运行记录的 Artifacts 中下载 `app-arm64`，解压后得到 APK。
3. 本分支的调试构建命令为 `./gradlew assemblefordebug -Darch=arm64 -Djre=none`；release 构建步骤仅在仓库属主为 FCL-Team 时执行。
4. `-Djre=none` 的产物不含内置 Java 运行时：
   - 已安装过带运行时的完整包时，可直接覆盖安装；
   - 全新安装需先安装一次完整包，或在本地执行不带 `-Djre=none` 的 `./gradlew assemblefordebug -Darch=arm64`。
5. debug 变体使用仓库根目录的 `debug-key.jks` 签名，包名为 `com.tungsten.fcl.debug`，可与官方版共存。
6. 本地构建需要 JDK 17 与 Android SDK/NDK。

## 与 OBS 配合使用

1. 安装 OBS-Android-PT 与本分支 APK。
2. 启动 FCL 并进入 Minecraft 游戏。
3. 在 OBS 中添加来源「FCL 游戏源」，按来源属性设置采集帧率、分辨率上限、音频与直采。
4. 查看来源属性中的「状态」，确认 FCL 已连接且正常收帧。

## 已知限制

- 采集依赖 FCL 的 EGL 渲染桥钩子（`eglSwapBuffers`），目前仅在 GL4ES（Krypton Wrapper）渲染路径下验证，其他渲染器（Vulkan、Zink、MobileGlues 等）未验证。
- 默认 client ID 属于公开的第三方应用身份，仅用于设备码登录；若微软调整其可用性导致登录失败，请配置自建 Azure 应用的 client ID。
- debug 签名包与正式签名包不能互相覆盖安装。
- CI 产物为不含内置 Java 运行时的瘦身 debug 包，全新安装需先安装完整包。

## 开源协议与致谢

本项目采用 [GPL-3.0 License](https://www.gnu.org/licenses/gpl-3.0.html) 授权，见 [LICENSE](LICENSE)。本分支为社区修改版，与 FCL-Team 无关。

上游项目：

- [FoldCraftLauncher](https://github.com/FCL-Team/FoldCraftLauncher)
- [HMCL](https://github.com/HMCL-dev/HMCL)：核心功能来源（fclcore 移植自 `org.jackhuang.hmcl`）
- [Amethyst-Android](https://github.com/AngelAuraMC/Amethyst-Android)（PojavLauncher Android fork）：JVM 启动与渲染后端
- [Boat 及其相关项目](https://github.com/AOF-Dev/Boat)
- [authlib-injector](https://github.com/yushijinhun/authlib-injector)
- [EasyTier](https://github.com/EasyTier/EasyTier) / [Terracotta](https://github.com/burningtnt/Terracotta)

### 依赖

| 库 | 版权 | 许可证 | 官方链接 |
|---|---|---|---|
| Amethyst-Android（PojavLauncher Android fork） | AngelAuraMC | GPL-3.0 | https://github.com/AngelAuraMC/Amethyst-Android |
| AndroidX（appcompat / constraintlayout / core-ktx / core-splashscreen / datastore / lifecycle / material / palette / recyclerview / viewpager2 / room） | The Android Open Source Project | Apache-2.0 | https://developer.android.com/jetpack |
| ANGLE | The ANGLE Project Authors | BSD-3-Clause | https://chromium.googlesource.com/angle/angle |
| Apache Commons（IO / Compress） | The Apache Software Foundation | Apache-2.0 | https://commons.apache.org/ |
| bhook（ByteHook，exit code 捕获） | ByteDance | MIT | https://github.com/bytedance/bhook |
| Caciocavallo / cacio-tta（AWT 支持） | FCL-Team | GPL-2.0 + Classpath Exception | https://github.com/FCL-Team/caciocavallo17 |
| chardet（编码探测） | Glavo | MPL-1.1 / GPL-3.0 / LGPL-3.0 | https://github.com/Glavo/java-chardet |
| constant-pool-scanner | Jenkins 社区 | CDDL-1.0 / GPL-2.0 | https://github.com/jenkinsci/constant-pool-scanner |
| control-converter（FCL↔ZL2 控制布局转换语义基准） | NingZeStudio | MIT | https://github.com/anylyralabs/control-converter |
| discord-rpc | Discord Inc. | MIT | https://github.com/discord/discord-rpc |
| EasyTier（Terracotta 内嵌组网底层） | EasyTier Authors | LGPL-3.0 | https://github.com/EasyTier/EasyTier |
| Gamepad Remapper | Mathias-Boulay | LGPL-3.0 | https://github.com/Mathias-Boulay/android_gamepad_remapper |
| Glide | Google Inc. | Apache-2.0 | https://github.com/bumptech/glide |
| Gson | Google Inc. | Apache-2.0 | https://github.com/google/gson |
| jelf | fornwall | MIT | https://github.com/fornwall/jelf |
| JNA（Java Native Access） | JNA contributors | Apache-2.0 / LGPL-2.1 | https://github.com/java-native-access/jna |
| jsoup | Jonathan Hedley | MIT | https://github.com/jhy/jsoup |
| junrar | junrar contributors | UnRAR freeware license | https://github.com/junrar/junrar |
| Kotlin（kotlin-stdlib / kotlinx-coroutines / kotlinx-serialization） | JetBrains s.r.o. | Apache-2.0 | https://github.com/JetBrains/kotlin |
| LWJGL 3（官方 jar + Android 源码补丁） | Lightweight Java Game Library Project | BSD-3-Clause | https://github.com/LWJGL/lwjgl3 |
| lz4-java | Glavo | Apache-2.0 | https://github.com/Glavo/lz4-java |
| Mesa 3D（OSMesa / Kopper-Zink） | The Mesa Authors | MIT | https://gitlab.freedesktop.org/mesa/mesa |
| MobileGlues | MobileGL-Dev | LGPL-2.1 | https://github.com/MobileGL-Dev/MobileGlues |
| NanoHTTPD | NanoHTTPD contributors | BSD-3-Clause | https://github.com/nanohttpd/nanohttpd |
| NG-GL4ES（gl4es fork 渲染器） | BZLZHH / ShirosakiMio | MIT | https://github.com/ShirosakiMio/NG-GL4ES |
| oboe | Google Inc. | Apache-2.0 | https://github.com/google/oboe |
| OpenAL Soft | Chris Robinson | LGPL-2.1 | https://github.com/kcat/openal-soft |
| OpenJDK（多架构运行时，FCL-Team 自建发布） | Oracle / OpenJDK contributors | GPL-2.0 + Classpath Exception | https://github.com/FCL-Team/Android-OpenJDK-Build |
| OpenNBT | Steveice10（GeyserMC） | MIT | https://github.com/GeyserMC/OpenNBT |
| pffft（OpenAL Soft 内嵌） | Julien Pommier | 保留所有权利（ARR） | https://bitbucket.org/jpommier/pffft/src/master/ |
| SDL3 / SDL2 | Sam Lantinga | Zlib | https://github.com/libsdl-org/SDL |
| SimpleFPEWrapper | MobileGL-Dev | LGPL-3.0 | https://github.com/MobileGL-Dev/SimpleFPEWrapper |
| SPIRV-Cross（SPIR-V 反射/转换，natives aar） | Khronos Group | Apache-2.0 | https://github.com/KhronosGroup/SPIRV-Cross |
| Terracotta（联机模块 JNI 封装） | burningtnt | AGPL-3.0 | https://github.com/burningtnt/Terracotta |
| TouchController（触摸控制器 proxy-client-android） | fifthlight | LGPL-3.0 | https://github.com/TouchController/TouchController |
| tomlj | tomlj contributors | Apache-2.0 | https://github.com/tomlj/tomlj |
| virglrenderer | The Virgl Project | MIT | https://gitlab.freedesktop.org/virgl/virglrenderer |
| XZ for Java | Lasse Collin | 0BSD | https://tukaani.org/xz/java.html |
| ZipFileSystem（OpenJDK zipfs 移植模块） | OpenJDK contributors | GPL-2.0 + Classpath Exception | https://github.com/openjdk/jdk |
