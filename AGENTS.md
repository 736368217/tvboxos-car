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
- 音频调参分两层：车机声学参数查 `car/handover/B01-AUDIO-CHAIN-AND-EQ.md`，App 只做动态（`CarAudioDynamicsEngine` / `CarAudioV8Engine`）；两边不要同时加正增益。
- 车主反馈“音量一格”时，分清车机媒体档位、App 手势增益与智能音效。`user_volume` 只是 App 增益，固定媒体流 `15/15` 也不能反推车机档位。先用同源同增益对照、静音和强弱转场验证算法，不能用手势截图代替。
- 历史报告保留对应版本和 SHA，不覆盖为本轮“已通过”；版本档案不构成现行支持承诺。
- 不覆盖或清理已有未提交/未跟踪工作。临时文件写会话 scratch，项目输出放对应目录。
- 用户已约定：每轮更新验收通过后默认提交、推送 main，并发布到 R2 主通道与 GitHub 备用 Release，再回读验证；不再逐次等待发布指令。只有用户明确暂停或门禁失败才停止，并说明原因。

## 当前状态

2026-12-19：当前已发布 **3.1.0-car.7-r121 / versionCode 93**（代码 `6f7540a4`，APK `92e4fc00…`，R2/GitHub 整包回读一致）。V8.5 抑制强音起始过冲，修正静音后首句、旧路噪续期和倍速补偿；撤回 r120 的手势改动。HLS 按实际读取量判断进展，恢复优先取目标片。主机回归 43/43；MuMu 爱动漫《恶魔纹章 01》连续跨过旧卡点，未触发超时恢复，切集两次均超时后自动换线起播、236 次视图采样未重叠。仍待 B01 听感验证。详见 [r121 记录](car/handover/R121-B01-AUDIO-COMFORT-RELEASE.md)。

## 历史版本

2026-12-18：**3.1.0-car.7-r120 / versionCode 92**（代码提交 `a4842f91`，最终包 SHA `3a9ec009…`）。针对 12-18 实车反馈完成 3 项修复：① 爱动漫无 Clash 直连加载恢复（`Connect` 站源请求改走 `OkGoHelper.getSiteClient()`，专用 `SmartMediaDns` + 直连 DoH 兜底、4s 连接超时，仅 active fallback 重试 GET）；② 下一集加载提示与缓冲 HUD 互斥（`PlayFragment`/`VodController` `fragmentTipVisible`，`goPlayUrl` 始终 `hideTip()` 交接缓冲 HUD）；③ 应用内音量手势档位 5%→1%（`VolumeBoostMath.GESTURE_DETENT` 0.01，仅手势细化，未改 DSP，非实车）。主机回归 40/40 全绿，APK 门禁 `B01_APK_PASS`，MuMu 2880×1620 d160 无 Clash 无代理真实订阅「爱动漫」实播（《冰剑的魔术师将要统一世界 第二季 01》`1920×1080`、`23.98 fps`、进度 `00:39 -> 00:53`、seek `14:00/24:15`、`476 KB/s`、`HlsPrefetch` `hits=30`、`circuit=0`、`0` 崩溃）及下一集 01→02 28 张连续截图无加载框重叠、音量 100→101→102→101→100 通过，R2 主通道与 GitHub Release `v3.1.0-car.7-r120` 已发布并回读一致。详见 `car/handover/R120-DIRECT-SITE-RECOVERY-LOADING-TIP-VOLUME-RELEASE.md`。
