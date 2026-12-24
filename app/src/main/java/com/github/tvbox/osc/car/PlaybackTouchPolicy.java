package com.github.tvbox.osc.car;

/**
 * Car-grade damped ("钝化") playback touch & gesture policy for Leapmotor B01 (2880x1620).
 *
 * <p>Designed specifically for bumpy-road in-car touch operation where fingers shake 20-70 px
 * during taps or slightly clip neighboring controls:
 * <ul>
 *   <li>High gesture activation deadzones ({@code >= 104 px} horizontal seek / {@code >= 81 px}
 *       vertical volume on 2880x1620) and strict 1.6x axis dominance prevent shaky taps from
 *       accidentally dragging the timeline.</li>
 *   <li>Full-screen swipe gestures are suppressed while the bottom control bar is visible.</li>
 *   <li>Forgiving tap ({@code <= 72 px}, {@code <= 450 ms}) and double-tap ({@code <= 158 px},
 *       {@code <= 380 ms}) recognition ensures bumpy taps still open controls or toggle pause
 *       reliably instead of being swallowed.</li>
 *   <li>Playback buttons tolerate {@code 48 px} slip outside their visual edges with a {@code 350 ms}
 *       anti-bounce debounce, and SeekBar touch ignores accidental stray track taps far from the
 *       thumb unless the finger drags horizontally.</li>
 * </ul>
 */
public final class PlaybackTouchPolicy {

    /** Axis dominance multiplier: horizontal/vertical intent must be unmistakable. */
    public static final float AXIS_DOMINANCE = 1.6f;
    /** Maximum finger hold duration for a forgiving car tap (ms). */
    public static final long TAP_MAX_DURATION_MS = 450L;
    /** Maximum gap between two taps to trigger double-tap play/pause (ms). */
    public static final long DOUBLE_TAP_TIMEOUT_MS = 380L;
    /** Wait time before confirming a single tap when double-tap pause/play is active (ms). */
    public static final long SINGLE_TAP_CONFIRM_DELAY_MS = 280L;
    /** Extra distance beyond seek deadzone required before committing a swipe seek (px). */
    public static final float SEEK_COMMIT_EXTRA_PX = 24f;
    /** Minimum effective position delta required to commit a full-screen swipe seek (ms). */
    public static final int MIN_SEEK_COMMIT_DELTA_MS = 2_000;
    /** Extra forgiving touch margin around playback control bar buttons while pressed (px). */
    public static final int BUTTON_HIT_SLOP_PX = 48;
    /** Horizontal travel threshold inside a scrollable button row that cancels click for scrolling (px). */
    public static final float BUTTON_SCROLL_CANCEL_PX = 72f;
    /** Anti-bounce debounce interval for playback buttons (ms). */
    public static final long BUTTON_DEBOUNCE_MS = 350L;
    /** Touch proximity to SeekBar thumb that counts as an intentional grab (px). */
    public static final float SEEKBAR_THUMB_TOLERANCE_PX = 96f;
    /** Horizontal drag distance required on SeekBar track far from thumb before committing seek (px). */
    public static final float SEEKBAR_DRAG_COMMIT_PX = 36f;

    private PlaybackTouchPolicy() {
    }

    /** Horizontal seek deadzone (~104 px on 2880 px wide screen, ~1.2 cm). */
    public static int seekSlopPx(int viewWidth) {
        return Math.max(96, Math.round(Math.max(0, viewWidth) * 0.036f));
    }

    /** Vertical volume/brightness deadzone (~81 px on 1620 px tall screen, ~0.9 cm). */
    public static int verticalSlopPx(int viewHeight) {
        return Math.max(80, Math.round(Math.max(0, viewHeight) * 0.050f));
    }

    /** Forgiving tap radius (~72 px on 2880 px wide screen). */
    public static int tapTolerancePx(int viewWidth) {
        return Math.max(64, Math.round(Math.max(0, viewWidth) * 0.025f));
    }

    /** Forgiving distance between first and second tap of a double-tap (~158 px on 2880 px). */
    public static int doubleTapSlopPx(int viewWidth) {
        return Math.max(120, Math.round(Math.max(0, viewWidth) * 0.055f));
    }

    /**
     * Decides gesture axis from cumulative finger displacement relative to down point.
     * Returns {@link GestureAxis#NONE}, {@link GestureAxis#X}, {@link GestureAxis#Y}, or
     * {@link GestureAxis#IGNORE}.
     */
    public static int decideAxis(float deltaX, float deltaY, int viewWidth, int viewHeight,
                                 boolean canChangePosition, boolean controlsVisible) {
        if (controlsVisible) {
            return GestureAxis.IGNORE;
        }
        float absX = Math.abs(deltaX);
        float absY = Math.abs(deltaY);
        int seekSlop = seekSlopPx(viewWidth);
        int vertSlop = verticalSlopPx(viewHeight);
        if (absX < seekSlop && absY < vertSlop) {
            return GestureAxis.NONE;
        }
        if (absX >= seekSlop && absX > absY * AXIS_DOMINANCE) {
            return canChangePosition ? GestureAxis.X : GestureAxis.IGNORE;
        }
        if (absY >= vertSlop && absY > absX * AXIS_DOMINANCE) {
            return GestureAxis.Y;
        }
        return GestureAxis.IGNORE;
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

    /** Only commit a swipe seek if the finger clearly passed the deadzone and moved >= 2 s. */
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
