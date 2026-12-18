# r120 发布与验收记录（爱动漫直连恢复 / 下一集加载框互斥 / 音量 1% 微调）

- **版本**：`3.1.0-car.7-r120` / `versionCode 92`
- **源码提交**：`a4842f91`（`main`）
- **安装包 SHA-256**：`3a9ec0090a03f934b6b6387bcd9e927f6ab397002d13116c33bdf239f4713982`
- **体积 / 签名**：`64,934,942` bytes / `2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 1. 本轮修复（对 12-18 实车反馈）

1. **爱动漫无 Clash 直连加载恢复**（`OkGoHelper.java`、`Connect.java`、`SmartMediaDns.java`）：`Connect` 的站源请求改走独立 `OkGoHelper.getSiteClient()`（专用 `SmartMediaDns` + 直连 DoH 兜底、4s 连接超时；只在 active fallback 时重试一次 GET，不重放 POST），恢复无代理直连。MuMu 无 Clash 无代理下「爱动漫」列表/详情/全屏实播通过。
2. **下一集加载框互斥**（`PlayFragment.java`、`VodController.java`）：`fragmentTipVisible` 期间隐藏 `mBufferingHud` 与网速文字；`goPlayUrl` 始终 `hideTip()` 交接缓冲 HUD（复用 Exo 时也生效），不再出现两个加载框重叠。
3. **应用内音量 1% 微调**（`VolumeBoostMath.java`）：`GESTURE_DETENT` 0.05 → 0.01；17px 右侧小滑实测 100→101→102→101→100。**仅手势细化，未改 DSP，未改车机系统音量，非实车。**
4. **主机测试同步**：`AudioVolumeRoutingHostTest.java`、`SmartMediaDnsHostTest.java`、`VolumeBoostMathHostTest.java` 更新 1% 档位断言并补 `hasActiveFallback` 断言。

## 2. 门禁与 MuMu 2880×1620 实播验收

- **主机回归**：40/40 `ALL_HOST_TESTS_PASS`（含上述 3 个测试文件）。
- **APK 门禁**：`B01_APK_PASS`（`minSdk=32`，`arm64-v8a`，`64,934,942` bytes，SHA-256 `3a9ec009…`），`apksigner` 证书 `2feb63c5…`。
- **MuMu 2880×1620 d160 无 Clash 无代理真实订阅「爱动漫」实播**（实例 0，完成后已恢复旋转并释放租约）：
  - `CAR_DISPLAY_PASS`；覆盖安装后设备 `pm path` SHA-256 与锁定包一致（3a9ec009…）；`AppUpdate` R2 查询 local=3.1.0-car.7-r120 remote=3.1.0-car.7-r119 hasUpdate=false；
  - 真实订阅 `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json`，首站「爱动漫」（`./js/爱动漫.js?v=3`）日番列表 → 详情 → 全屏实播《冰剑的魔术师将要统一世界 第二季 01》：`1920×1080`、`片源 23.98 fps`、进度 `00:39 → 00:53`、seek `14:00 / 24:15`、下载速率 `476 KB/s`；全屏控制栏「刷新」在位、无「弹幕搜索」/「换源」；
  - 下一集 01→02：16.09s 内 28 张连续截图，仅 6 张「缓冲中 · X KB/s」、0 张「正在加载」、0 张同时出现，`overlapDetected=false`；
  - 音量微调：100→101→102→101→100，最小步进 1%（旧 5% 会跳 5），最终恢复 100%；
  - 日志：0 崩溃、0 FATAL、0 ANR、0 `MPEG4Writer`/`BufferQueueProducer` 错误，`HlsPrefetch` `hits=30 stream=31 miss=1`、`circuit=0`。
- **边界**：MuMu 仅是功能代理，**非实车**；本轮音量仅手势细化，未改 DSP。
- 原始证据：`C:\Users\WIN10\.gemini\antigravity\brain\743ee376-e2ca-4cfe-85df-e78e3c7180a6\scratch\verify\`（`report.json` / `SUMMARY.md`）。

## 3. 发布回读

- R2 主通道：`https://dl.736.de5.net/tvboxos-car-2880/latest.json` — version `3.1.0-car.7-r120` / versionCode 92 / size 64934942 / sha256 `3a9ec009…`；
- GitHub Release：`https://github.com/736368217/tvboxos-car-2880/releases/tag/v3.1.0-car.7-r120` — asset digest `sha256:3a9ec009…`、size 64934942；
- 双端版本、签名证书、SHA-256 摘要与本地锁定的 `verify/apk/sha-lock.json` 一致。
