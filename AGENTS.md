# 项目边界

本仓库是车主自用的零跑 B01 车机应用，只维护 SA8295P / API 32 / ARM64 / 2880×1620 横屏 / density 160。
完整的构建、更新和支持边界以 [README.md](README.md) 为准。

## 工作约定

- 不全量继承上游全设备支持，不新增旧电视、手机、32 位或 Google Play 兼容任务。
- 只构建 `:app:assemblePythonRelease`；`pythonDebug` 仅调试同一设备。不要跑 12 变体矩阵。
- 保留 Python 站源、包名、发布 APK 命名及签名的覆盖安装契约。
- 工具链：JDK 17、Gradle 7.5、SDK API 33、Python 3.8。设置方式见 README，机器路径不写死在脚本中。
- 回归：`python -B car/ci/run-host-tests.py --out <临时输出目录>`；构建后运行 `car/ci/verify-b01-apk.py`。
- 应用代码在 `app`，播放器在 `player`，Python 运行时在 `pyramid`，JS 桥在 `quickjs`。
- 更新以 R2 为主，查询失败才进入 GitHub CDN 备用链。CDN 只包 GitHub URL，不关闭包名/版本/签名/摘要校验。
- `car/tests`、`car/ci` 是可复跑验收入口；设备操作遵循 `car/handover/MUMU-VERIFICATION-SPEC.md`。
- **真实订阅与实播强制验收规则**：以后每次设备/MuMu 验收**必须导入车主自维护订阅** `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json`，**重点测试首站「爱动漫」（`./js/爱动漫.js?v=3`）**，完整覆盖真实列表加载 → 详情页 → 真实视频起播（禁止仅用内置诊断片或以“无订阅”跳过实播），验收必须记录视频尺寸、两次递增进度、真实下载速率与全屏控制栏截图。
- MuMu 验收不能冒充真车测试。真实 B01 的 OEM 行为、车机网络和听感需实际设备证据。
- 上游只做选择性合并，保留 B01 的返回、生命周期、PCM 增益、历史与更新实现。
- 音频调参分两层：车机声学参数查 `car/handover/B01-AUDIO-CHAIN-AND-EQ.md`，App 只做动态（`CarAudioDynamicsEngine`）；两边不要同时加正增益。
- 历史报告保留对应版本和 SHA，不覆盖为本轮“已通过”；版本档案不构成现行支持承诺。
- 不覆盖或清理已有未提交/未跟踪工作。临时文件写会话 scratch，项目输出放对应目录。
- 用户已约定：每轮更新验收通过后默认提交、推送 main，并发布到 R2 主通道与 GitHub 备用 Release，再回读验证；不再逐次等待发布指令。只有用户明确暂停或门禁失败才停止，并说明原因。

## 当前状态

2026-12-16：当前已发布 **3.1.0-car.7-r117 / versionCode 89**（代码提交 `df61f021`，最终包 SHA `df3e23f0…`）。基于 12-16 实车日志与行车录音两条现场语音标记（`19:21:25` *"男声压得太低，只把女声调亮了"*、`19:23:58` *"刚才那一句真的轻到听不见"*）及 `19:03:36–19:14:38` 中途卡死与「爱动漫」永久失效取证，完成 7 项修复：① 音频 V8.4 将 LR2 低/中分频点由 `250 Hz` 下探至 `110 Hz`、收温和高速 `<110 Hz` 低切（`-2.5→-1.2 dB`）与 `2.4 kHz` 倾斜（`+1.4→+0.7 dB`），男女声电平差收敛至 `0.35–0.45 dB`；② `SmartMediaDns` 禁止缓存 Clash Fake-IP（`198.18.0.0/15`）、失败即清缓存并切换直连 IP 引导 DoH（`223.5.5.5` / `119.29.29.29`），收紧建连超时至 `4s`，`HlsPrefetchEngine` 升级为 24 线程动态池 + 3 次连续失败熔断器，`ExoMediaPlayer` 不再对 HLS 网络超时循环 `retryAsHls`，`ExoPlayer` 缓冲恢复清连接池/重建 `MediaSource` 且不再误杀活跃下载流（`>= 32 KB/s`）；③ 播放主栏回归「刷新」（点击同步清连接池/DNS）并移除 `spider.jar` 动态注入的「弹幕搜索」；④ 系统设置新增「退出应用」；⑤ 冷启动首帧 `0.8s` 立即静默检查更新（不再受 6 小时跨进程节流阻塞）；⑥ 新增硬件裁剪容器 `RoundedPosterLayout`（9mm 同心圆角）修复全站海报封面与标题遮罩圆角不匹配。主机回归 37/37 全绿，MuMu 2880×1620 真实订阅「爱动漫」实播（18+ 切片连播、`hits=12`、`0` 崩溃）及全页视觉复核通过，R2 与 GitHub 已发布并核对摘要。详见 `car/handover/R117-V84-MALE-PARITY-FAKEIP-RECOVERY-UI-RELEASE.md`。
