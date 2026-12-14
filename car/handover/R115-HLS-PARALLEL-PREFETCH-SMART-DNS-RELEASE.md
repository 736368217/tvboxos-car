# r115 HLS 并发切片预取提速、多 IP 智能 DNS 与真实订阅实播验收发布说明

- **版本**：`3.1.0-car.7-r115`（`versionCode 87`）
- **代码提交**：`d983af7f8b62a92075da686ef5e4b3d304d6fd71`
- **最终 APK**：`TVBox-Original-Feature-3.1.0-car.7-r115.apk`
  - 大小：`64,914,462` 字节
  - SHA-256：`f1c46eed2875e0fbda65d8352b2eeb7c72daa6742af0ffb5721f7ec4e93c56c9`
  - 签名证书 SHA-256：`2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 一、200 KB/s 卡顿根因实证

1. **12-11 / 12-14 实车日志证据**：播放「爱动漫」`akua.girigirilove.com` 1080p H.264 番剧期间，多次出现 `echo-exo-buffering-net bufferedAheadMs=0~489ms, exoSpeedKBps=60~280`。
2. **对 `akua.girigirilove.com` 9 个 IPv4 节点实测基准**：
   - 该站位于 Cloudflare 海外边缘（`LAX` / `AMS`，TCP RTT `188–301 ms`），其中 1 个节点（`192.210.193.148`）直接读超时。
   - **单条 keep-alive TCP 连接**：顺序拉取 4 个 `.ts` 切片均速仅 **`101.6 KB/s`**（单 IP 测速 `93–157 KB/s`），叠加每个 1–3 秒短切片的 `400–1100 ms` TTFB 空转，低于 1080p 番剧码率（`200–350 KB/s`），必然周期性掏空缓冲。
   - **多路独立 HTTP/1.1 并发连接**：3–8 路独立 TCP 并发聚合吞吐立即提升至 **`356–779 KB/s`**（**3.5×–7.7×**）；而标准 OkHttp 默认 HTTP/2 会把并发流复用在同一条 TCP 上，无法突破单连接限速。

## 二、核心技术改造

1. **`HlsPrefetchEngine` + `HlsVodPlaylistParser` + `HlsPrefetchDataSource`**（`player/src/main/java/xyz/doikki/videoplayer/exo/`）
   - 透明包装 `HlsMediaSource` 上游 `DataSource`：自动解析点播 VOD `.m3u8` 切片列表（安全旁路主清单 `EXT-X-STREAM-INF`、无 `ENDLIST/VOD` 的直播流与 `EXT-X-BYTERANGE`）。
   - **6 路独立 HTTP/1.1 TCP 滑动预取**：始终只向前预取 6 个切片（约 20 秒），内存硬帽 **`24 MiB`**（超限或过时切片即时释放，不浪费手机热点流量）；支持边下边播流式读取，拖动进度或切集时即时取消旧任务。
   - **慢切片自动对冲竞速（Straggler Hedging）**：当播放当前切片耗时 `>3.5s` 且速率 `<90 KB/s` 或停滞 `>3s` 时，自动在独立连接/健康 IP 上发起一路竞速请求，先完成者直接替换并取消慢连接。
   - 真实网络字节直接上报 `ExoTransferSpeedTracker`，内存命中不重复计费，确保顶部网速显示真实准确。
2. **`SmartMediaDns` + `ItvPrefetchClient`**（`player/.../SmartMediaDns.java`、`app/.../OkGoHelper.java`）
   - 为媒体客户端启用 IPv4 优先、60 秒 DNS 缓存、多 IP 健康轮询与 `EventListener` 自动失败惩罚（60 秒冷却），避开超时失效边缘节点。
   - 独立构建强制 `Protocol.HTTP_1_1` 的 `prefetchClient`（8 连接池 / 每主机最大 8 并发），并在 `ExoMediaPlayer.reset()` / `release()` 时释放活动预取会话。
3. **播放器控制栏动态注入按钮对齐**（`VodController.java`、`player_vod_control_view.xml`）
   - 实测真实订阅时发现远端 `spider.jar` 会动态向 `play_btn_group` 注入「弹幕搜索」按钮，此前导致与「更多…」错位重叠；现通过 `OnHierarchyChangeListener` 自动统一 44mm 高度、垂直居中、圆角样式与间距。
4. **真实订阅与实播强制规则固化**
   - 已写入 `AGENTS.md`、`README.md` 与 `car/handover/MUMU-VERIFICATION-SPEC.md`：以后每轮设备验收必须导入 `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json` 并重点实测首站「爱动漫」列表 → 详情 → 真实全屏起播。

## 三、验收证据

- **主机回归**：`ALL_HOST_TESTS_PASS`（36/36 套件 + `javac`，含新增 `HlsPrefetchHostTest`）。
- **B01 门禁**：`B01_APK_PASS`（`minSdk=32`、`arm64-v8a`、证书 `2feb63c5…`）。
- **MuMu `vm0` 真实订阅「爱动漫」实播验收（2880×1620 d160）**：`MUMU_R115_VERIFY_PASS`
  - 成功导入车主订阅并加载首站「爱动漫 · 动漫」（`PSYREN 决战游戏` 01）。
  - 视频尺寸 `1920×1080`（`video/avc`，`rendered=223 skipped=0 dropped=0`）；两次递增进度 `00:09 → 00:24` 及续播 `00:00 → 00:13`。
  - 实时下载速率实测 **`641 KB/s` → `895 KB/s` → `1.3 MB/s` → `1.6 MB/s`**（相较此前单连接 `100–250 KB/s` 提升 3×–6×+）。
  - `HlsPrefetch` 日志实证：`hits=6 stream=4 miss=0` 及 `hits=11 stream=5 miss=0 hedges=1(win=1)`（`hedge won idx=1 bytes=1404172` 在 174 ms 内救回慢切片），0 崩溃、0 ANR。
  - 全屏控制栏复核截图确认「暂停 / 上一集 / 下一集 / 选集 / 线路 / 1.0x / 智能音效开 / 更多… / 弹幕搜索」全部整齐居中、零重叠。
- **实车验证边界**：MuMu API 35 仅做功能代理验证；零跑 B01（API 32）真车在手机 5G 热点与高速行车切基站场景下的实际流畅度，待实车 OTA 升级 `r115` 后结合实车日志复核。
