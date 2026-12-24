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
 * Host regression tests for r125:
 * 1) Car-grade damped ("钝化") playback touch & gesture policy (high deadzone, forgiving tap/double-tap,
 *    control-bar swipe suppression, SeekBar stray-tap rejection, button hit-slop & debounce).
 * 2) SmartMediaDns 10-minute Fake-IP DoH persistence + evictHostPreservingFakeIpFallback() for HLS recovery.
 * 3) GlEnhanceRenderView logFrameStats baseline sync fix (no 11,000+ fps spike after resume).
 */
public final class PlaybackTouchPolicyHostTest {

    private static int checks = 0;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        testDampedGestureDeadzones();
        testForgivingTapAndDoubleTap();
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

    private static void testDampedGestureDeadzones() {
        final int W = 2880, H = 1620;
        check(PlaybackTouchPolicy.seekSlopPx(W) >= 100, "2880px horizontal seek deadzone must be >=100px");
        check(PlaybackTouchPolicy.verticalSlopPx(H) >= 80, "1620px vertical deadzone must be >=80px");

        // Shaky car tap slipping 20..80 px horizontally must NEVER lock X seek axis!
        check(PlaybackTouchPolicy.decideAxis(25, 5, W, H, true, false) == GestureAxis.NONE,
                "25px slip must stay NONE");
        check(PlaybackTouchPolicy.decideAxis(65, 10, W, H, true, false) == GestureAxis.NONE,
                "65px slip must stay NONE (not seek!)");
        check(PlaybackTouchPolicy.decideAxis(-95, 10, W, H, true, false) == GestureAxis.NONE,
                "95px slip still under 104px seek deadzone");

        // Deliberate horizontal swipe >104px with >=1.6x dominance locks X.
        check(PlaybackTouchPolicy.decideAxis(140, 20, W, H, true, false) == GestureAxis.X,
                "deliberate 140px horizontal swipe locks X");
        check(PlaybackTouchPolicy.decideAxis(-160, 15, W, H, true, false) == GestureAxis.X,
                "deliberate -160px horizontal swipe locks X");

        // Sloppy diagonal (e.g. 130px X, 95px Y) ignored instead of accidental seek!
        check(PlaybackTouchPolicy.decideAxis(130, 95, W, H, true, false) == GestureAxis.IGNORE,
                "ambiguous diagonal swipe must be ignored");

        // Deliberate vertical swipe >81px locks Y.
        check(PlaybackTouchPolicy.decideAxis(15, 110, W, H, true, false) == GestureAxis.Y,
                "deliberate 110px vertical swipe locks Y");

        // When bottom control bar is visible, background swipe gestures are suppressed!
        check(PlaybackTouchPolicy.decideAxis(300, 0, W, H, true, true) == GestureAxis.IGNORE,
                "controls visible must suppress horizontal seek swipe");
        check(PlaybackTouchPolicy.decideAxis(0, 250, W, H, true, true) == GestureAxis.IGNORE,
                "controls visible must suppress vertical volume swipe");

        // Deadzone subtraction starts smoothly at 0 without abrupt jump.
        check(PlaybackTouchPolicy.effectiveSeekDeltaPx(104, W) == 0f, "at exact deadzone effective delta is 0");
        check(Math.abs(PlaybackTouchPolicy.effectiveSeekDeltaPx(204, W) - 100f) < 1f, "beyond deadzone subtracts slop");
        check(Math.abs(PlaybackTouchPolicy.effectiveSeekDeltaPx(-204, W) + 100f) < 1f, "negative swipe subtracts slop");

        // Minimum seek commit guard: borderline micro-slip does NOT commit seekTo!
        check(!PlaybackTouchPolicy.shouldCommitSeek(60_000, 61_000, 110f, W),
                "borderline 1s / 110px seek must not commit");
        check(PlaybackTouchPolicy.shouldCommitSeek(60_000, 68_000, 160f, W),
                "deliberate 8s / 160px seek commits");
    }

    private static void testForgivingTapAndDoubleTap() {
        final int W = 2880;
        // Bumpy-road tap slipping 45px in 180ms MUST still register as a tap!
        check(PlaybackTouchPolicy.isForgivingTap(45f, 180L, W), "45px slip in 180ms is a forgiving tap");
        check(PlaybackTouchPolicy.isForgivingTap(70f, 350L, W), "70px slip in 350ms is a forgiving tap");
        // Long hold or huge drag is NOT a tap.
        check(!PlaybackTouchPolicy.isForgivingTap(120f, 150L, W), "120px move is not a tap");
        check(!PlaybackTouchPolicy.isForgivingTap(10f, 600L, W), "600ms hold is not a tap");

        // Forgiving double-tap in moving car (two taps 95px apart, 260ms gap) succeeds!
        check(PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1480f, 850f, 1260L, W),
                "double tap 94px apart within 260ms succeeds");
        check(!PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1700f, 800f, 1200L, W),
                "taps 300px apart do not pair as double-tap");
        check(!PlaybackTouchPolicy.isDoubleTapPair(1400f, 800f, 1000L, 1410f, 810f, 1500L, W),
                "taps 500ms apart do not pair as double-tap");
    }

    private static void testButtonSlopDebounceAndSeekBarGuard() {
        // Button forgiving hit slop: 35px outside 120x110 button still counts as inside!
        check(PlaybackTouchPolicy.isInsideForgivingBounds(-35f, 50f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "35px outside left edge still inside forgiving bounds");
        check(PlaybackTouchPolicy.isInsideForgivingBounds(150f, 140f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "30px outside bottom-right still inside forgiving bounds");
        check(!PlaybackTouchPolicy.isInsideForgivingBounds(200f, 50f, 120, 110, PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX),
                "80px outside button rejected");

        // Anti-bounce 350ms debounce
        check(PlaybackTouchPolicy.isDebounceAllowed(0L, 1000L), "first click allowed");
        check(!PlaybackTouchPolicy.isDebounceAllowed(1000L, 1200L), "200ms bounce rejected");
        check(PlaybackTouchPolicy.isDebounceAllowed(1000L, 1360L), "360ms deliberate click allowed");

        // SeekBar anti-stray-tap guard:
        // Stray graze at x=1800 when thumb is at x=400 with 10px move -> REJECTED!
        check(!PlaybackTouchPolicy.shouldAcceptSeekBarTouch(1800f, 1810f, 400f),
                "stray graze far from SeekBar thumb must be ignored");
        // Grabbing near thumb (x=450 when thumb=400) -> ACCEPTED immediately!
        check(PlaybackTouchPolicy.shouldAcceptSeekBarTouch(450f, 452f, 400f),
                "touch within 96px of SeekBar thumb accepted immediately");
        // Deliberate horizontal drag far from thumb (>=36px) -> ACCEPTED!
        check(PlaybackTouchPolicy.shouldAcceptSeekBarTouch(1800f, 1845f, 400f),
                "deliberate 45px drag on SeekBar track accepted");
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
        // Simulate dead Clash Fake-IP failure
        dns.reportFailure("akua.girigirilove.com", "198.18.0.196");
        check(dns.hasActiveFallback("akua.girigirilove.com"), "Fake-IP failure activates DoH fallback");

        // 5 minutes later (past old 60s timeout!) -> must STILL route via DoH, not hit 198.18.0.196!
        now.addAndGet(5 * 60_000L);
        List<InetAddress> res5m = dns.lookup("akua.girigirilove.com");
        check(res5m.size() == 1 && "104.21.10.20".equals(res5m.get(0).getHostAddress()),
                "Fake-IP DoH fallback stays active at 5 minutes");
        check(primaryCalls.get() == 0, "must not query dead Fake-IP primary during 10-min cooldown");

        // Automatic HLS stall recovery calls evictHostPreservingFakeIpFallback() -> must NOT wipe DoH fallback!
        dns.evictHostPreservingFakeIpFallback("akua.girigirilove.com");
        check(dns.hasActiveFallback("akua.girigirilove.com"),
                "evictHostPreservingFakeIpFallback must preserve active Fake-IP DoH fallback");
        List<InetAddress> afterStallFlush = dns.lookup("akua.girigirilove.com");
        check(afterStallFlush.size() == 1 && "104.21.10.20".equals(afterStallFlush.get(0).getHostAddress()),
                "after stall recovery flush, still resolves real DoH IP instead of dead Fake-IP");
        check(primaryCalls.get() == 0, "stall recovery flush must never bounce back to dead Fake-IP");

        // Successful DoH connect slides the 10-minute window forward!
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

        String vod = read(root.resolve("app/src/main/java/com/github/tvbox/osc/player/controller/VodController.java"));
        check(vod.contains("installCarButtonTouch"), "VodController must install forgiving car button touch");
        check(vod.contains("requestDisallowInterceptTouchEvent(true)"),
                "VodController car button touch must guard against HorizontalScrollView stealing shaky taps");
        check(vod.contains("installDampedSeekBarTouch"), "VodController must install damped SeekBar touch");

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
