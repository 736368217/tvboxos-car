# r114 沉稳原生车机视觉回归发布说明

- **版本**：`3.1.0-car.7-r114`（`versionCode 86`）
- **代码提交**：`59a3e40c3d3515e730eb6a81473a874316d2ebfe`
- **最终 APK**：`TVBox-Original-Feature-3.1.0-car.7-r114.apk`
  - 大小：`64,893,982` 字节
  - SHA-256：`3dab4e14f6e7e800e22e13a8c8c9446cc28cf7aa611b1da3fb9ae48c9c40eab3`
  - 签名证书 SHA-256：`2feb63c511cd725795cadc8fa890f9cbc754fe59c0bbfe0787ac33f94f44fa9c`

## 调整背景

`r113` 在功能、交互与底层流畅度上完成了全链路升级，但视觉上引入了大面积 1mm 细线框描边、荧光青色 `#02F8E1`、首页顶栏重复导航按钮、搜索页亮橙主按钮以及高级设置多行描述撑高裁切，整体观感偏「轻浮 / 网页后台风」。`r114` 在 **100% 保留 `r113` 全部功能、播放 HMI、异步封面解码缓存、Room WAL、DiagLog/CabinAudioRecorder 与稳定性修复** 的前提下，全面回归原版沉稳、厚重、可靠的原生车机大屏视觉语言。

## 核心改动

1. **视觉材质与色彩回归（`colors.xml` + 12 组 Drawable）**
   - 去除所有空闲态卡片/按钮/设置项的 `1mm` 细线框描边，恢复原版无描边实心哑光深灰蓝材质（`color_6C3D3D3D` / `color_6632364E` / `color_CC353744`）。
   - 去除荧光青色 `#02F8E1`，选中态统一回归原版实心主题蓝（`@color/color_BD0CADE2`）+ 纯白文字，按压态采用实心稳重亮度抬升，焦点态保持纯净白框。
   - 播放器进度条保持 `18px` 车规粗轨与 `36/50px` 大滑块，进度色与滑块环改为沉稳原生主题蓝 `#0CADE2`。
2. **首页与设置页克制排布**
   - `activity_home.xml` / `HomeActivity.java`：移除顶栏重复的「搜索 / 设置」导航按钮与 `TVBox ▾` 下拉线框，恢复左端无边框粗体标题（轻点仍可直接切源、长按清缓存刷新）与右端日期时间，保持顶栏常驻不折叠。
   - `fragment_model.xml` / `ModelSettingFragment.java`：移除顶部线框「‹ 返回」按钮与荧光青色文字，分组标题改为克制灰白，开启/关闭状态改为纯白/柔和灰白；将「关于」移入首行与「高级设置 / 检查更新」并排，消除底部 5 列拥挤排版，所有保留设置项在单屏内舒展呈现。
   - `item_dialog_setting_row.xml` / `SettingSheetDialog.java`：恢复紧凑单行实心哑光条目（与 `r112` 密度一致），消除多行说明撑高导致底部条目裁切的问题，同时保留开关切换不跳顶的滚动位置保持能力。
3. **搜索 / 历史 / 收藏 / 诊断页细节修正**
   - `activity_search.xml`：移除突兀亮橙主按钮，统一为无描边实心哑光按钮；默认展开三栏键盘消除左下大块空白，同时保留输入框直接触控调起输入法、清空历史二次确认、历史词滚动与 OkGo 生命周期修复。
   - `activity_history.xml` / `activity_collect.xml`：管理/清空按钮改为无描边实心哑光风格，保留清晰中文空态。
   - `activity_audio_diagnostic.xml`：收紧左上角 HUD 边距与字号并去描边，彻底消除对诊断视频顶部标题的遮挡。

## 验证结果与实车边界

- **主机回归**：`ALL_HOST_TESTS_PASS`（35/35 套件 + `javac`，exit 0）。
- **B01 APK 门禁**：`B01_APK_PASS`（`minSdk=32`、`arm64-v8a`）。
- **MuMu `vm0` 验收（2880×1620 d160）**：`MUMU_R114_VERIFY_PASS`——覆盖安装保留数据、远端 SHA-256 精确匹配、`CAR_DISPLAY_PASS`、0 崩溃、0 ANR、0 `No adapter attached`、`CarAudioGain` V8 与原声切换实测生效；首页、设置、高级设置、搜索、历史、音量诊断页 6 张 2880×1620 截图逐页核验确认无描边网页感、无荧光色、无裁切重叠；验收完成后恢复显示旋转并释放租约。
- **实车验证边界**：MuMu `vm0` 未配置线上视频订阅源，真实片源 `DetailActivity` / `VodController` 在线播放控制栏与零跑 B01（API 32）真车触控/听感需实车 OTA 升级后确认。
