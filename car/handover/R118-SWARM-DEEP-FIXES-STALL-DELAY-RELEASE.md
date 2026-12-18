# r118 发布与验收记录（PR #14 全仓深度修复 + 10 秒换源延迟 + 12-17 实车日志与录音复核）

- **版本**：`3.1.0-car.7-r118` / `versionCode 90`
- **源码提交**：`e97214ba`（合入 PR #14 merge commit `ef8d571b`）
- **安装包 SHA-256**：`b59f5581654d60bf1f1bc1ae19bffb25e81d7973e338ff5b502317d3481ee179`
- **体积 / 签名**：`64,934,942` bytes / `2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 1. 2026-12-17 实车日志与 26 段行车录音复核

- **实车日志**（车机 `tvbox-5fbd191b-8c1d-4c06-986a-baa0f690f2c8`，`18:13:40–19:09:13`，111 批、13,986 行）：
  - **0 崩溃、0 ANR、0 `ExoLoadError`**。
  - 发现 4 类运行告警：`HlsPrefetch` 换集/seek 取消误触发 6 次熔断与 `network recovery flush`、`BufferQueueProducer` 报错 584 次、`MPEG4Writer` 报错 28 次、`AudioRecord: stop: mActive:0` 告警 7 次——**均已在 PR #14 中修复**。
- **V8.4 音频与 26 段行车录音**（`18:34:43–19:02:59`，6.13 MB，`mode=智能音效`，`gain=100`）：
  - `CarAudioGain` 1,452 组采样：`gain` p50 `2.13`（p10 `1.54` / p90 `2.77`），`outPeak <= 0.841`（严格守住 `-1.5 dBFS` 限幅天花板），**26 段录音 0.00% 削波**。
  - 舱内底噪估计从静车 `-72.6 dBFS`（`adapt=0.00`）平滑过渡至高速路噪 `-54.1 dBFS`（`adapt=0.78`）。
  - 行车途中 28 分钟仅两次短暂微调音量即回到 `100%`；实听人声清晰无削波，V8.4 主体参数保持稳定，叠加 PR #14 的 `300 ms` 静音防抖与切源缓冲重置。

## 2. 本轮变更

1. **合入 PR #14**（`feat/r118-swarm-deep-fixes`，merge commit `ef8d571b`，66 文件改动）：
   - **HLS 预取与网络**：区分主动取消（seek/换集）与真实网络失败，消除 `HlsPrefetch` 误熔断；完善 DNS 与并发安全路径。
   - **音频 DSP / 焦点 / 行车录音**：`CabinNoiseEstimator` 增加 `QUIET_HOLDOFF_FRAMES = 15`（300 ms 静音防抖）；`CarAudioV8Engine` 拆分 `resetStreamBuffers()` / `resetSource()`；修复行车录音 `MPEG4Writer` 与 `AudioRecord` 停录竞态；`AudioFocusHelper.requestFocusGranted()` 保障播放前同步取得焦点。
   - **渲染、播放 HMI、历史与更新**：修复 `BufferQueueProducer` 生命周期、详情页统一 `currentPlaySourceKey()`、`PlaybackSession.clearSync()` 退出同步落盘、`UpdateDialog.onActivityDestroyed()` 防泄露，以及新增多项主机单测。
2. **缓冲卡顿「换源」按钮延迟至 10 秒（`VodController.java`）**：
   - 新增常量 `STALL_SWITCH_LINE_DELAY_MS = 10_000L`；
   - `myRunnable2` 弹出条件收紧为 `mLineCount > 1 && stalledMs >= STALL_SWITCH_LINE_DELAY_MS`（移除原 `1.5s` 低速 / `4s` 提前触发）；
   - `showBufferingHud()` 进入缓冲态瞬间强制隐藏 `mStallSwitchLineBtn`。
3. **版本与测试对齐**：
   - `app/build.gradle` 升级为 `3.1.0-car.7-r118` / `versionCode 90`；
   - 对齐 `PlaybackRegressionHostTest.java` 与 `run_playback_session_host_test.py` 适配 PR #14 重构。

## 3. 门禁与 MuMu 2880×1620 实播验收

- **主机回归**：`39/39 ALL_HOST_TESTS_PASS`（`car/ci/run-host-tests.py`）。
- **APK 门禁**：`B01_APK_PASS`（`minSdk=32`，`arm64-v8a`，`64,934,942` bytes，SHA-256 `b59f5581…`）。
- **MuMu 2880×1620 d160 真实订阅「爱动漫」实播验收**（新建 Android 15 实例 index 0，完成后已恢复旋转设置并释放租约）：
  - `CAR_DISPLAY_PASS`，设备 `pm path` SHA-256 与构建包逐字节一致；
  - 冷启动 `AppUpdate` 立即完成 R2 清单检查；
  - 导入车主订阅 `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json`，经 `GitHubCdn`（`v4.gh-proxy.org`）加载首站「爱动漫」（`./js/爱动漫.js?v=3`）与 6 大分类；
  - 「爱动漫 → 日番」10 张真实封面硬件圆角齐整；进入《冰剑的魔术师将要统一世界 第二季》详情页并切入全屏真实播放：
    - 视频尺寸 **`1920 X 1080`**，帧率 **`片源 23.98 fps`**；
    - 进度递增 **`00:17` → `00:32` → seek `13:52` / `24:15`**，实测下载速率 **`553 KB/s`**；
    - `HlsPrefetch` 连续推进 `idx=0 -> 9 -> 19 -> 29 -> 39 -> seek 191 -> 195/336`（`hits=36`, `stream=13`, **`circuit=0`**，跨集/seek 零误熔断）；
    - `CarFocus` 同步授权（`api=35 attrs=MEDIA/MOVIE`），`CarAudioGain` 正常处理；全屏主栏「刷新」在位、无「弹幕搜索」、无提前弹出「换源」按钮；
    - App **0 崩溃**、`0` `MPEG4Writer` 错误、`0` `BufferQueueProducer` 错误。
- **发布回读**：R2 主通道与 GitHub Release `v3.1.0-car.7-r118` 均已上传并回读校验一致（SHA-256 `b59f5581654d60bf1f1bc1ae19bffb25e81d7973e338ff5b502317d3481ee179`）。
