# r117 发布与验收记录（V8.4 男声平衡 + Fake-IP DoH 自愈/防卡死 + 控制栏/退出/启动检查更新/封面圆角）

- **版本**：`3.1.0-car.7-r117` / `versionCode 89`
- **源码提交**：`df61f021`（`main`）
- **安装包 SHA-256**：`df3e23f018f74789811a579a08cefd7e1b9b1fc76a5d58406b5878881c6f6a4b`
- **体积 / 签名**：`64,918,558` bytes / `2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 1. 2026-12-16 实车日志与录音根因取证

1. **男声低到听不清（非单一片源过拟合，而是 V8 分频结构缺陷）**
   - 车内录音 `part_2` @ `19:21:25`（《学生会也有洞！》EP 10）：*"这调音有问题，阿梅说的话完全听不见啊！男声压得太低，只把女声调亮了！"*；`part_3` @ `19:23:58`：*"刚才那一句真的轻到听不见。"*
   - 同刻日志 `CarAudioGain` 实证：`19:21:12.815` 轻声男声出现 `inPeak=0.0214 -> outPeak=0.0121`（`rmsRatio=0.556`，即 **-5.1 dB 衰减**），仅 1 秒后 `19:21:13.845` 女声获得 `rmsRatio=3.429`（**+10.7 dB 提升**），同一对白内相差 **15.8 dB**。
   - 根因：原 LR2 低/中分频点在 **`250 Hz`**，把男声基频（`100–240 Hz`）切入 `lowBuf` 并叠加高速 `-2.5 dB` 削减、无 M/S 中置聚焦、无轻声提升，同时降低男声的 `vocalRatio` 导致被 `SOFT_VOCAL_RATIO_MIN = 0.44` 拒之门外；而女声基频与谐波完整落在被重度提亮的 `midBuf` + `2.4 kHz` 存在感频段。
2. **中途卡死（89 秒冻结）+「爱动漫」持续失败直至强杀进程**
   - `19:03:36–19:14:37` 车机网络/热点的 Clash Fake-IP（`198.18.0.0/15`）通道异常，`akua.girigirilove.com/198.18.2.13`、`fffgood.com/198.18.2.5`、`dl.736.de5.net/198.18.2.2` 均经 `/10.97.153.36` 建连超时。
   - App 自身叠加 4 个放大器缺陷：
     1. `SmartMediaDns` 缓存了 `198.18.2.13` 且建连失败不驱逐缓存、也没有直连 DoH 兜底；
     2. `OkGoHelper` `ItvClient` 8s 建连超时与 `PlayFragment` 8s 换线超时撞车，没等到失败回调就被判整站失效；
     3. `HlsPrefetchEngine` 使用静态 8 线程 `SHARED_POOL` 且无熔断，`idx=354` 连续发起 7 次 `hedge start` 耗尽线程池；
     4. `ExoMediaPlayer.isParsingError` 把 HLS 网络 `SocketTimeoutException` 误判为解析错误循环触发 `retryAsHls`，叠加 `ExoPlayer` 缓冲恢复复用旧 `mMediaSource`，造成 `19:04:05 -> 19:05:34` 长达 89 秒假死。

## 2. 本轮 7 项修复

1. **音频 V8.4 男声平衡（`CarAudioV8Engine.java` + `AudioDynamicsHostTest.java`）**：
   - 低/中 LR2 分频点由 `250 Hz` 下探至 **`110 Hz`**，男女声基频统一进入 `midBuf`；
   - 高速低切由 `-2.5 dB` 收温和至 `-1.2 dB`（仅作用于 `<110 Hz` 次低频路噪），`2.4 kHz` 亮度倾斜由 `+1.4 dB` 收至 `+0.7 dB`，`SOFT_VOCAL_RATIO_MIN` 调整至 `0.40`；
   - 新增男女声高速电平一致性主机单测：正常语速差 **`0.35 dB`**、轻声（`-35 dBFS`）差 **`0.45 dB`**（男声实得 `+10.73 dB`）。
2. **Fake-IP DoH 自愈与防卡死（`SmartMediaDns.java`、`OkGoHelper.java`、`HlsPrefetchEngine.java`、`ExoMediaSourceHelper.java`、`ExoMediaPlayer.java`、`ExoPlayer.java`）**：
   - `SmartMediaDns` 禁止缓存 `198.18.0.0/15` Fake-IP，建连失败即刻驱逐缓存并自动切换直连 IP 引导 DoH（`223.5.5.5` / `119.29.29.29`）60 秒自愈；
   - 媒体客户端建连超时收紧至 `4s`（确保在 `PlayFragment` 8s 换线窗口内完成失败切换与重连）；
   - `HlsPrefetchEngine` 改为 4–24 线程动态有界池 + 连续 3 次失败熔断器并联动清空死连接池/DNS；
   - `ExoMediaPlayer` 不再对 HLS 网络超时触发 `retryAsHls`；`ExoPlayer` 缓冲恢复清连接池并重建 `MediaSource`，同时加入 `exoSpeedKBps >= 32` 活跃下载保护避免误杀正常缓冲流。
3. **播放控制栏回归「刷新」并移除「弹幕搜索」（`player_vod_control_view.xml`、`VodController.java`）**：
   - `play_refresh` 移回底部主行，点击先清连接池与 DNS 再重播；
   - `OnHierarchyChangeListener` 拦截并移除 `spider.jar` 动态注入的任何含「弹幕」文本按钮。
4. **系统设置新增「退出应用」（`fragment_model.xml`、`ModelSettingFragment.java`）**：
   - 「系统与外观」新增哑光「退出应用 · 关闭软件」卡片，触发日志事件后 `finishAffinity()` 并彻底退出进程。
5. **冷启动立即检查更新（`AppUpdate.java`、`HomeActivity.java`）**：
   - 启动延迟由 `5000 ms` 缩至 `800 ms`；每次冷启动立即静默检查一次，不再被旧会话 6 小时节流跳过（同进程内 30 分钟节流）。
6. **封面圆角彻底修复（`RoundedPosterLayout.java`、`item_grid.xml`、`item_user_hot_vod.xml`、`item_search.xml`、`item_search_normal.xml`、`activity_detail.xml`、`shape_thumb_scrim.xml`、`ImgUtil.java`）**：
   - 新增 `RoundedPosterLayout`（`ViewOutlineProvider` 硬件 `9mm` 同心圆角裁剪），统一裁剪海报 `ImageView` 与底部 `thumbScrim`，彻底消除任意图片源下的方角突出问题。

## 3. 门禁与实机代理验收

- **主机回归**：`37/37 ALL_HOST_TESTS_PASS`（`AudioDynamicsHostTest` 103 项全绿，`HlsPrefetchHostTest` 全绿）。
- **APK 门禁**：`B01_APK_PASS`（`minSdk=32`，`arm64-v8a`，`64,918,558` bytes，SHA-256 `df3e23f0…`）。
- **MuMu 2880×1620 d160 真实订阅「爱动漫」实播验收**：
  - `CAR_DISPLAY_PASS`，设备安装 SHA 与构建产物逐字节一致；
  - 冷启动 `AppUpdate` 立即成功校验 R2 清单；
  - 设置页「退出应用」视觉验证通过；
  - 「爱动漫 → 日番」10 张真实封面圆角与底部遮罩完全贴合无方角；
  - 真实片源 `DARKMACHINECHT/01/playlist.m3u8`（1920×1080，`片源 23.98 fps`）连续播放 18+ 切片（`idx=0 -> 8 -> 18/438`，`hits=12 stream=8 miss=0 cacheKB=3233`，实测速度 `443–553 KB/s`），主栏「刷新」可见、「弹幕搜索」已消失，App 零崩溃。
- **发布回读**：R2 主通道与 GitHub Release `v3.1.0-car.7-r117` 均已上传并回读一致（SHA-256 `df3e23f018f74789811a579a08cefd7e1b9b1fc76a5d58406b5878881c6f6a4b`）。
