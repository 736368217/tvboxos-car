# r116 V8.3 音频平滑精调、真片源 PTS 帧率与超分补帧 HUD 恢复发布说明

- **版本**：`3.1.0-car.7-r116`（`versionCode 88`）
- **代码提交**：`363401cc2b8b32df8b05b68984410e682c116a17`
- **最终 APK**：`TVBox-Original-Feature-3.1.0-car.7-r116.apk`
  - 大小：`64,914,462` 字节
  - SHA-256：`eeb126acc66e799332992150ee854a7af626b5cdb8947ae9f874aa730e511cf9`
  - 签名证书 SHA-256：`2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 一、12-15 实车复盘（日志 + 33 段行车录音）

1. **`r115` 并发预取实车表现**：`18:52–18:58` 播放 `TheWorldIsDancingCHT` 全程 0 崩溃、`HlsPrefetch` 命中 `hits=85 stream=32 miss=3`、慢切片对冲 `5/5` 全胜，卡顿问题已实际解决。
2. **精听 33 段车内录音定位到的两条现场语音标记（`18:45–18:47` `JaadugarAWitchinMongoliaCHT` EP12）**：
   - **标记 A（`18:46:18–18:46:58`）**：车主倒回重放并指出「太轻了，就这句前一句」。对应 `CarAudioGain` 处于高速路噪（`adapt=0.74`, `floor=-54 dBFS`），该段极轻低语 `inPeak=0.005–0.025`（RMS 约 `-42 dBFS`）落在了 `SOFT_SPEECH_GATE_DB (-39 dBFS)` 与防叹气断崖（`-35.1 dBFS`）之下，局部上拉跌至 `0 dB`，`gain` 停在 `1.67–1.97` 导致 `outPeak=0.01–0.03` 被路噪淹没。
   - **标记 B（25 秒后 `18:47:14–18:47:19`）**：车主指出「太响了，我操！这个轻声说话太响了！」。对应 `inPeak=0.062`（RMS 约 `-30 dBFS`，刚好跨过断崖顶点），`progMakeup (+7) + midLocal (+5.0) + M/S (+2.3) + 2.4kHz (+1.8)` 四重叠加高达 **`+16 dB`**（`gain=3.29`, `rmsRatio=3.67×`），把气声低语抬得过响刺耳。

## 二、核心改动

1. **V8.3 音频平滑单调曲线（`CarAudioV8Engine.java`）**
   - 消除 `-38 dBFS` 垂直断崖：`SOFT_SPEECH_GATE_DB` `-39 -> -44 dBFS`（同时收紧居中人声比 `0.44 / 0.65` 防环境噪声误触发），防叹气斜坡扩宽为 `ANTI_SIGH_BELOW_TARGET_DB = 16.0f` / `ANTI_SIGH_TAPER_SPAN_DB = 9.0f`，使 `-42 dBFS` 居中极轻低语在高速下获得平滑 `+3~+4 dB` 清晰托举。
   - 消除 `-30 dBFS` 四重叠加尖峰：`NOISE_ADAPT_TARGET_LIFT_DB` `2.4 -> 1.6 dB`、`MID_UP_SLOPE` `0.42 -> 0.30`、`MID_MAX_LOCAL_BOOST_DB` `4.0 -> 3.2 dB`、`NOISE_ADAPT_MID_LOCAL_LIFT_DB` `1.2 -> 0.8 dB`、`NOISE_ADAPT_MID_SIDE_LIFT_DB` `1.0 -> 0.7 dB`、`NOISE_ADAPT_PRESENCE_DB` `2.2 -> 1.4 dB`、中频总上限 `15.7 -> 13.0 dB`。保持 `-1.5 dBFS`（`0.841395`）严格无损限幅。
2. **真片源帧率估算（`VideoSourceFpsEstimator.java` + `ExoPlayer.java` + `VodController.java`）**
   - 移除 `VodController` 优先读取 GL 墙钟到达率 `getRendererSourceFrameRate()` 的旧逻辑（彻底杜绝卡顿时误显示 `3 fps`）。
   - `ExoPlayer` 通过 `setVideoFrameMetadataListener` 接入 `VideoSourceFpsEstimator`：优先使用容器声明的 `Format.frameRate`；对于 MPEG-TS HLS 无声明帧率的片源，取最近 15 帧有效 **PTS 呈现时间戳间隔中位数**（忽略跳进度与异常间隔，自动吸附标准帧率 `23.976/24/25/29.97/30/50/59.94/60`），完全免疫网络卡顿、暂停与倍速。
3. **播放页恢复默认显示「原始 → 增强后」超分补帧数据（`VodController.java` + `player_vod_control_view.xml`）**
   - 全屏顶栏默认显示 `mStatsDetailRow`（`1920 X 1080 → 超分 2880 X 1620` 与 `片源 23.98 fps → 输出 48 fps`），不再藏在「参数」折叠项里；「参数」按钮仅控制 CPU/内存占用条展开。

## 三、验收与边界

- **主机回归**：`ALL_HOST_TESTS_PASS`（37/37 套件，含新增 `VideoSourceFpsEstimatorHostTest` 与 `AudioDynamicsHostTest` V8.3 双场景高速低语测试）。
- **B01 门禁**：`B01_APK_PASS`（`minSdk=32`、`arm64-v8a`、证书 `2feb63c5…`）。
- **MuMu `vm0` 真实订阅「爱动漫」实播验收**：`MUMU_R116_VERIFY_PASS`（2880×1620 全屏顶栏默认显示 `1920 X 1080` 与 `片源 60 fps`，零崩溃、租约已释放）。
- **实车验证边界**：V8.3 听感平衡与开启超分补帧后的真车 2880×1620 渲染输出帧率，待你在 B01 车机 OTA 升级 `r116` 后结合下次行车录音复核。
