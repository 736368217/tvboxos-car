import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.github.tvbox.osc.car.GestureAxis;
import com.github.tvbox.osc.car.PlaybackTouchPolicy;

import okhttp3.Dns;
import xyz.doikki.videoplayer.exo.SmartMediaDns;

/**
 * Host regression tests for r125/r126:
 * 1) Balanced car playback touch & gesture policy:
 *    - Horizontal seek deadzone (~81px) prevents shaky taps from dragging timeline.
 *    - Vertical volume deadzone (~49px) + 1.25x dominance + non-sticky early diagonal keeps
 *      right-hand vertical volume swipes responsive even when control bar is open.
 *    - Double-tap works whether control bar is open or closed, and pause-pill appear guard
 *      blocks residual double-tap bounce.
 *    - Button hit-slop (48px), anti-bounce debounce (280ms), SeekBar stray-tap guard.
 * 2) SmartMediaDns 10-minute Fake-IP DoH persistence + evictHostPreservingFakeIpFallback().
 * 3) GlEnhanceRenderView logFrameStats baseline sync fix.
 */
public final class PlaybackTouchPolicyHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        testBalancedGestureDeadzonesAndRightHandVolumeArc();
        testForgivingTapDoubleTapAndPausePillGuard();
        testButtonSlopDebounceAndSeekBarGuard();
        testSmartMediaDnsFakeIpStickyAndEvictPreserve();

        Path root = Paths.get(args.length > 0 ? args[0] : ".");
        testSourceWiring(root);

        if (failures.isEmpty()) {
            System.out.println("PlaybackTouchPolicyHostTest PASS (" + checks + " checks)");
        } else {
            for (String f : failures) System.out.println("FAIL: " + f);
            throw new AssertionError(failures.size() + " of " + checks + " checks failed");
        }
    }

    private static void testBalancedGestureDeadzonesAndRightHandVolumeArc() {
        final int W = 2880, H = 1620;
        int seekSlop = PlaybackTouchPolicy.seekSlopPx(W);
        int vertSlop = PlaybackTouchPolicy.verticalSlopPx(H);
        check(seekSlop >= 75 && seekSlop <= 90, "2880px horizontal seek deadzone balanced ~81px, got " + seekSlop);
        check(vertSlop >= 45 && vertSlop <= 56, "1620px vertical volume deadzone responsive ~49px, got " + vertSlop);

        // Shaky car taps slipping 20..70 px horizontally must NEVER lock X seek axis!
        check(PlaybackTouchPolicy.decideAxis(25, 5, W, H, true, false) == GestureAxis.NONE,
                "25px slip must stay NONE");
        check(PlaybackTouchPolicy.decideAxis(65, 10, W, H, true, false) == GestureAxis.NONE,
                "65px slip must stay NONE (never seek)");
        check(PlaybackTouchPolicy.decideAxis(-75, 10, W, H, true, false) == GestureAxis.NONE,
                "75px slip still under 81px seek deadzone");

        // Deliberate horizontal swipe >81px with >=1.4x dominance locks X.
        check(PlaybackTouchPolicy.decideAxis(120, 20, W, H, true, false) == GestureAxis.X,
                "deliberate 120px horizontal swipe locks X");
        check(PlaybackTouchPolicy.decideAxis(-140, 15, W, H, true, false) == GestureAxis.X,
                "deliberate -140px horizontal swipe locks X");

        // Right-hand vertical volume swipe MUST work cleanly, EVEN when bottom control bar is visible!
        check(PlaybackTouchPolicy.decideAxis(10, 65, W, H, true, false) == GestureAxis.Y,
                "65px vertical volume swipe locks Y immediately");
        check(PlaybackTouchPolicy.decideAxis(15, 70, W, H, true, true) == GestureAxis.Y,
                "vertical volume swipe MUST still work when control bar is visible (r126 fix)");
        check(PlaybackTouchPolicy.decideAxis(-35, 65, W, H, true, true) == GestureAxis.Y,
                "tilted right-hand vertical arc (dx=-35, dy=65) locks Y");

        // Early slightly-diagonal start (dx=55, dy=60) MUST stay NONE (not permanently IGNORE!)
        // so as the stroke continues vertically (dx=60, dy=110) it still catches Y!
        check(PlaybackTouchPolicy.decideAxis(55, 60, W, H, true, false) == GestureAxis.NONE,
                "early diagonal arc stays NONE instead of prematurely locking IGNORE");
        check(PlaybackTouchPolicy.decideAxis(60, 110, W, H, true, false) == GestureAxis.Y,
                "diagonal arc straightening vertically then catches Y");

        // Only a genuinely huge pure 45-deg diagonal (>=220px) abandons as IGNORE.
        check(PlaybackTouchPolicy.decideAxis(230, 225, W, H, true, false) == GestureAxis.IGNORE,
                "huge ambiguous 45-deg drag (>=220px) is ignored");

        // Deadzone subtraction starts smoothly at 0 without abrupt jump.
        check(PlaybackTouchPolicy.effectiveSeekDeltaPx(seekSlop, W) == 0f, "at exact seek deadzone effective delta is 0");
        check(Math.abs(PlaybackTouchPolicy.effectiveSeekDeltaPx(seekSlop + 100, W) - 100f) < 1f, "beyond deadzone subtracts slop");
        check(PlaybackTouchPolicy.effectiveVerticalDeltaPx(vertSlop, H) == 0f, "at exact vert deadzone effective delta is 0");

        // Minimum seek commit guard: borderline micro-slip does NOT commit seekTo!
        check(!PlaybackTouchPolicy.shouldCommitSeek(60_000, 60_800, seekSlop + 5f, W),
                "borderline 0.8s seek must not commit");
        check(PlaybackTouchPolicy.shouldCommitSeek(60_000, 66_000, seekSlop + 60f, W),
                "deliberate 6s seek commits");
    }

    private static void testForgivingTapDoubleTapAndPausePillGuard() {
        final int W = 2880;
        // Bumpy-road tap slipping 45px in 180ms or slow 550ms glancing tap MUST register!
        check(PlaybackTouchPolicy.isForgivingTap(45f, 180L, W), "45px slip in 180ms is a forgiving tap");
        check(PlaybackTouchPolicy.isForgivingTap(20f, 550L, W), "slow 550ms glancing tap registers");
        check(!PlaybackTouchPolicy.isForgivingTap(90f, 150L, W), "90px move is not a tap");
        check(!PlaybackTouchPolicy.isForgivingTap(10f, 800L, W), "800ms hold is not a tap");

        // Forgiving double-tap in moving car (two taps 95px apart, 220ms gap) succeeds!
        check(PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1480f, 850f, 1220L, W),
                "double tap 94px apart within 220ms succeeds");
        check(!PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1700f, 800f, 1200L, W),
                "taps 300px apart do not pair as double-tap");
        check(!PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1410f, 810f, 1500L, W),
                "taps 500ms apart do not pair as double-tap");

        // Pause pill appear guard: residual tap 129ms after pause blocked, 400ms allowed!
        check(!PlaybackTouchPolicy.isPausePillClickAllowed(10_000L, 10_129L),
                "residual tap 129ms after pause pill appears must be ignored");
        check(PlaybackTouchPolicy.isPausePillClickAllowed(10_000L, 10_400L),
                "deliberate tap 400ms after pause pill appears resumes playback");
    }

    private static void testButtonSlopDebounceAndSeekBarGuard() {
        check(PlaybackTouchPolicy.isInsideForgivingBounds(-35f, 50f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "35px outside left edge still inside forgiving bounds");
        check(PlaybackTouchPolicy.isInsideForgivingBounds(150f, 140f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "30px outside bottom-right still inside forgiving bounds");
        check(!PlaybackTouchPolicy.isInsideForgivingBounds(200f, 50f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "80px outside button rejected");

        // Anti-bounce 280ms debounce
        check(PlaybackTouchPolicy.isDebounceAllowed(0L, 1000L), "first click allowed");
        check(!PlaybackTouchPolicy.isDebounceAllowed(1000L, 1180L), "180ms bounce rejected");
        check(PlaybackTouchPolicy.isDebounceAllowed(1000L, 1300L), "300ms deliberate click allowed");

        // SeekBar anti-stray-tap guard:
        check(!PlaybackTouchPolicy.shouldAcceptSeekBarTouch(1800f, 1810f, 400f),
                "stray graze far from SeekBar thumb must be ignored");
        check(PlaybackTouchPolicy.shouldAcceptSeekBarTouch(450f, 452f, 400f),
                "touch within 96px of SeekBar thumb accepted immediately");
        check(PlaybackTouchPolicy.shouldAcceptSeekBarTouch(1800f, 1835f, 400f),
                "deliberate 35px drag on SeekBar track accepted");
    }

    private static void testSmartMediaDnsFakeIpStickyAndEvictPreserve() throws Exception {
        AtomicLong now = new AtomicLong(100_000L);
        AtomicInteger primaryCalls = new AtomicInteger(0);
        AtomicInteger dohCalls = new AtomicInteger(0);
        InetAddress fakeIp = InetAddress.getByName("198.18.0.196");
        InetAddress realIp = InetAddress.getByName("104.21.10.20");

        Dns primary = host -> {
            primaryCalls.incrementAndGet();
            return Collections.singletonList(fakeIp);
        };
        Dns doh = host -> {
            dohCalls.incrementAndGet();
            return Collections.singletonList(realIp);
        };

        SmartMediaDns dns = new SmartMediaDns(primary, doh, now::get);
        dns.reportFailure("akua.girigirilove.com", "198.18.0.196");
        check(dns.hasActiveFallback("akua.girigirilove.com"), "Fake-IP failure activates DoH fallback");

        now.addAndGet(5 * 60_000L);
        List<InetAddress> res5m = dns.lookup("akua.girigirilove.com");
        check(res5m.size() == 1 && "104.21.10.20".equals(res5m.get(0).getHostAddress()),
                "Fake-IP DoH fallback stays active at 5 minutes");
        check(primaryCalls.get() == 0, "must not query dead Fake-IP primary during 10-min cooldown");

        dns.evictHostPreservingFakeIpFallback("akua.girigirilove.com");
        check(dns.hasActiveFallback("akua.girigirilove.com"),
                "evictHostPreservingFakeIpFallback must preserve active Fake-IP DoH fallback");
        List<InetAddress> afterStallFlush = dns.lookup("akua.girigirilove.com");
        check(afterStallFlush.size() == 1 && "104.21.10.20".equals(afterStallFlush.get(0).getHostAddress()),
                "after stall recovery flush, still resolves real DoH IP instead of dead Fake-IP");
        check(primaryCalls.get() == 0, "stall recovery flush must never bounce back to dead Fake-IP");

        dns.reportSuccess("akua.girigirilove.com", "104.21.10.20");
        now.addAndGet(8 * 60_000L);
        check(dns.hasActiveFallback("akua.girigirilove.com"),
                "successful DoH connection refreshes Fake-IP fallback window");
    }

    private static void testSourceWiring(Path root) throws Exception {
        String base = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/BaseController.java"));
        check(base.contains("PlaybackTouchPolicy.decideAxis"), "BaseController must use PlaybackTouchPolicy.decideAxis");
        check(base.contains("PlaybackTouchPolicy.isForgivingTap"), "BaseController must use forgiving tap recovery");
        check(base.contains("PlaybackTouchPolicy.shouldCommitSeek"), "BaseController must guard swipe seek commits");
        check(base.contains("setOnDoubleTapListener(null)"), "BaseController must disable brittle stock double-tap");
        check(!base.contains("&& !isControlBarVisible()"),
                "BaseController.canHandleGesture must NOT block volume/seek gestures when control bar is open");
        check(!base.contains("if (!doubleTapAllowed || isControlBarVisible())"),
                "BaseController must NOT disable double-tap-to-pause when control bar is open");

        String vod = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/VodController.java"));
        check(vod.contains("installCarButtonTouch"), "VodController must install forgiving car button touch");
        check(vod.contains("requestDisallowInterceptTouchEvent(true)"),
                "VodController car button touch must guard against HorizontalScrollView stealing shaky taps");
        check(vod.contains("installDampedSeekBarTouch"), "VodController must install damped SeekBar touch");
        check(vod.contains("isPausePillClickAllowed"), "VodController must guard newly popped pause pill");

        String gl = read(root.resolve("player/src/main/java/xyz/doikki/videoplayer/render/GlEnhanceRenderView.java"));
        check(gl.contains("mStatsOutput = mOutputFrames;") && gl.contains("mStatsMixed = mMixedOutputs;"),
                "GlEnhanceRenderView logFrameStats must sync baselines when mStatsStartNs==0");
    }

    private static String read(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) failures.add(msg);
    }
}
