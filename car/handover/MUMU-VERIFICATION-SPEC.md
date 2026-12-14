# 零跑 B01 设备验收规范

本项目仅服务车主的零跑 B01。产品和构建边界以 [README](../../README.md) 为准，不使用上游多机型矩阵。

## 1. 验收对象

- 真车：SA8295P、Android API 32、`arm64-v8a`、2880×1620 横屏、density 160。
- 产物：`:app:assemblePythonRelease`。调试也只用同一 B01 的 `pythonDebug`。
- MuMu：仅做代理功能验证。API 35 的成功不能证明真车的 OEM 安装、后台、窗口和音频行为。
- 每轮记录源提交/工作树状态、APK SHA-256、包名、版本和签名；设备对 `pm path` 对应文件重新算 SHA。

## 2. 设备所有权与用户数据

先确认会话持有实例池独占租约。只操作自己的实例，结束释放，保留 MuMu 主程序。
优先用独立空实例。必须共享既有实例时，先确认机主 APK、偏好和数据库均可原样恢复，再用临时 Android 用户隔离数据；无法保证恢复就换专用实例。不得用 `pm clear` 清掉机主订阅、历史或收藏。

## 3. 显示门禁

通过 MuMu 插件及 system_server namespace/classpath wrapper 设置：

```sh
wm size reset
wm density reset
wm scaling auto
settings put system accelerometer_rotation 0
settings put system user_rotation 1
wm user-rotation lock 1
wm fixed-to-user-rotation enabled
```

然后运行仓库只读门禁 `car/tests/device/verify_car_display.sh`。必须同时满足：无手动 size/density override，d160，`lock 1`，实际显示与触摸映射完整覆盖 2880×1620，PNG 也是 2880×1620，并出现 `CAR_DISPLAY_PASS`。
模拟器重启后重新验门禁；不能沿用旧结论。真车分辨率不随意修改。

## 4. 内容与播放

验收时必须导入车主自维护的真实订阅 `https://raw.githubusercontent.com/736368217/tvbox/refs/heads/123/xiaosa/api.json`，并**重点验收首站「爱动漫」（`./js/爱动漫.js?v=3`）**。远端脚本只在 Android 执行；禁止再以“未配置订阅”为由跳过真实片源起播验收。

“订阅加载”须有站点数量、非空分类/影片计数。“实际播放”须完整覆盖「爱动漫」真实番剧进入详情页 → 起播 → 全屏控制栏截图、视频尺寸、两次递增播放进度及真实网络下载速率（含 `HlsPrefetch` 命中/网速日志），不得用首页分类成功或内置诊断片替代真实起播。
本地合成 H.264/AAC / 音量诊断片仅用于复跑音频增益、直通旁路与生命周期，不能替代真实站源起播证据。

日常覆盖：

1. 首页、设置、搜索、详情和常用触摸操作；缺少可用站源时记录具体阶段。
2. 小窗和全屏徽标、全屏→详情→首页返回、边缘返回。
3. HOME/失焦真暂停，重新取得焦点只恢复由系统导致的暂停；自家弹窗不停播，手动暂停不被恢复。
4. 进度和历史一致，显式退出不复活，冷启动恢复的保存/实际位置对得上。
5. 增强模式分别验证手动增益、动态压缩与限幅；原声做主机 PCM 逐样本对照，设备确认旁路及静音/焦点状态。换集与重建后模式和保存值一致。
6. R2 查询成功即返回；失败后才试 GitHub CDN。备用节点验证版本 JSON、实际 APK、Range 和签名，不以 HTTP 200 单独判通过。

独立原生套件在 `car/tests/device/r82/`，使用本轮 APK 的 R8 mapping 构建。r82 是测试包名称，不是要求安装旧产品版本。逐条检查断言及最终 result，不能只看 `am instrument` 的进程退出码。

## 5. 构建与交付门禁

只跑 B01 Release、相关主机测试和受影响设备场景。命令见 README 和 `car/ci/README.md`。
旧报告中的 API 19/23、32 位、Java-only 变体和 Play 上架要求不属于当前产品门禁。保留实际影响 B01 的告警和风险，不能降低相关断言阈值凑通过。

按项目既定授权，更新验收通过后默认提交、推送并发布到 R2 主通道与 GitHub 备用 Release；要求 notes、同包摘要和远端回读。用户明确暂停或验收失败时停止。旧 `dl.z736.vip`、阿里云发布链永久退役。

结束前归档本轮证据，恢复显示、音量和用户，确认机主 APK 未改变、测试用户/包已移除，再归还租约。工作区原有未跟踪文件不作清理对象。
