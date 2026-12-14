# R113 零跑 B01 车机触控 UX、播放控制 HMI 与核心稳定性全面升级发布

版本 `3.1.0-car.7-r113` / versionCode `85`。

- 代码提交：`e001a061c58731ee25bfbb64fc53b435a961bf8b`（依次合入 4 个独立工作流提交 `385f3621`、`b28071b6`、`17107666`、`b4a69134` 及版本提交 `e001a061`）。
- 最终发布包 SHA：`269c4aabc66018081d7c0a85a5ae131644e2ef20f1b1a4156077a8228166dd07`（64,898,022 字节，签名证书 `2feb63c5…` 未更换）。

## 变更总览

1. **设计系统、触控反馈、设置页、弹窗与字幕（`385f3621`）**：
   - 全套 9 组核心选择器补齐 `state_pressed` 与 `state_selected`（青色 `#2602F8E1` 填充 + `#CC02F8E1` 描边），并新增 `bg_car_danger_button.xml`；`AppTheme` 切至深色 `Theme.AppCompat.NoActionBar` 与 `#02F8E1` 强调色。
   - 设置页新增 `< 返回 · 设置 · B01` 顶栏与 4 个清晰分组，隐藏 B01 失效旧项（`llPlay`/`llMediaCodec`/`llIjkCachePlay`/`llParseWebVew` 保留 ID 隐藏）；高级设置渲染说明副标题、新增分组标题（影音增强 / 返回手势 / 诊断与缓存）、青色开/关态与滚动位置保持，继续保留单键「智能音效」且不恢复已退役的均衡/车速项。
   - 统一 `ApiDialog`/`TipDialog`/`DescDialog`/`ConfirmClearDialog`/`QuickSearchDialog`/`SelectDialog` 触控热区与深色样式并修复 `dialog_tip.xml` 乱码；`LoadSir` 空态新增「重新加载」按钮（`onLoadSirReload()`）；`AudioDiagnosticActivity` 改用 AutoSize `mm` 单位；字幕默认字号提至 `64px`（36–110px）并新增「关闭字幕」按钮与浮点延时格式。
2. **首页、统一海报卡、搜索与历史/收藏车机触控重构（`b28071b6`）**：
   - 首页顶栏常驻（取消切 tab 折叠跳动与标题闪烁），左上改为 `站源名 ▾` 站源切换胶囊，右上新增 `44mm`「搜索 / 设置」快捷入口；移除 `BounceInterpolator`（改为 `120ms DecelerateInterpolator`）与 200ms 人工切页延迟；`SortAdapter` 显式维护选中态；`UserFragment`/`GridFragment` 预挂空适配器消除 `RecyclerView: No adapter attached`。
   - 统一分类网格、搜索与推荐卡片为满画幅 `centerCrop` + 渐变遮罩，修复 `HistoryAdapter` 复用漏显 `tvNote`。
   - 搜索页提供 `54mm` 触控输入栏、默认折叠字母键盘、清空二次确认及 `OkGo`/线程池生命周期清理；历史/收藏页新增「管理 / 清空」文字胶囊与友好空态，并将 Room 读写移出主线程；修复 `GridFilterDialog` 回收错乱并补充暗色遮罩与「重置 / 完成」顶栏。
3. **全屏播放控制栏、进度条、卡顿恢复与详情页 HMI（`17107666`）**：
   - 保持全屏自动换线开关生效，并在单内核模式下跳过无效 EXO→IJK 切换；统一顶部返回/标题/线路胶囊/可展开参数条与双层底部车机控制栏（Tier A：播放、上下集、选集、一键换线 `SelectDialog`、倍速、智能音效、可折叠「更多…」；Tier B：`48mm` 粗进度条与拖动 `±Δs` 预览）。
   - 新增缓冲速度 HUD、超 4s/<50KB/s 卡顿一键「换线路」提示、行内错误操作（重试 / 下一线路 / 换源）与切集加载横幅；用 `STATE_PREPARED` 一次性快照定位替换盲等 1800ms seek，修复小窗退出全屏 z-order 遮挡；重构详情页标题/元数据/简介弹窗与剧集选中态。
4. **核心性能、并发与稳定性加固（`b4a69134`）**：
   - `CoverBinder`/`CoverStore` 增加 28 MiB `LruCache` 与 2 线程异步解码池；`RoomDataManger`/`AppDataManager` 开启 WAL、复用 `Gson` 单例并限制非合并历史查库条数。
   - `DiagLog` 分离文件锁与上传锁并用独立写入线程消除死锁风险；`CabinAudioRecorder` 持久化可用录音配置并异步封片；`SourceViewModel` 加锁 `sortCache` 并收口为有界 6 线程爬虫池。
   - 移除 `App.onCreate()` 冗余 IJK/Picasso 预热；收口 `PlainHttp` DoH 取消与重载、`ApiConfig` 配置快照并发、`AppUpdate` 断点续传终结及 `ExoMediaSourceHelper` 独立头隔离；`GlEnhanceRenderView` 增加上下文丢失零句柄保护、延迟编译高阶着色器与独立帧回调线程；新增 5 组纯 JVM 稳定性主机测试。

## 验证

- **主机回归**：`ALL_HOST_TESTS_PASS`（35/35 套件全绿，含新增 `DiagLogSafetyHostTest`、`AppUpdateResumeHostTest`、`ExoHeaderIsolationHostTest`、`SourceSortCacheConcurrencyHostTest`、`PlainHttpDohCancelHostTest`）。
- **构建与门禁**：`:app:assemblePythonRelease` 成功，`apksigner verify` 通过（证书 `2feb63c5…`），`B01_APK_PASS`（`minSdk=32` / `arm64-v8a` / `versionCode=85` / `64,898,022` 字节）。
- **MuMu Android 15（`vm0`）覆盖安装与视觉/运行验收（`PHASE_B_MUMU_VERIFY_PASS`）**：
  - 由 `r112` 无损覆盖安装至 `r113`（无 `pm clear`，设备 `pm path` SHA 一致 `269c4aab…`），`CAR_DISPLAY_PASS`（2880×1620 / d160 / `lock 1`）。
  - 实拍并人工核验 6 张 2880×1620 对比截图（首页、设置、高级设置、搜索、历史、诊断片），确认零裁剪/零重叠、4 项失效旧设置已隐藏、高级设置说明与青色开态正常、`AudioDiagnosticActivity` `mm` 缩放清晰可读。
  - 运行日志确认：0 崩溃、0 FATAL、0 ANR、0 `VerifyError`、0 `RecyclerView: No adapter attached`；现代 `AudioFocusRequest(MEDIA/MOVIE)` 与 `CarAudioGain` V8 ↔ 原始直通切换正常。显示已恢复、租约已释放。
- **验收边界**：`vm0` 未配置可用视频订阅（仅豆瓣热播态），详情页与全屏 `VodController` 实播界面、以及真实零跑 B01（API 32）车机触控手感/高速听感需在实车复核。

## 发布

- R2：[latest.json](https://dl.736.de5.net/tvboxos-car-2880/latest.json) · [历史清单](https://dl.736.de5.net/tvboxos-car-2880/history/3.1.0-car.7-r113.json) · [APK](https://dl.736.de5.net/tvboxos-car-2880/TVBox-Original-Feature-3.1.0-car.7-r113.apk)
- GitHub：[v3.1.0-car.7-r113](https://github.com/736368217/tvboxos-car-2880/releases/tag/v3.1.0-car.7-r113)（APK SHA `269c4aab…`）
