# TVBox · 零跑 B01 私人车机版

这是车主自用项目，基于 TVBoxOS 选择性维护。产品范围只包括车主的零跑 B01 中控；不承接上游的全设备、旧电视、手机、32 位或 Google Play 支持。

## 设备与构建约定

| 项目 | 唯一目标 |
|---|---|
| 设备 | 零跑 B01，SA8295P |
| 系统 | Android API 32（车机厂商系统） |
| 屏幕 | 17.3 英寸，2880×1620 横屏，density 160 |
| 原生 ABI | `arm64-v8a` |
| 包名 | `com.github.tvbox.osc.jun`，保持覆盖安装身份 |
| 发布构建 | `:app:assemblePythonRelease`，只保留 `python` 产品风味 |
| Python | Chaquopy 12.0.1 / Python 3.8，保留 Python 站源 |
| APK 输出 | `app/build/outputs/apk/python/release/TVBox_release-python.apk` |

`pythonDebug` 仅用于调试同一台 B01，不是第二个设备版本。`java`、`java32`、`java64`、`python32`、`python64` 的产品构建已停用。第三方库中保留的通用代码不代表本项目支持那些设备。

应用 `minSdk=32`。暂时保留 `targetSdk=28` 的既有权限和存储行为；提高 targetSdk 需要另行验证车机权限、文件访问、后台和安装链路。Play 分发规则及 API 19–31 兼容不作为本私人项目的验收目标。

## 构建与回归

要求 JDK 17、Gradle 7.5、Android SDK API 33、build-tools 30.0.3、构建端 Python 3.8。设置 `ANDROID_HOME` 和 `JAVA_HOME`，并在未跟踪的 `local.properties` 写入本机 `sdk.dir`；`TVBOX_BUILD_PYTHON` 指向 Python 3.8 可执行文件。

```powershell
.\gradlew.bat :app:assemblePythonRelease :app:lintPythonRelease --no-daemon --console=plain
python -B car/ci/run-host-tests.py --out "$env:PI_SCRATCH_DIR/b01-host"
python -B car/ci/verify-b01-apk.py app/build/outputs/apk/python/release/TVBox_release-python.apk --aapt2 "$env:ANDROID_HOME/build-tools/30.0.3/aapt2.exe"
```

Linux 使用 `./gradlew`。依赖已缓存时可加 `--offline`。主机脚本使用 `GRADLE_USER_HOME` 中的实际 ExoPlayer 2.19.1 缓存；先构建应用，缺少缓存时明确报错。`car/ci/verify-b01-apk.py` 检查 API 32、ARM64-only、Python 依赖、资源表和 UTF-8 文件名，防止上游合并重新引入通用设备包。

主机测试和 B01 Release 构建是日常门禁。不要再运行 12 变体矩阵，也不要为上游未纳入的设备兼容问题扩大本项目范围。Lint 的现存非阻断配置仍需审阅实际结果，命令退出 0 不表示零告警。

设备验收要求见 [MuMu 与真车规范](car/handover/MUMU-VERIFICATION-SPEC.md)。每次设备验收必须导入车主自维护订阅 `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json`，重点实测首站「爱动漫」真实列表、详情与全屏起播（含视频尺寸、递增进度与真实网速日志），禁止跳过实播。MuMu API 35 只是功能代理环境；真车 API 32 的安装、OEM 窗口/后台策略和主观听感，只有实际车机证据才能确认。
播放栏提供「智能音效开/关」（开=V8.5 轻声保护、强音抑制和舱内底噪自适应，关=原始声音直通），滤镜提供「原画 / 动漫暗光 / 动漫日间」。车机旋钮、应用内手势增益与算法动态补偿是三个不同的量，详见 [r121 音效对照和实车复测](car/handover/R121-B01-AUDIO-COMFORT-RELEASE.md) 与 [切窗恢复](car/handover/R110-SMART-AUDIO-WHISPER-RESUME-FIX-RELEASE.md)。

## 应用内更新

- **主通道是 R2**：`https://dl.736.de5.net/tvboxos-car-2880/latest.json`。查询成功即返回，包括“已是最新”；只有失败才启用 GitHub 备用链。
- **GitHub CDN 备用链**参考 [CDN URL 方案](https://lancelotrar.github.io/cdn-url/)，使用经本项目探测的 `gh-proxy.org`、`cdn.gh-proxy.org`、`v4.gh-proxy.org`、`gh-proxy.com`。前三者使用 `https://<服务>/github.com/...`，后者保留 `https://<服务>/https://github.com/...`。
- 该网站是静态 URL 方案目录，应用不在每次更新时抓取网页。目录未承诺 API 支持；本项目对上述节点另外探测 Release JSON，再保留直连 API/Web 兜底。不向已知不支持的页面或 API 反复请求。
- CDN 仅用于 GitHub，不给 R2 地址套代理。保留下载测速、断点续传、取消、包名、版本、签名与可用 SHA-256 校验。CDN 仍可能缓存或临时不可用。
- 发布包文件名保持 `TVBox-Original-Feature-<版本>.apk`，不因收敛设备范围破坏旧版更新契约。

本项目按用户约定，每轮更新验收通过后默认提交并推送 main，将同一签名 APK 发布到 R2 主通道与 GitHub 备用 Release，再回读摘要，无需逐次确认；用户明确暂停或验收失败时才停止。发布入口为 `tools/publish_r2.ps1`，须填写 notes；CI artifact 不等于已发布。`dl.z736.vip` 已退役，不再探测或恢复。

## 文档与上游边界

- 当前项目定位、构建和更新行为以本 README 为入口；Agent 边界见 [AGENTS.md](AGENTS.md)。
- [签名与 CI](car/ci/README.md)：共享测试证书、B01 单包校验和工作流。
- [B01 实车音频链路与车机音效档案](car/handover/B01-AUDIO-CHAIN-AND-EQ.md)：ADSP 处理顺序、0–32 格音量曲线、扫频峰谷，以及 `音效aaaa` 的分声道增益/10 段 EQ 与微调速查表；车机调声学，App 只调动态。
- [网页端 AI 在线日志接口](car/handover/ONLINE-LOG-READING-FOR-WEB-AI.md) 与 [r99 公开完整日志索引](car/handover/R99-ONLINE-LOG-INDEX.md)：`latest.json` 看最新，`dates/YYYY-MM-DD.json` 列出当天全部批次，清单里的 `json` 可直接查看完整 `rawLog`，`gzip` 可下载原始压缩包；所有查看/下载入口公开 GET，不需要令牌、`_ls` 或解压。
- [上游跟进](car/handover/UPSTREAM-SYNC.md)：只选择对 B01 有用的改动，不全量继承设备矩阵。
- [原始交付档案](DELIVERY-ORIGINAL-APP.md)及旧版本交接、报告只证明其对应版本，不作为当前构建/发布手册；现役行为按本 README 指向的说明和证据核对。
- `car/reports/main-72e38f61-full-test.html` 是 r90 / `72e38f61` 的历史测试报告；其中 12 变体和低 API 风险是收敛前的结果，不是当前验收要求。

2026-11-23：r94 / versionCode 66 已由 r95 取代，保留作版本档案（源码 `98293be4`，CI 在等价测试修正 `515519fd` 上通过，产品代码未变）。r94 首次把 cdn-url 公开节点内置进公共网络层，失效域名运行时停用并在 6 小时后复测；**节点顺序与媒体路径规则已由 r95 改写，看现役行为请看下一段**。整包 SHA `4243288a…`。详见[内置加速说明](car/handover/R94-GITHUB-ACCEL.md)与[版本回读](car/reports/r94-github-verification.json)。

2026-11-23：r95 / versionCode 67 已由 r97 取代，保留作版本档案（源码 `aea620d7`，CI 45194003592）。音频 v3 的参数与结论仍有效；现役音频已由 r98 升级为 v4 双向柔和动态，见 `car/handover/R98-AUDIO-V4.md`。

2026-11-27：**3.1.0-car.7-r98 / versionCode 70** 历史档案（合并 PR #1/#2 后的 main，合并提交 `d0011635`，APK SHA `11192da8…`）：音频 v4 侧链高通、句间保持、双向软控；详情页小窗进入时收起所有控制栏/顶部状态/返回箭头；全自动诊断日志仍走 `dl.736.de5.net/logs/tvboxos-car-2880/`。完整 MuMu 证据见 [r98 报告](car/reports/r98-release/result.json) 和 [r98 说明](car/handover/R98-AUDIO-V4.md)。设备已验证安装 SHA、显示基线、EXO 本地 MP4/远端 HLS 播放、音频动态、自动日志、设置页和 carclash 接管检测；小窗交互因测试订阅详情跨源搜索超时（candidates=0）未完成。

2026-11-28：已发布 **3.1.0-car.7-r101 / versionCode 73**，纳入 PR #3 音频 v5，简化播放栏与高级设置。MuMu 双集与冷启动通过 97 项断言。R2 主通道和 GitHub 备用资产的整包摘要与签名一致。见 [r101 说明与验收](car/handover/R101-PLAYBACK-SETTINGS.md)和[发布回读记录](car/reports/r101-release-verification.json)。

2026-12-01：已发布 **3.1.0-car.7-r102 / versionCode 74**，PR #4 已合入 `main`（合并提交 `7a9b6b25`）。音频 v6 降低动态提升并增加防叹气软回落，在线日志增加暂停补传和公开索引保护；车机弹窗首击防抖修复。主机回归全绿，MuMu 双集通过 88 项。R2 与 GitHub 资产整包回读摘要、签名一致，见 [r102 说明与验收](car/handover/R102-AUDIO-V6-DIAGLOG.md)和[发布回读记录](car/reports/r102-release-verification.json)。

2026-12-03：已发布 **3.1.0-car.7-r103 / versionCode 75**，PR #5–#8 全部合入 `main`（组合提交 `85189116`）。纳入音频 v7、V8「智能人声」、Exo/CDN 稳定性、超分补帧单按钮和高级设置档位。主机回归全绿，MuMu 双集与专项功能通过 99 项。R2 与 GitHub 资产整包回读摘要、签名一致，见 [r103 说明与验收](car/handover/R103-AUDIO-V8-RELEASE.md)和[发布回读记录](car/reports/r103-release-verification.json)。
2026-12-03：已发布 **3.1.0-car.7-r104 / versionCode 76**，PR #9 已合入 `main`（合并提交 `96ac7f80`，修复提交 `0d44011a`）。车速探针尊重关闭开关并在非车机环境优雅降级；车内诊断录音改为显式授权、播放期运行并修复停止竞态。主机回归、B01 门禁和 MuMu 录音/车速专项全绿；R2 与 GitHub 资产及设备安装包均回读为同一 SHA。见 [r104 说明与验收](car/handover/R104-VEHICLE-SPEED-AND-CABIN-RECORDING-RELEASE.md)和[发布回读记录](car/reports/r104-release-verification.json)。

2026-12-04：已发布 **3.1.0-car.7-r105 / versionCode 77**，PR #10 已合入 `main`（合并提交 `ae3d9e0e`，修复提交 `702b1e9f`）。诊断上传改为 HTTP/1.1 + IPv4 优先，主通道异常时自动回退无代理直连，并在设置页暴露具体异常原因；录音分片新增旁路元数据与离线补传队列，断网保留、恢复后补传并成对清理。主机回归、B01 门禁和 MuMu 设备验收通过，R2 与 GitHub 资产、设备安装包回读同一 SHA。见 [r105 说明与验收](car/handover/R105-DIAGLOG-AUDIO-RESILIENCE-RELEASE.md)和[发布回读记录](car/reports/r105-release-verification.json)。

2026-12-04：已发布 **3.1.0-car.7-r106 / versionCode 78**，PR #11 已合入 `main`（合并提交 `3a668c7c`，合入前修复 `69704a7f`），阿里云直连通道提交 `cb4d37d5` 与 `4f82a7e5`。诊断上传主通道改为自有阿里云 `http://47.98.97.102/`（国内蜂窝不再被 `dl.736.de5.net` 的 TLS RST 卡死），失败自动回落 R2 并在 5 分钟后重试主通道；新增诊断包本地/局域网导出（下载需只写令牌）、录音 5 秒自测与错误外显、车速 raw/disp 计数、首页快照秒开。主机回归、B01 门禁和 MuMu 设备验收（含回落演练）通过，R2 与 GitHub 资产、设备安装包回读同一 SHA。见 [r106 说明与验收](car/handover/R106-ALIYUN-DIAG-CHANNEL-RELEASE.md)和[发布回读记录](car/reports/r106-release-verification.json)。

2026-12-05：已发布 **3.1.0-car.7-r107 / versionCode 79**，PR #12 已合入 `main`（合并提交 `fbc3f36b`，head `f6a5afb`），版本提交 `c64bc0f1`。舱内录音改为自适应开麦（探测真实 Audio HAL 参数与 4 麦掩码）并新增纯 Java `PcmResampler` 统一到 16 kHz 单声道；车速 10 Hz 注册 + 2 秒兜底轮询，能区分真实变化与 VHAL 静态占位值；阿里云接收端单请求上限提升到 4 MiB 并已同步服务器。主机回归（含 338 项重采样测试）、B01 门禁与 MuMu 设备验收通过，R2 与 GitHub 资产回读同一 SHA。见 [r107 说明与验收](car/handover/R107-AUDIO-PROBE-SPEED-POLL-RELEASE.md)和[发布回读记录](car/reports/r107-release-verification.json)。

2026-12-06：已发布 **3.1.0-car.7-r108 / versionCode 80**，PR #13 已合入 `main`（合并提交 `a1e77b12`），合入后补修提交 `935ec1c6`，版本提交 `3d3a948f`，最终包 SHA `69c2d88b…`。录音软 AAC 候选回退、B01 常驻语音会话不误让行、车速静态占位收口、V8 防过推泵浦均已通过主机回归、构建、B01 门禁和 MuMu 设备代理验收。R2/GitHub 已发布并完成整包 SHA/签名回读。见 [r108 说明与验收](car/handover/R108-SOFT-AAC-SPEED-STUB-V8-RELEASE.md)。

2026-12-07：已发布 **3.1.0-car.7-r109 / versionCode 81**（代码提交 `b9903b44`，最终包 SHA `b27821b3…`）。基于 12-07 B01 实车日志修复录音按日索引 404 队头阻塞与车速初始粘性 `ts=0` 回调阻断 `STATIC_STUB` 收口，并上线 Phase 2 舱内 50–250 Hz 路噪自适应智能人声（V8，`-66 ~ -54 dBFS` 12s/15s 平滑微调目标电平与中置人声提拉）。主机回归（29 组全绿）、B01 门禁与 MuMu 设备代理验收（含阿里云日志上传实测）通过，R2 与 GitHub 资产整包 SHA/签名回读一致。见 [r109 说明与验收](car/handover/R109-AUDIO-INDEX-SPEED-STUB-V8-PHASE2-RELEASE.md)和[发布回读记录](car/reports/r109-release-verification.json)。

2026-12-09：已发布 **3.1.0-car.7-r110 / versionCode 82**（代码提交 `459d6b57`，最终包 SHA `d739143e…`）。基于 12-08 B01 实车日志与录音修复切窗切回音量永久变小（先取 API 26+ `AudioFocusRequest(MEDIA/MOVIE)` 再起播、强制刷新音量并同位轻量重建 `AudioTrack`），调优 V8 轻声保护与 `-20.5 dBFS` 动态净空并收温和 Phase 2 舱内底噪自适应（`-64 ~ -52 dBFS`），同时退役「车载均衡 / 高速压缩」，在播放页与高级设置收口为「智能音效开/关」一键切换。主机回归（29 组全绿，含 96 项音频动态与 80 项现代焦点回归）、B01 门禁与 MuMu 实播/单键直通切换/切窗验收通过，R2 与 GitHub 资产整包 SHA/签名回读一致。见 [r110 说明与验收](car/handover/R110-SMART-AUDIO-WHISPER-RESUME-FIX-RELEASE.md)和[发布回读记录](car/reports/r110-release-verification.json)。

2026-12-10：已发布 **3.1.0-car.7-r111 / versionCode 83**（代码提交 `504d91b9`，最终包 SHA `a239a8b2…`）。基于桌面原片 23 分 43 秒离线对比与 12-09 实车卡顿日志：升级 V8 双门限居中轻声清晰度与 Phase 2 高速人声浮出；修复右上角下载速度虚高（改用 `ExoTransferSpeedTracker` 统计 ExoPlayer 真实媒体字节，停流即归零）；预缓冲收口为流畅优先 `25s–60s / 48 MiB / 卡顿后 4.5s` 并为 ExoPlayer 配置 `8s/10s` 快失超时。主机回归（30 组全绿）、B01 门禁与 MuMu 实播验收通过，R2 与 GitHub 资产整包 SHA/签名回读一致。见 [r111 说明与验收](car/handover/R111-DUAL-GATE-VOCAL-SMOOTH-BUFFER-SPEED-RELEASE.md)和[发布回读记录](car/reports/r111-release-verification.json)。

2026-12-12：已发布 **3.1.0-car.7-r112 / versionCode 84**（代码提交 `e31939f5`，最终包 SHA `3f8d8ab4…`）。基于 12-10/12-11 两日实车高速底噪（`+14~+19 dB` 掩蔽）与低限幅率（`0.48%`）复盘：强化 V8 高速声学去掩蔽（目标 `+2.4 dB`、`<250 Hz` 轻切 `-2.5 dB`、新增 `2.4 kHz` 清晰度 `+2.2 dB`、中置 `2.5 dB`，驻车零变化），将底噪窗缩至 80 槽/20 百分位消除上高架滞后，并移除设置页失效的车速检测行与 `VehicleSpeedMonitor`。主机回归（30 组全绿）、B01 门禁与 MuMu 实播验收通过，R2 与 GitHub 已发布并核对摘要。见 [r112 说明与验收](car/handover/R112-HIGHWAY-ANTIMASKING-V8-RETIRE-SPEED-RELEASE.md)和[发布回读记录](car/reports/r112-release-verification.json)。

2026-12-14：已发布 **3.1.0-car.7-r113 / versionCode 85**（代码提交 `e001a061`，最终包 SHA `269c4aab…`）。全链路升级 B01 车机触控设计系统（9 组核心选择器青色按压/选中态、深色主题、设置分组与隐藏 B01 失效旧项、高级设置说明副标题与滚动保持、弹窗触控与字幕 64px/关闭按钮）、首页常驻顶栏与统一 `centerCrop` 海报卡、触控搜索与历史空态/管理胶囊、全屏双层车机控制栏与 48mm 粗进度条及详情页层次，以及封面 28 MiB 异步缓存、Room WAL、DiagLog 读写上传解耦、有界爬虫池与 GL 渲染稳定性加固。主机回归（35 组全绿）、B01 门禁与 MuMu 覆盖安装视觉/运行验收通过，R2 与 GitHub 已发布并核对摘要。见 [r113 说明与验收](car/handover/R113-CAR-UX-HMI-STABILITY-OVERHAUL-RELEASE.md)和[发布回读记录](car/reports/r113-release-verification.json)。

2026-12-14：已发布 **3.1.0-car.7-r114 / versionCode 86**（代码提交 `59a3e40c`，最终包 SHA `3dab4e14…`）。在完整保留 `r113` 全部交互、播放 HMI 与底层流畅度/稳定性升级的基础上，回归原版沉稳实心哑光原生车机视觉语言：去除 11 组控件的网页感细线框描边与荧光青色 `#02F8E1`（选中态回归原生实心主题蓝 `#BD0CADE2` + 纯白文字）、移除首页顶栏重复导航按钮与下拉框、去除搜索页亮橙按钮并恢复三栏键盘、消除设置页底部 5 列拥挤、恢复高级设置紧凑单行条目，并修正诊断片左上角 HUD 与标题重叠。主机回归（35 组全绿）、B01 门禁与 MuMu 6 页实机视觉复核通过，R2 与 GitHub 已发布并核对摘要。见 [r114 说明与验收](car/handover/R114-NATIVE-CAR-DESIGN-REFINEMENT-RELEASE.md)和[发布回读记录](car/reports/r114-release-verification.json)。

2026-12-15：已发布 **3.1.0-car.7-r115 / versionCode 87**（代码提交 `d983af7f`，最终包 SHA `f1c46eed…`）。根治 5G 热点看「爱动漫」等海外 Cloudflare 边缘 HLS 片源被单条 TCP 限速在 ~100–250 KB/s 频繁卡顿的问题：新增独立 HTTP/1.1 6 路并发滑动窗口 HLS 切片预取引擎（`HlsPrefetchEngine` / `HlsPrefetchDataSource`，6 片前瞻、24 MiB 内存硬帽、边下边播流式读取、慢切片 3.5s 自动对冲竞速）与多 IP 智能容错轮询 DNS（`SmartMediaDns`），顺手修复远端 `spider.jar` 动态注入「弹幕搜索」按钮错位，并固化车主真实订阅与「爱动漫」强制实播验收规范。主机回归（36 组全绿）、B01 门禁及 MuMu 真实订阅「爱动漫」起播（1920×1080、`641 KB/s–1.6 MB/s`、`hits=11 stream=5 miss=0 hedge win=1`）全部通过，R2 与 GitHub 已发布并核对摘要。见 [r115 说明与验收](car/handover/R115-HLS-PARALLEL-PREFETCH-SMART-DNS-RELEASE.md)和[发布回读记录](car/reports/r115-release-verification.json)。

2026-12-15：已发布 **3.1.0-car.7-r116 / versionCode 88**（代码提交 `363401cc`，最终包 SHA `eeb126ac…`）。基于 12-15 实车 33 段行车录音（`r115` 实车 `HlsPrefetch` 5/5 对冲全胜、85 命中 0 卡顿）与两条现场语音标记完成 V8.3 音频平滑校准：下探居中轻声门限至 `-44 dBFS` 并扩宽防叹气斜坡解决极轻低语听不清，同时收温和高速叠加与中频总上限（`13.0 dB`）解决 `-30 dBFS` 轻声偏响突兀；恢复全屏顶栏默认显示「原始 → 超分/补帧」数据，并新增 `VideoSourceFpsEstimator`（容器帧率 + 解码帧 PTS 间隔中位数）彻底取代墙钟到达率（卡顿不再误报 3 fps）。主机回归（37 组全绿）、B01 门禁及 MuMu 真实订阅「爱动漫」实播复核通过，R2 与 GitHub 已发布并核对摘要。见 [r116 说明与验收](car/handover/R116-AUDIO-V83-SOURCE-FPS-SR-HUD-RELEASE.md)和[发布回读记录](car/reports/r116-release-verification.json)。

2026-12-16：已发布 **3.1.0-car.7-r117 / versionCode 89**（代码提交 `df61f021`，最终包 SHA `df3e23f0…`）。基于 12-16 实车日志与 26 段行车录音完成 7 项根因修复：音频 V8.4 将 LR2 低/中分频点由 `250 Hz` 下探至 `110 Hz`（并收温和高速 `<110 Hz` 低切与 `2.4 kHz` 倾斜），彻底解决男声基频被切低的问题（男女声电平差 `0.35–0.45 dB`）；`SmartMediaDns` 禁止缓存 Clash Fake-IP（`198.18.0.0/15`）并在失败时自动切直连 IP 引导 DoH（`223.5.5.5` / `119.29.29.29`），配合 `4s` 建连快切、`HlsPrefetchEngine` 24 线程动态池+熔断器与 `ExoPlayer` 防误循环/防误杀修复中途卡死及「爱动漫」持续失败；播放栏回归「刷新」并移除「弹幕搜索」；设置页新增「退出应用」；冷启动 `0.8s` 立即静默检查更新；新增 `RoundedPosterLayout` 硬件同心圆角裁剪修复全站海报封面圆角不匹配。主机回归（37 组全绿）、B01 门禁及 MuMu 2880×1620 真实订阅「爱动漫」实播与视觉复核通过，R2 与 GitHub 已发布并核对摘要。见 [r117 说明与验收](car/handover/R117-V84-MALE-PARITY-FAKEIP-RECOVERY-UI-RELEASE.md)和[发布回读记录](car/reports/r117-release-verification.json)。

2026-12-19：已发布 **3.1.0-car.7-r121 / versionCode 93**（代码 `6f7540a4`，APK `92e4fc00…`）。V8.5 收敛强弱转场，修复长静音后首句、静音残音及路噪补偿；HLS 恢复优先取当前片。主机 43/43；MuMu 无代理爱动漫实播通过原卡点，两次切集均在启动超时后自动切换起播。车机硬件音量步长未变，仍待实车听感验证。R2 分段请求实测返回全包。见 [r121 记录](car/handover/R121-B01-AUDIO-COMFORT-RELEASE.md) 和[双端回读](car/reports/r121-release-verification.json)。
