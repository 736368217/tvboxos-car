package com.github.tvbox.osc.ui.dialog;

import android.Manifest;
import android.app.Activity;
import com.github.tvbox.osc.diag.DiagLog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;

import com.github.tvbox.osc.BuildConfig;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.car.CarEnhance;
import com.github.tvbox.osc.car.InAppBackButton;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.ui.activity.AudioDiagnosticActivity;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.greenrobot.eventbus.EventBus;

import xyz.doikki.videoplayer.render.VideoEnhanceTiers;

/** Advanced settings using the same sheet and option rows as the original app dialogs. */
public class AdvancedSettingsDialog extends SettingSheetDialog {
    private final Runnable onChanged;

    public AdvancedSettingsDialog(@NonNull Context context, Runnable onChanged) {
        super(context, "高级设置");
        this.onChanged = onChanged;
        render();
    }

    private void render() {
        rebuildRowsPreservingScroll(() -> {
            final Activity owner = ownerActivity();

            addSectionHeader("影音增强");

            final TextView[] audioValueRef = new TextView[1];
            audioValueRef[0] = addRow("智能音效", "人声动态优化与舱内路噪自适应（关闭为原始直通）",
                    CarEnhance.audioEnhancementEnabled() ? "已开启" : "已关闭", v -> {
                        CarEnhance.toggleAudioEnhancement();
                        updateRowValue(audioValueRef[0], CarEnhance.audioEnhancementEnabled() ? "已开启" : "已关闭");
                        notifyChanged();
                    });

            addRow("应用内音量", "播放页左右区域上下滑动调整，不修改系统音量",
                    Math.round(CarEnhance.appGain() * 100) + "%", null);

            addRow("音量测试片", "使用当前 EXO 音频处理档位播放内置诊断片", "播放", v -> {
                if (owner != null) owner.startActivity(new Intent(owner, AudioDiagnosticActivity.class));
            });

            int srPref = CarEnhance.preferredSrTier();
            addRow("超分档位", "播放页「超分补帧」开关开启时使用的超分档位（当前：" + (CarEnhance.videoSrEnabled() ? "已开启" : "已关闭") + "）",
                    "Lv" + srPref + " " + VideoEnhanceTiers.srName(srPref), v -> showTierPicker(true));

            int memcPref = CarEnhance.preferredMemcTier();
            addRow("补帧档位", "播放页「超分补帧」开关开启时使用的补帧档位（当前：" + (CarEnhance.videoInterpEnabled() ? "已开启" : "已关闭") + "）",
                    "Lv" + memcPref + " " + VideoEnhanceTiers.memcName(memcPref), v -> showTierPicker(false));

            addSectionHeader("返回手势");

            final TextView[] backValueRef = new TextView[1];
            backValueRef[0] = addRow("本应用返回", "边缘手势返回组件",
                    InAppBackButton.isEnabled() ? "已开启" : "已关闭", v -> {
                        InAppBackButton.setEnabled(owner, !InAppBackButton.isEnabled());
                        updateRowValue(backValueRef[0], InAppBackButton.isEnabled() ? "已开启" : "已关闭");
                        notifyChanged();
                    });

            addRow("carclash 返回状态", "只有 carclash 提供只读状态接口后才能精确判断",
                    InAppBackButton.carClashBackSummary(getContext()), null);

            final TextView[] sideValueRef = new TextView[1];
            sideValueRef[0] = addRow("触发位置", "从屏幕边缘向内滑动",
                    HawkConfig.BACK_SIDE_RIGHT.equals(InAppBackButton.getSide()) ? "右侧" : "左侧", v -> {
                        String curSide = InAppBackButton.getSide();
                        String nextSide = HawkConfig.BACK_SIDE_RIGHT.equals(curSide)
                                ? HawkConfig.BACK_SIDE_LEFT : HawkConfig.BACK_SIDE_RIGHT;
                        InAppBackButton.setSide(owner, nextSide);
                        updateRowValue(sideValueRef[0], HawkConfig.BACK_SIDE_RIGHT.equals(nextSide) ? "右侧" : "左侧");
                        notifyChanged();
                    });

            final TextView[] hideValueRef = new TextView[1];
            int initSeconds = InAppBackButton.getHideSeconds();
            hideValueRef[0] = addRow("提示自动隐藏", "隐藏后仍可从边缘发起手势",
                    initSeconds == 0 ? "常驻" : initSeconds + " 秒", v -> {
                        int cur = InAppBackButton.getHideSeconds();
                        int next = cur == 4 ? 6 : cur == 6 ? 8 : cur == 8 ? 0 : 4;
                        InAppBackButton.setHideSeconds(owner, next);
                        updateRowValue(hideValueRef[0], next == 0 ? "常驻" : next + " 秒");
                        notifyChanged();
                    });

            final TextView[] brightnessValueRef = new TextView[1];
            brightnessValueRef[0] = addRow("亮度手势", "播放页左侧上下滑动调整窗口亮度",
                    Hawk.get(HawkConfig.BRIGHTNESS_GESTURE, false) ? "已开启" : "跟随系统", v -> {
                        boolean next = !Hawk.get(HawkConfig.BRIGHTNESS_GESTURE, false);
                        Hawk.put(HawkConfig.BRIGHTNESS_GESTURE, next);
                        updateRowValue(brightnessValueRef[0], next ? "已开启" : "跟随系统");
                        notifyChanged();
                    });

            addSectionHeader("诊断与缓存");

            addRow("订阅缓存", "首页优先使用缓存；这里立即拉取并刷新首页", "立即更新", v -> {
                if (owner == null) return;
                Toast.makeText(getContext(), "正在更新订阅…", Toast.LENGTH_SHORT).show();
                ApiConfig.get().loadConfig(false, new ApiConfig.LoadConfigCallback() {
                    @Override public void notice(String msg) { }

                    @Override public void success() {
                        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_HOME_SOURCE_CHANGE, 0));
                        Toast.makeText(getContext(), "订阅已更新", Toast.LENGTH_SHORT).show();
                    }

                    @Override public void error(String msg) {
                        Toast.makeText(getContext(), "更新失败：" + msg, Toast.LENGTH_SHORT).show();
                    }
                }, owner);
            });

            addRow("诊断上传授权", "默认仅本机；授权后可向公开存储发送日志及已开启的录音",
                    DiagLog.uploadEnabled() ? "已授权" : "仅本机", v -> configureUpload(owner));
            final TextView[] cabinRecValueRef = new TextView[1];
            cabinRecValueRef[0] = addRow("行车诊断录音",
                    "播放时观测底噪并保留短录音，默认关；仅另行授权后上传",
                    com.github.tvbox.osc.diag.CabinAudioRecorder.get().statusSummary(), v -> {
                boolean cabinRec = com.github.tvbox.osc.diag.CabinAudioRecorder.isEnabled();
                if (!cabinRec) {
                    if (!com.github.tvbox.osc.diag.CabinAudioRecorder.hasRecordPermission(getContext())) {
                        if (owner != null) {
                            ActivityCompat.requestPermissions(owner, new String[]{Manifest.permission.RECORD_AUDIO}, 1041);
                            Toast.makeText(getContext(), "请授予麦克风权限后再次开启自动录音", Toast.LENGTH_LONG).show();
                        }
                    } else if (com.github.tvbox.osc.diag.CabinAudioRecorder.setEnabled(getContext(), true)) {
                        Toast.makeText(getContext(), "已开启播放诊断录音（退出播放即停）", Toast.LENGTH_SHORT).show();
                    }
                } else {
                    com.github.tvbox.osc.diag.CabinAudioRecorder.setEnabled(getContext(), false);
                    Toast.makeText(getContext(), "已关闭播放诊断录音", Toast.LENGTH_SHORT).show();
                }
                updateRowValue(cabinRecValueRef[0], com.github.tvbox.osc.diag.CabinAudioRecorder.get().statusSummary());
                notifyChanged();
            });

            addRow("录音自测 (5秒)", "独立验证开麦、底噪与 AAC 编码", "开始自测", v -> {
                Toast.makeText(getContext(), "正在自测录音 5 秒…", Toast.LENGTH_SHORT).show();
                com.github.tvbox.osc.diag.CabinAudioRecorder.get().runSelfTest(getContext(), msg -> {
                    if (owner != null) {
                        owner.runOnUiThread(() -> {
                            if (!isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
                            Toast.makeText(getContext(), msg, Toast.LENGTH_LONG).show();
                            render();
                        });
                    }
                });
            });

            addRow("导出诊断包", "打包全部本地日志与录音到下载目录/局域网", "导出 ZIP", v -> {
                final android.content.Context ctx = getContext();
                Toast.makeText(ctx, "正在打包诊断包…", Toast.LENGTH_SHORT).show();
                // 本地缓存最多 32 MB，压缩必须离开主线程，否则会 ANR。
                new Thread(() -> {
                    final java.io.File zip = com.github.tvbox.osc.diag.DiagLog.exportDiagnosticZip(ctx);
                    final String lan = com.github.tvbox.osc.server.ControlManager.get().getAddress(false);
                    if (owner == null) return;
                    owner.runOnUiThread(() -> {
                        if (zip != null && zip.isFile()) {
                            String hint = "已导出 " + (zip.length() / 1024) + "KB：" + zip.getName();
                            if (lan != null && !lan.isEmpty()) {
                                hint += "\n局域网下载：" + lan + "diag.zip"
                                        + "\nX-Diag-Token: " + com.github.tvbox.osc.server.RemoteServer.getDiagSessionToken();
                            }
                            if (isShowing() && !owner.isFinishing() && !owner.isDestroyed()) {
                                new android.app.AlertDialog.Builder(owner).setTitle("已导出 · 下载凭据 5 分钟有效")
                                        .setMessage(hint).setPositiveButton("关闭", null).show();
                            }
                        } else {
                            Toast.makeText(getContext(), "导出失败：暂无可用日志", Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "diag-zip-export").start();
            });

            addRow("诊断日志上传", "上传当前诊断批次到发布通道", "立即上传", v -> {
                if (!DiagLog.uploadEnabled()) { configureUpload(owner); return; }
                com.github.tvbox.osc.diag.DiagLog.event("diag_upload_manual");
                com.github.tvbox.osc.diag.DiagLog.uploadNow();
                Toast.makeText(getContext(), com.github.tvbox.osc.diag.DiagLog.status(), Toast.LENGTH_LONG).show();
            });

            addRow("诊断信息", "复制版本与当前功能状态", "复制", v -> {
                ClipboardManager clipboard = (ClipboardManager) getContext()
                        .getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("TVBox 诊断",
                            "TVBox " + BuildConfig.VERSION_NAME
                                    + "\nvolume=" + Math.round(CarEnhance.appGain() * 100) + "%"
                                    + "\naudio=" + CarEnhance.audioProcessingMode().label
                                    + "\nback=" + InAppBackButton.getMode()
                                    + "\ncarclash=" + InAppBackButton.carClashBackSummary(getContext())
                                    + "\ncabinRec=" + com.github.tvbox.osc.diag.CabinAudioRecorder.get().statusSummary()));
                }
                Toast.makeText(getContext(), "诊断信息已复制", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void configureUpload(Activity owner) {
        if (owner == null || owner.isFinishing() || owner.isDestroyed()) return;
        android.widget.EditText input = new android.widget.EditText(owner);
        input.setSingleLine(true);
        input.setHint("仅填写设备专用的只写令牌");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSaveEnabled(false);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(owner).setTitle("诊断上传授权")
                .setMessage("授权后自动补传本地日志和已开启的行车录音，可能含个人信息，存储内容可公开读取。撤销不删除已上传资料。")
                .setView(input).setNegativeButton("取消", null)
                .setNeutralButton("撤销授权", (d, w) -> saveCredential(owner, ""))
                .setPositiveButton("授权上传", (d, w) -> {
                    String token = input.getText().toString().trim();
                    if (!token.isEmpty()) saveCredential(owner, token);
                }).create();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private void saveCredential(Activity owner, String value) {
        DiagLog.configureUpload(value, ok -> owner.runOnUiThread(() -> {
            if (!isShowing() || owner.isFinishing() || owner.isDestroyed()) return;
            Toast.makeText(owner, ok ? (value.isEmpty() ? "已撤销" : "已保存，上传结果见诊断信息") : "无法保存授权", Toast.LENGTH_SHORT).show();
            render();
        }));
    }

    private void showTierPicker(final boolean superResolution) {
        SettingSheetDialog picker = new SettingSheetDialog(getContext(), superResolution ? "超分档位" : "补帧档位");
        int current = superResolution ? CarEnhance.preferredSrTier() : CarEnhance.preferredMemcTier();
        int maxTier = superResolution ? VideoEnhanceTiers.SR_ANIME : VideoEnhanceTiers.MEMC_SAFE_FLOW;
        for (int tier = 1; tier <= maxTier; tier++) {
            final int selected = tier;
            String label = "Lv" + tier + " " + (superResolution
                    ? VideoEnhanceTiers.srName(tier) : VideoEnhanceTiers.memcName(tier));
            picker.addOption(label, tier == current, v -> {
                if (superResolution) {
                    CarEnhance.setPreferredSrTier(selected);
                } else {
                    CarEnhance.setPreferredMemcTier(selected);
                }
                notifyChanged();
                render();
                picker.dismiss();
            });
        }
        picker.setCloseText("关闭");
        picker.show();
    }

    private void notifyChanged() {
        if (onChanged != null) onChanged.run();
    }
}
