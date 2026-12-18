package com.github.tvbox.osc.car;

/**
 * 音量增益上限与换算，纯 Java，便于宿主机测试。
 *
 * <p>r76：用户实测「天天顶着 300% 上限」仍觉得视频比音乐轻，明确要求把上限改到
 * 500%，自己按 5% 档位调。所有 clamp / 手势 / PCM / 非 PCM 换算都必须引用这里的常量，
 * 不允许在链路里再写死 3f。自动电平对齐也不会因为用户手动调音量而让位。</p>
 */
public final class VolumeBoostMath {

    /** 应用内增益上限（倍数）：5.0 = 500%。 */
    public static final float MAX_GAIN = 5f;

    /** 非 PCM 路径用 LoudnessEnhancer：500% 对应约 +14 dB，量化到 25mB。 */
    public static final int MAX_BOOST_MB = 1400;
    /** 拖动时的量化步进，避免每个像素都重建效果链。 */
    private static final int QUANTUM_MB = 25;
    /** App gesture only. The B01 media knob controls a later stage, not this multiplier. */
    private static final float GESTURE_DETENT = 0.05f;

    private VolumeBoostMath() {
    }

    /** @param gain 0..5 应用内增益；@param factor 0..1 静音/闪避系数 */
    public static int millibel(float gain, float factor) {
        float effective = clamp(gain, 0f, MAX_GAIN) * clamp(factor, 0f, 1f);
        if (effective <= 1f) return 0;
        int raw = Math.round((effective - 1f) * (MAX_BOOST_MB / (MAX_GAIN - 1f)));
        return Math.round(raw / (float) QUANTUM_MB) * QUANTUM_MB;
    }

    /** 播放器自身能接受的部分（0..1）。 */
    public static float playerVolume(float gain) {
        return clamp(gain, 0f, 1f);
    }

    /** Focus/mute sit after PCM DSP in both modes. Original ignores saved nonzero app gain. */
    public static float outputVolume(float gain, float factor, boolean pcm, boolean enhanced) {
        if (gain <= 0f) return 0f; // A saved 0% is intentional mute; A/B must not unmute.
        float volume = pcm || !enhanced ? 1f : playerVolume(gain);
        return volume * clamp(factor, 0f, 1f);
    }

    /** Keep a saved r120 percentage until a deliberate move, then use the original 5% grid. */
    public static float gestureVolume(float start, float deltaY, int height) {
        float base = clampGain(start);
        float delta = deltaY / Math.max(1, height);
        if (Math.abs(delta) < GESTURE_DETENT / 2f) return base;
        return Math.round(clampGain(base + delta) / GESTURE_DETENT) * GESTURE_DETENT;
    }

    /** 全链路唯一的增益夹取入口。 */
    public static float clampGain(float value) {
        return clamp(value, 0f, MAX_GAIN);
    }

    public static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
