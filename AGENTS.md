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

2026-12-18：当前已发布 **3.1.0-car.7-r119 / versionCode 91**（代码提交 `ed0956b0`，最终包 SHA `39ea10e5…`）。在 r118（合入 PR #14 + 10 秒换源延迟）基础上完成全仓性能、显存与网络韧性专项优化：① `EpgUtil` 108KB JSON 改为直播按需懒加载消除冷启动主线程阻塞；② `ImgUtil` 在 `RoundedPosterLayout` 硬件圆角容器内跳过软件 `RoundedCorners` 并启用 `RGB_565` 解码（海报显存减半）；③ `CoverStore` 新增死图床域名 5 分钟短熔断（连续 3 次失败触发）；④ `OkGoHelper` HLS 预取连接池扩容至 `12/host`（总并发 `24`），`GitHubCdnInterceptor` 为非流式直连加 `6s` 读超时上限快切镜像；⑤ `VodController` 1Hz 心跳复用 `SimpleDateFormat`/`Date` 并去重 `setText`，`FastClickCheckUtil` 复用静态主线程 `Handler` + `WeakReference`；⑥ `FileUtils` 原子写 `saveCache`、`StringBuilder` 读文件、`ConcurrentHashMap`、64 位缓存过期修复，`MD5` try-with-resources + 16KB 缓冲，修复 `QuickSearchAdapter` 空站点 NPE 与 `SystemUsage.appCpuPercent()` 真实时间窗归一化。主机回归 40/40 全绿，APK 门禁 `B01_APK_PASS`，MuMu 2880×1620 d160 真实订阅「爱动漫」实播（日番 10 张封面清晰无花图，《冰剑的魔术师将要统一世界 第二季 01》`1920×1080`、`片源 23.98 fps`、`1.2 MB/s`、进度 `00:18 -> 00:33 -> seek 13:52/24:15`、`HlsPrefetch` `hits=18`、`hedges=1(win=1)`、`circuit=0`、`0` 崩溃）通过，R2 主通道与 GitHub Release `v3.1.0-car.7-r119` 已发布并回读一致。详见 `car/handover/R119-PERF-MEMORY-NETWORK-HYGIENE-RELEASE.md`。
