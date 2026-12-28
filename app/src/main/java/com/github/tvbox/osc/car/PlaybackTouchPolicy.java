package com.github.tvbox.osc.car;

/**
 * Balanced car-grade playback touch & gesture policy for Leapmotor B01 (2880x1620).
 *
 * <p>Balances anti-misoperation ("防轻点暂停误拖进度") against effortless vertical volume control
 * and reliable tap / double-tap operation during driving (calibrated from 2026-12-24..12-27
 * real-car touch telemetry):
 * <ul>
 *   <li>Asymmetric deadzones: horizontal seek {@code ~81 px} (4.5x Android touchSlop so shaky taps
 *       never seek), vertical volume/brightness {@code ~49 px} (responsive right-side volume).</li>
 *   <li>Never permanently locks {@code IGNORE} on an early diagonal arc: stays {@code NONE} until
 *       either axis clearly wins ({@code 1.40x} horizontal / {@code 1.25x} vertical) or the stroke
 *       reaches {@code 220 px} without a clear axis.</li>
 *   <li>Never blocks full-screen video-area swipes or double-tap-to-pause when the bottom control
 *       bar is visible (touches on the bar itself are already consumed by the bar).</li>
 *   <li>Forgiving tap ({@code <= 58 px}, {@code <= 650 ms}) and double-tap ({@code <= 158 px},
 *       {@code <= 350 ms}, {@code 230 ms} single-tap confirm) plus {@code 350 ms} pause-pill
 *       appear guard prevent residual double-tap fingers from immediately un-pausing.</li>
 * </ul>
 */
public final class PlaybackTouchPolicy {

    /** Horizontal seek requires clearer intent than vertical volume so shaky taps never seek. */
    public static final float HORIZONTAL_DOMINANCE = 1.40f;
    /** Right-hand vertical swipe on a wide car screen naturally arcs ~20-35 deg. */
    public static final float VERTICAL_DOMINANCE = 1.25f;
    /** Legacy alias kept for compatibility with diagnostics/tests. */
    public static final float AXIS_DOMINANCE = HORIZONTAL_DOMINANCE;
    /** Only give up as IGNORE if an ambiguous ~45 deg drag travels past this distance (px). */
    public static final float AMBIGUOUS_CANCEL_PX = 220f;
    /** Maximum finger hold duration for a forgiving car tap (ms). */
    public static final long TAP_MAX_DURATION_MS = 650L;
    /** Maximum gap between two taps to trigger double-tap play/pause (ms). */
    public static final long DOUBLE_TAP_TIMEOUT_MS = 350L;
    /** Wait time before confirming a single tap when double-tap pause/play is active (ms). */
    public static final long SINGLE_TAP_CONFIRM_DELAY_MS = 230L;
    /** Ignore accidental clicks on the newly popped center pause pill right after pausing (ms). */
    public static final long PAUSE_PILL_APPEAR_GUARD_MS = 350L;
    /** Extra distance beyond seek deadzone required before committing a swipe seek (px). */
    public static final float SEEK_COMMIT_EXTRA_PX = 16f;
    /** Minimum effective position delta required to commit a full-screen swipe seek (ms). */
    public static final int MIN_SEEK_COMMIT_DELTA_MS = 1_500;
    /** Extra forgiving touch margin around playback control bar buttons while pressed (px). */
    public static final int BUTTON_HIT_SLOP_PX = 48;
    /** Horizontal travel threshold inside a scrollable button row that cancels click for scrolling (px). */
    public static final float BUTTON_SCROLL_CANCEL_PX = 72f;
    /** Anti-bounce debounce interval for playback buttons (ms). */
    public static final long BUTTON_DEBOUNCE_MS = 280L;
    /** Touch proximity to SeekBar thumb that counts as an intentional grab (px). */
    public static final float SEEKBAR_THUMB_TOLERANCE_PX = 96f;
    /** Horizontal drag distance required on SeekBar track far from thumb before committing seek (px). */
    public static final float SEEKBAR_DRAG_COMMIT_PX = 28f;

    private PlaybackTouchPolicy() {
    }

    /** Horizontal seek deadzone (~81 px on 2880 px wide screen). */
    public static int seekSlopPx(int viewWidth) {
        return Math.max(72, Math.round(Math.max(0, viewWidth) * 0.028f));
    }

    /** Vertical volume/brightness deadzone (~49 px on 1620 px tall screen). */
    public static int verticalSlopPx(int viewHeight) {
        return Math.max(48, Math.round(Math.max(0, viewHeight) * 0.030f));
    }

    /** Forgiving tap radius (~58 px on 2880 px wide screen, safely below horizontal seek deadzone). */
    public static int tapTolerancePx(int viewWidth) {
        return Math.max(48, Math.round(Math.max(0, viewWidth) * 0.020f));
    }

    /** Forgiving distance between first and second tap of a double-tap (~158 px on 2880 px). */
    public static int doubleTapSlopPx(int viewWidth) {
        return Math.max(120, Math.round(Math.max(0, viewWidth) * 0.055f));
    }

    /**
     * Decides gesture axis from cumulative finger displacement relative to down point.
     *
     * <p>Note: {@code controlsVisible} no longer blocks video-area gestures (touches on the control
     * bar itself are consumed by the bar and never reach the video controller).</p>
     */
    public static int decideAxis(float deltaX, float deltaY, int viewWidth, int viewHeight,
                                 boolean canChangePosition, boolean controlsVisible) {
        float absX = Math.abs(deltaX);
        float absY = Math.abs(deltaY);
        int seekSlop = seekSlopPx(viewWidth);
        int vertSlop = verticalSlopPx(viewHeight);
        if (absX < seekSlop && absY < vertSlop) {
            return GestureAxis.NONE;
        }
        if (absY >= vertSlop && absY > absX * VERTICAL_DOMINANCE) {
            return GestureAxis.Y;
        }
        if (absX >= seekSlop && absX > absY * HORIZONTAL_DOMINANCE) {
            return canChangePosition ? GestureAxis.X : GestureAxis.IGNORE;
        }
        // Keep waiting while a right-hand vertical or horizontal arc straightens out;
        // only abandon as IGNORE if a truly ambiguous 45-deg drag exceeds AMBIGUOUS_CANCEL_PX.
        if (Math.max(absX, absY) >= AMBIGUOUS_CANCEL_PX) {
            return GestureAxis.IGNORE;
        }
        return GestureAxis.NONE;
    }

    /**
     * Subtracts the horizontal deadzone from {@code deltaX} so seeking starts smoothly from 0 s
     * instead of jumping abruptly the moment the finger crosses the deadzone.
     */
    public static float effectiveSeekDeltaPx(float deltaX, int viewWidth) {
        int slop = seekSlopPx(viewWidth);
        if (deltaX > slop) return deltaX - slop;
        if (deltaX < -slop) return deltaX + slop;
        return 0f;
    }

    /**
     * Subtracts the vertical deadzone from {@code deltaY} so volume/brightness starts smoothly
     * from the starting value without an initial jump.
     */
    public static float effectiveVerticalDeltaPx(float deltaY, int viewHeight) {
        int slop = verticalSlopPx(viewHeight);
        if (deltaY > slop) return deltaY - slop;
        if (deltaY < -slop) return deltaY + slop;
        return 0f;
    }

    /** Only commit a swipe seek if the finger clearly passed the deadzone and moved >= 1.5 s. */
    public static boolean shouldCommitSeek(int startPosMs, int targetPosMs, float deltaX, int viewWidth) {
        if (targetPosMs < 0) return false;
        if (Math.abs(deltaX) < seekSlopPx(viewWidth) + SEEK_COMMIT_EXTRA_PX) return false;
        return Math.abs(targetPosMs - startPosMs) >= MIN_SEEK_COMMIT_DELTA_MS;
    }

    /** Returns true if a released touch stayed within car tap tolerance and duration. */
    public static boolean isForgivingTap(float maxMoveDistPx, long durationMs, int viewWidth) {
        return durationMs >= 0L
                && durationMs <= TAP_MAX_DURATION_MS
                && maxMoveDistPx <= tapTolerancePx(viewWidth);
    }

    /** Returns true if two taps qualify as a car-forgiving double-tap. */
    public static boolean isDoubleTapPair(float x1, float y1, long upTime1Ms,
                                          float x2, float y2, long downTime2Ms, int viewWidth) {
        long dt = downTime2Ms - upTime1Ms;
        if (dt < 0L || dt > DOUBLE_TAP_TIMEOUT_MS) return false;
        double dist = Math.hypot(x2 - x1, y2 - y1);
        return dist <= doubleTapSlopPx(viewWidth);
    }

    /** Forgiving hit check allowing bumpy-road finger drift outside a button's visual rect. */
    public static boolean isInsideForgivingBounds(float x, float y, int width, int height, int extraPx) {
        int pad = Math.max(0, extraPx);
        return x >= -pad && x <= width + pad && y >= -pad && y <= height + pad;
    }

    /** Anti-bounce debounce guard for playback controls. */
    public static boolean isDebounceAllowed(long lastClickMs, long nowMs) {
        return lastClickMs <= 0L || (nowMs - lastClickMs) >= BUTTON_DEBOUNCE_MS;
    }

    /** Guard preventing a residual double-tap finger from immediately un-pausing the new pause pill. */
    public static boolean isPausePillClickAllowed(long pausedShownAtMs, long nowMs) {
        return pausedShownAtMs <= 0L || (nowMs - pausedShownAtMs) >= PAUSE_PILL_APPEAR_GUARD_MS;
    }

    /**
     * SeekBar anti-misoperation: accepts touch immediately if near the current thumb, or once the
     * user deliberately drags horizontally by {@link #SEEKBAR_DRAG_COMMIT_PX}. Stray grazing taps
     * on the SeekBar track far from the thumb are ignored.
     */
    public static boolean shouldAcceptSeekBarTouch(float downX, float currentX, float thumbCenterX) {
        if (Math.abs(downX - thumbCenterX) <= SEEKBAR_THUMB_TOLERANCE_PX) return true;
        return Math.abs(currentX - downX) >= SEEKBAR_DRAG_COMMIT_PX;
    }
}
