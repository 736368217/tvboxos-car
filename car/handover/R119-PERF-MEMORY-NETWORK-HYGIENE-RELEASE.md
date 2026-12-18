# r119 发布与验收记录（全仓性能 / 显存 / 网络韧性专项优化）

- **版本**：`3.1.0-car.7-r119` / `versionCode 91`
- **源码提交**：`ed0956b0`（`main`）
- **安装包 SHA-256**：`39ea10e5e987b9af1010956e56caf7153c721074e4007297c972f5499c74997f`
- **体积 / 签名**：`64,934,942` bytes / `2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 1. 本轮 10 项高价值优化

1. **冷启动去主线程同步阻塞**（`App.java`、`EpgUtil.java`）：将 `108 KB` `epg_data.json` 改为直播 EPG 查询时线程安全懒加载，消除冷启动主线程同步读取与 Gson 解析开销。
2. **海报显存减半 & 跳过冗余软件裁圆角**（`ImgUtil.java`）：在 `RoundedPosterLayout` 硬件圆角容器内跳过 Glide CPU 软件 `RoundedCorners` 重绘并改用 `RGB_565` 解码，降低 ~50% 位图显存；复用静态 `Gson`。
3. **死图床域名短熔断**（`CoverStore.java`）：对 `fffgood.com` 等不可达图床域名连续失败 3 次后触发 5 分钟域名级冷却，防止拖垮 2 线程封面缓存池。
4. **HLS 预取连接池扩容**（`OkGoHelper.java`）：`prefetchClient` 调整为 `maxRequests=24`、`maxRequestsPerHost=12`、`ConnectionPool(12, 2m)`，为 6 worker + straggler hedge 留足并发余量。
5. **GitHub 直连非流式读超时上限**（`GitHubCdnInterceptor.java`）：非流式直连请求增加 `6s` 读超时上限，避免直连半挂吃满 `20s` 才切换 CDN 镜像（APK 流式下载仍保留调用方读超时）。
6. **播放页 1Hz 心跳零冗余分配与重排**（`VodController.java`）：复用 `SimpleDateFormat`/`Date`，对时钟、网速、分辨率文本去重后再 `setText`，并将系统负载采样线程设为守护命名线程。
7. **消除全仓防连点 `Handler` 分配与 View 泄漏**（`FastClickCheckUtil.java`）：复用主线程静态 `Handler` + `WeakReference<View>`（覆盖全仓 100+ 处点击入口）。
8. **文件/缓存 IO 原子化与线程安全**（`FileUtils.java`、`MD5.java`、`HomeActivity.java`）：`saveCache` 改走临时文件原子写、`readFileToString` 改用 `StringBuilder`、`cachedDirFiles` 改用 `ConcurrentHashMap`、`getCache` 修复 32 位过期时间戳与过期仍返回缺陷、`getFileMd5` 改用 try-with-resources + 16KB 缓冲、复用 `Gson`。
9. **快搜空指针防护 & CPU 采样归一化**（`QuickSearchAdapter.java`、`SystemUsage.java`）：修复已删站点 `getSource()` 返回 null 导致的快搜 NPE；`appCpuPercent()` 改为按真实墙钟间隔归一化。
10. **主机单测覆盖**（`R119OptimizationHostTest.java`、`GitHubCdnTransportTest.java`）：新增 r119 回归测试与直连读超时单测。

## 2. 门禁与 MuMu 2880×1620 实播验收（Hydrogen 子代理执行，Neon 视觉复核）

- **主机回归**：`40/40 ALL_HOST_TESTS_PASS`（含 `R119OptimizationHostTest`、`run_github_cdn_host_test`）。
- **APK 门禁**：`B01_APK_PASS`（`minSdk=32`，`arm64-v8a`，`64,934,942` bytes，SHA-256 `39ea10e5…`）。
- **MuMu 2880×1620 d160 真实订阅「爱动漫」实播验收**（实例 index 0，完成后已恢复旋转并释放租约）：
  - `CAR_DISPLAY_PASS`，覆盖安装后设备 `pm path` SHA-256 与构建包逐字节一致；
  - 冷启动 `AppUpdate` R2 主通道检查成功（`local=3.1.0-car.7-r119`）；
  - 真实订阅「爱动漫 → 日番」10 张封面在硬件圆角 + `RGB_565` 下全部清晰正常渲染、圆角与标题遮罩完全贴合；
  - 全屏实播《冰剑的魔术师将要统一世界 第二季 01》：视频尺寸 **`1920 X 1080`**、帧率 **`片源 23.98 fps`**、进度 **`00:18` → `00:33` → seek `13:52 / 24:15`**、seek 实测下载速率 **`1.2 MB/s`**；
  - `HlsPrefetch` `hits=18`、`stream=11`、`hedges=1(win=1)`、**`circuit=0`**；`CarFocus` 同步授权、`CarAudioGain` 正常；主栏「刷新」在位、无「弹幕搜索」、无误弹「换源」；App **0 崩溃**、`0` `MPEG4Writer` 错误、`0` `BufferQueueProducer` 错误。
- **发布回读**：R2 主通道与 GitHub Release `v3.1.0-car.7-r119` 上传并回读一致（SHA-256 `39ea10e5e987b9af1010956e56caf7153c721074e4007297c972f5499c74997f`）。
