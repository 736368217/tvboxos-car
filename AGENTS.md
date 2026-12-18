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

2026-12-18：当前已发布 **3.1.0-car.7-r118 / versionCode 90**（代码提交 `e97214ba`，合入 PR #14 merge commit `ef8d571b`，最终包 SHA `b59f5581…`）。基于 12-17 实车日志（111 批、0 崩溃、0 `ExoLoadError`，但存在 `HlsPrefetch` seek/换集 6 次误熔断、`BufferQueueProducer` 584 次与 `MPEG4Writer` 28 次告警）及 26 段行车录音复核（V8.4 0.00% 削波、底噪平滑跟随至 `-54.1 dBFS`、`outPeak <= 0.841`），完成本轮收口：① 合入 PR #14 全仓稳定性修复（区分主动取消与网络失败消除 HLS 预取误熔断、`CabinNoiseEstimator` 300ms 静音防抖与 `CarAudioV8Engine` 切源缓冲重置、修复行车录音 `MPEG4Writer`/`AudioRecord` 与 `BufferQueueProducer` 生命周期、`AudioFocusHelper.requestFocusGranted()` 同步焦点授权、详情页与历史 `sourceKey` 统一、`PlaybackSession.clearSync()`、`UpdateDialog` 防泄露）；② 将缓冲卡顿「换源」按钮（`mStallSwitchLineBtn`）弹出延迟统一调整为 **10 秒**（`STALL_SWITCH_LINE_DELAY_MS = 10_000L`）并在缓冲起始强制隐藏，避免短暂加载误弹。主机回归 39/39 全绿，APK 门禁 `B01_APK_PASS`，MuMu 2880×1620 d160 真实订阅「爱动漫」实播（《冰剑的魔术师将要统一世界 第二季 01》，`1920×1080`，`片源 23.98 fps`，`553 KB/s`，进度 `00:17 -> 00:32 -> seek 13:52/24:15`，`HlsPrefetch` `hits=36`、`circuit=0`、`0` 崩溃）验收通过，R2 主通道与 GitHub Release `v3.1.0-car.7-r118` 已发布并回读核对一致。详见 `car/handover/R118-SWARM-DEEP-FIXES-STALL-DELAY-RELEASE.md`。
