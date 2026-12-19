package com.github.tvbox.osc.car;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import xyz.doikki.videoplayer.player.VideoView;
import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;
import xyz.doikki.videoplayer.render.VideoEnhancePreset;
import xyz.doikki.videoplayer.render.VideoEnhanceTiers;

/**
 * Car edition glue for the two audio/video enhancement features ported from the reference car build:
 *
 * <ul>
 *     <li><b>音效 (audio effects)</b>: the 9-preset Equalizer/BassBoost/Virtualizer/LoudnessEnhancer
 *     chain of {@link AudioEffectController}, attached to the running playback engine's audio
 *     session id. Only the EXO and IJK engines expose one; the system player is skipped.</li>
 *     <li><b>臻彩 (GPU colour grading)</b>: the GL render view {@code GlEnhanceRenderView} that
 *     grades saturation/contrast/brightness on the GPU. It can switch on the current playback;
 *     HDR/Dolby Vision tracks always bypass colour grading.</li>
 * </ul>
 *
 * Preference keys: {@link HawkConfig#HIFI_AUDIO} (int preset, default 0 = off) and
 * {@link HawkConfig#VIDEO_ENHANCE} (stable preset ID; old Boolean/0/1 values are retained).
 */
public final class CarEnhance {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static java.lang.ref.WeakReference<MyVideoView> activeVideo = new java.lang.ref.WeakReference<>(null);

    /** 上一次真正下发到引擎的参数；音量手势只更新变化的值。 */
    private static java.lang.ref.WeakReference<MyVideoView> audioOwner = new java.lang.ref.WeakReference<>(null);
    private static float lastAppliedGain = Float.NaN;
    private static float lastAppliedFactor = Float.NaN;
    private static int lastAppliedSession = Integer.MIN_VALUE;
    private static Mode lastAppliedProcessing;
    private static boolean lastAppliedPcm;
    private static float lastLoggedGain = Float.NaN;
    private static Integer audioPreset;
    private static Boolean audioEnhancement;
    private static Mode drcPreset;

    private CarEnhance() {
    }

    // ------------------------------------------------------------------ audio

    public static int audioMode() {
        if (audioPreset == null) audioPreset = AudioEffectController.modeFromPrefValue(
                Hawk.get(HawkConfig.HIFI_AUDIO, AudioEffectController.MODE_OFF));
        return audioPreset;
    }

    public static void setAudioMode(int mode) {
        Hawk.put(HawkConfig.HIFI_AUDIO, mode);
        audioPreset = mode;
        applyAudio(activeVideo.get());
    }

    public static boolean audioEnhancementEnabled() {
        if (audioEnhancement == null) {
            Object saved = Hawk.get(HawkConfig.AUDIO_ENHANCEMENT, true);
            audioEnhancement = !"false".equalsIgnoreCase(String.valueOf(saved));
        }
        return audioEnhancement;
    }

    /** Single-tap Smart Audio toggle (ON = V8 智能音效, OFF = 原始声音直通). */
    public static void toggleAudioEnhancement() {
        toggleAudioEnhancement(activeVideo.get());
    }

    /** A/B changes the processing path, never the saved gain. */
    public static void toggleAudioEnhancement(MyVideoView view) {
        Mode next = audioEnhancementEnabled() ? Mode.ORIGINAL : Mode.CAR_DIALOGUE_V8;
        setAudioProcessingMode(next, view);
    }

    /** r110+: retire legacy CAR_BALANCED / CAR_HIGHWAY from user selection; ON always uses V8 智能音效. */
    public static Mode audioProcessingMode() {
        return audioEnhancementEnabled() ? Mode.CAR_DIALOGUE_V8 : Mode.ORIGINAL;
    }

    /** Persist the binary Smart Audio choice (ON = CAR_DIALOGUE_V8, OFF = ORIGINAL) and update active EXO sink. */
    public static void setAudioProcessingMode(Mode mode) {
        setAudioProcessingMode(mode, activeVideo.get());
    }

    private static void setAudioProcessingMode(Mode mode, MyVideoView view) {
        boolean enable = mode != null && mode != Mode.ORIGINAL && mode != Mode.OFF;
        Mode selected = enable ? Mode.CAR_DIALOGUE_V8 : Mode.ORIGINAL;
        audioEnhancement = enable;
        drcPreset = enable ? Mode.CAR_DIALOGUE_V8 : Mode.OFF;
        Hawk.put(HawkConfig.AUDIO_ENHANCEMENT, enable);
        if (enable) {
            Hawk.put(HawkConfig.AUDIO_DRC_MODE, Mode.CAR_DIALOGUE_V8.id);
        }
        com.github.tvbox.osc.diag.DiagLog.event("audio_mode_set mode=" + selected.name()
                + " label=" + selected.label + " gain=" + Math.round(appGain() * 100) + "%");
        applyAudio(view != null ? view : activeVideo.get(), true);
    }

    public static void applyAudio(MyVideoView view) {
        applyAudio(view, false);
    }

    /** New players and AudioTracks need a forced update even with the same saved settings. */
    public static void applyAudio(MyVideoView view, boolean force) {
        if (view == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(() -> applyAudio(view, force));
            return;
        }
        if (view.getMediaPlayer() == null) return;
        float gain = view.getAppAudioGain();
        float factor = view.getAudioVolumeFactor();
        Mode processing = audioProcessingMode();
        int session = view.getAudioSessionId();
        boolean pcm = view.usesPcmGain();
        boolean sameView = audioOwner.get() == view;
        boolean policyChanged = processing != lastAppliedProcessing;
        if (!force && Math.abs(gain - lastAppliedGain) < 1e-4f
                && Math.abs(factor - lastAppliedFactor) < 1e-4f
                && !policyChanged && session == lastAppliedSession && pcm == lastAppliedPcm && sameView) {
            return;
        }
        lastAppliedGain = gain;
        lastAppliedFactor = factor;
        lastAppliedProcessing = processing;
        lastAppliedSession = session;
        lastAppliedPcm = pcm;
        if (!sameView) audioOwner = new java.lang.ref.WeakReference<>(view);
        view.syncAudioVolume(processing);
        if (!policyChanged && Math.abs(gain - lastLoggedGain) < 0.20f) return;
        lastLoggedGain = gain;
        Log.i("CarAudio", "runtime_apply processing=" + processing
                + " session=" + session + " gain=" + gain + " factor=" + factor
                + " path=" + (pcm ? "pcm" : "native")
                + " state=" + view.getCurrentPlayState()
                + " player=" + System.identityHashCode(view.getMediaPlayer())
                + " pcmStored=" + view.getPcmGain()
                + " pcmQueued=" + view.getPcmGainQueueCount());
    }

    /** 仅供设置页查询当前视频 View 的增益值。 */
    public static float appGain() {
        MyVideoView view = activeVideo.get();
        return view == null ? Hawk.get(HawkConfig.VOLUME_GAIN, 100) / 100f : view.getAppAudioGain();
    }

    public static void releaseAudio(MyVideoView view) {
        if (audioOwner.get() != view) return;
        audioOwner.clear();
        AudioEffectController.release();
    }

    // ------------------------------------------------------------------ video

    public static int videoMode() {
        return supportedFilter(VideoEnhancePreset.modeFromPrefValue(Hawk.get(HawkConfig.VIDEO_ENHANCE, 0)));
    }

    private static int supportedFilter(int mode) {
        return mode == VideoEnhancePreset.ANIME_DARK || mode == VideoEnhancePreset.ANIME_DAY
                ? mode : VideoEnhancePreset.ORIGINAL;
    }

    public static boolean videoEnhanceEnabled() {
        return videoMode() != VideoEnhancePreset.ORIGINAL;
    }

    public static void setVideoMode(int mode) {
        Hawk.put(HawkConfig.VIDEO_ENHANCE, supportedFilter(mode));
        refreshActiveVideo();

    }
    /** 兼容旧调用：开=1 档基线，关=0 档。 */
    public static boolean videoSrEnabled() {
        return srTier() > VideoEnhanceTiers.SR_OFF;
    }

    /** 兼容旧调用：开=1 档基线，关=0 档。 */
    public static boolean videoInterpEnabled() {
        return memcTier() > VideoEnhanceTiers.MEMC_OFF;
    }

    public static int srTier() {
        return VideoEnhanceTiers.clampSr(readTier(HawkConfig.VIDEO_SR_TIER, HawkConfig.VIDEO_SR));
    }

    public static int memcTier() {
        return VideoEnhanceTiers.clampMemc(readTier(HawkConfig.VIDEO_MEMC_TIER, HawkConfig.VIDEO_INTERP));
    }

    /** 新键优先；旧布尔/0-1 值迁移成 1 档，缺省为 0 档。 */
    private static int readTier(String key, String legacyKey) {
        Object raw = Hawk.get(key, null);
        if (raw == null) raw = Hawk.get(legacyKey, 0);
        if (raw instanceof Number) {
            int value = ((Number) raw).intValue();
            return Math.max(value, 0);
        }
        if (raw instanceof Boolean) return ((Boolean) raw) ? 1 : 0;
        if ("true".equalsIgnoreCase(String.valueOf(raw))) return 1;
        try {
            return Math.max(Integer.parseInt(String.valueOf(raw).trim()), 0);
        } catch (Exception ignored) {
            return 0;
        }
    }

    /** 记住的超分目标档位（1..3）；未单独设置过时沿用当前已开启档位，默认 1 档。 */
    public static int preferredSrTier() {
        int pref = readTier(HawkConfig.VIDEO_SR_PREF_TIER, HawkConfig.VIDEO_SR_TIER);
        if (pref <= VideoEnhanceTiers.SR_OFF) {
            int cur = srTier();
            pref = cur > VideoEnhanceTiers.SR_OFF ? cur : VideoEnhanceTiers.SR_SGSR;
        }
        return Math.max(VideoEnhanceTiers.SR_SGSR, VideoEnhanceTiers.clampSr(pref));
    }

    /** 记住的补帧目标档位（1..3）；未单独设置过时沿用当前已开启档位，默认 1 档。 */
    public static int preferredMemcTier() {
        int pref = readTier(HawkConfig.VIDEO_MEMC_PREF_TIER, HawkConfig.VIDEO_MEMC_TIER);
        if (pref <= VideoEnhanceTiers.MEMC_OFF) {
            int cur = memcTier();
            pref = cur > VideoEnhanceTiers.MEMC_OFF ? cur : VideoEnhanceTiers.MEMC_OVERSAMPLE;
        }
        return Math.max(VideoEnhanceTiers.MEMC_OVERSAMPLE, VideoEnhanceTiers.clampMemc(pref));
    }

    /** 设置页调整超分档位（1..3）；若当前超分处于开启状态则立即生效。 */
    public static void setPreferredSrTier(int tier) {
        int clamped = Math.max(VideoEnhanceTiers.SR_SGSR, VideoEnhanceTiers.clampSr(tier));
        Hawk.put(HawkConfig.VIDEO_SR_PREF_TIER, clamped);
        if (videoSrEnabled()) {
            setSrTier(clamped);
        }
    }

    /** 设置页调整补帧档位（1..3）；若当前补帧处于开启状态则立即生效。 */
    public static void setPreferredMemcTier(int tier) {
        int clamped = Math.max(VideoEnhanceTiers.MEMC_OVERSAMPLE, VideoEnhanceTiers.clampMemc(tier));
        Hawk.put(HawkConfig.VIDEO_MEMC_PREF_TIER, clamped);
        if (videoInterpEnabled()) {
            setMemcTier(clamped);
        }
    }

    /** 超分或补帧任意一项处于开启状态即视为「超分补帧」已开启。 */
    public static boolean videoEnhanceBoostEnabled() {
        return videoSrEnabled() || videoInterpEnabled();
    }

    /** 播放页合并开关：一键同时开启或关闭超分与补帧（开启时恢复设置页选定档位，关闭时不丢失偏好）。 */
    public static boolean toggleVideoEnhanceBoost() {
        boolean next = !videoEnhanceBoostEnabled();
        if (next) {
            int sr = preferredSrTier();
            int memc = preferredMemcTier();
            Hawk.put(HawkConfig.VIDEO_SR_TIER, sr);
            Hawk.put(HawkConfig.VIDEO_SR, sr > VideoEnhanceTiers.SR_OFF ? 1 : 0);
            Hawk.put(HawkConfig.VIDEO_MEMC_TIER, memc);
            Hawk.put(HawkConfig.VIDEO_INTERP, memc > VideoEnhanceTiers.MEMC_OFF ? 1 : 0);
        } else {
            Hawk.put(HawkConfig.VIDEO_SR_TIER, VideoEnhanceTiers.SR_OFF);
            Hawk.put(HawkConfig.VIDEO_SR, 0);
            Hawk.put(HawkConfig.VIDEO_MEMC_TIER, VideoEnhanceTiers.MEMC_OFF);
            Hawk.put(HawkConfig.VIDEO_INTERP, 0);
        }
        refreshActiveVideo();
        return next;
    }

    public static void setVideoSrEnabled(boolean enabled) {
        setSrTier(enabled ? preferredSrTier() : VideoEnhanceTiers.SR_OFF);
    }

    public static void setVideoInterpEnabled(boolean enabled) {
        setMemcTier(enabled ? preferredMemcTier() : VideoEnhanceTiers.MEMC_OFF);
    }

    public static void setSrTier(int tier) {
        int clamped = VideoEnhanceTiers.clampSr(tier);
        if (clamped > VideoEnhanceTiers.SR_OFF) {
            Hawk.put(HawkConfig.VIDEO_SR_PREF_TIER, clamped);
        }
        Hawk.put(HawkConfig.VIDEO_SR_TIER, clamped);
        Hawk.put(HawkConfig.VIDEO_SR, clamped > VideoEnhanceTiers.SR_OFF ? 1 : 0);
        refreshActiveVideo();
    }

    public static void setMemcTier(int tier) {
        int clamped = VideoEnhanceTiers.clampMemc(tier);
        if (clamped > VideoEnhanceTiers.MEMC_OFF) {
            Hawk.put(HawkConfig.VIDEO_MEMC_PREF_TIER, clamped);
        }
        Hawk.put(HawkConfig.VIDEO_MEMC_TIER, clamped);
        Hawk.put(HawkConfig.VIDEO_INTERP, clamped > VideoEnhanceTiers.MEMC_OFF ? 1 : 0);
        refreshActiveVideo();
    }

    public static void applyVideo(MyVideoView view) {
        if (view == null) return;
        activeVideo = new java.lang.ref.WeakReference<>(view);
        view.setVideoEnhanceTiers(videoMode(), srTier(), memcTier());
    }

    private static void refreshActiveVideo() {
        MyVideoView view = activeVideo.get();
        if (view != null) applyVideo(view);
    }

    public static void releaseVideo(MyVideoView view) {
        if (activeVideo.get() == view) activeVideo = new java.lang.ref.WeakReference<>(null);
    }

    /** HDR colour grading is disabled in prepared(); spatial/temporal switches remain independent. */
    public static boolean useEnhanceRenderView(VideoView view) {
        return videoEnhanceEnabled() || videoSrEnabled() || videoInterpEnabled();
    }

    /** 设置页「播放增强」入口用的一行摘要；只描述当前保存值，不代表运行时已生效。 */
    public static String summary() {
        return VideoEnhancePreset.forMode(videoMode()).name
                + " · 超分 " + VideoEnhanceTiers.srName(srTier())
                + " · 补帧 " + VideoEnhanceTiers.memcName(memcTier())
                + " · 音效 " + AudioEffectController.name(audioMode());
    }

    public static void toast(Context context, String text) {
        if (context != null) {
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
        }
    }
}
