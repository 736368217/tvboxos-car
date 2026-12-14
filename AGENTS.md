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

2026-12-14：当前已发布 **3.1.0-car.7-r114 / versionCode 86**（代码提交 `59a3e40c`，最终包 SHA `3dab4e14…`）。本轮在完整保留 `r113` 全部交互、双层播放控制栏、48mm 进度条、全屏自动切线、异步封面 `LruCache`、Room WAL、DiagLog/CabinAudioRecorder 与稳定性升级的基础上，按用户审美反馈全面回归原版沉稳实心哑光原生车机设计语言：去除 11 组控件的网页感细线框描边与荧光青色 `#02F8E1`（回归原生实心主题蓝 `#BD0CADE2` + 纯白文字）、去除首页顶栏重复导航按钮与下拉线框、去除搜索页亮橙按钮并恢复均衡三栏键盘、重排设置页消除底部 5 列拥挤、恢复高级设置紧凑单行不裁切条目，并修正诊断片左上角 HUD 与标题重叠。实现与验收边界见 `car/handover/R114-NATIVE-CAR-DESIGN-REFINEMENT-RELEASE.md`。
