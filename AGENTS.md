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
- MuMu 验收不能冒充真车测试。真实 B01 的 OEM 行为、车机网络和听感需实际设备证据。
- 上游只做选择性合并，保留 B01 的返回、生命周期、PCM 增益、历史与更新实现。
- 音频调参分两层：车机声学参数查 `car/handover/B01-AUDIO-CHAIN-AND-EQ.md`，App 只做动态（`CarAudioDynamicsEngine`）；两边不要同时加正增益。
- 历史报告保留对应版本和 SHA，不覆盖为本轮“已通过”；版本档案不构成现行支持承诺。
- 不覆盖或清理已有未提交/未跟踪工作。临时文件写会话 scratch，项目输出放对应目录。
- 用户已约定：每轮更新验收通过后默认提交、推送 main，并发布到 R2 主通道与 GitHub 备用 Release，再回读验证；不再逐次等待发布指令。只有用户明确暂停或门禁失败才停止，并说明原因。

## 当前状态

2026-12-14：当前已发布 **3.1.0-car.7-r113 / versionCode 85**（代码提交 `e001a061`，最终包 SHA `269c4aab…`）。本轮完成 B01 车机全链路 UX/HMI 与稳定性升级：统一 9 组核心选择器 `state_pressed`/`state_selected` 青色触控反馈与深色主题，重构设置/高级设置分组与弹窗热区并提升字幕默认字号至 64px；重构首页常驻顶栏（站源切换胶囊 + 搜索/设置快捷入口）、现代 `centerCrop` 海报卡、触控搜索（默认折叠字母键盘）及历史/收藏管理与空态；升级全屏播放双层车机控制栏、48mm 触控进度条、卡顿一键换线与详情页层级；加固封面 28 MiB 异步缓存、Room WAL、DiagLog 读写/上传解耦、CabinAudioRecorder 持久化探测配置、SourceViewModel 有界线程池及 GL 渲染上下文保护（保留单键「智能音效」与既有音频动态契约）。实现与验收边界见 `car/handover/R113-CAR-UX-HMI-STABILITY-OVERHAUL-RELEASE.md`。
