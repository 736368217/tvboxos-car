package xyz.doikki.videoplayer.render;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import android.view.View;

import androidx.annotation.NonNull;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.egl.EGLSurface;
import javax.microedition.khronos.opengles.GL10;

import xyz.doikki.videoplayer.player.AbstractPlayer;

/** OES colour pass -> two source-sized RGBA8 FBOs -> temporal/SGSR1 output pass. */
@SuppressLint("ViewConstructor")
public class GlEnhanceRenderView extends GLSurfaceView implements IRenderView, GLSurfaceView.Renderer,
        SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "GlEnhance";
    private static final boolean DEBUG_GPU_TIMING = Log.isLoggable(TAG, Log.VERBOSE);
    private static final long OUTPUT_INTERVAL_NS = 16_666_667L;
    private static final long RELEASE_RETRY_DELAY_MS = 50L;
    private static final long BIND_TIMEOUT_MS = 5_000L;
    /** 独立帧到达回调线程：避免 24–60 fps onFrameAvailable 唤醒主线程。 */
    private static volatile Handler sFrameCallbackHandler;

    private static Handler frameCallbackHandler() {
        Handler h = sFrameCallbackHandler;
        if (h == null) {
            synchronized (GlEnhanceRenderView.class) {
                h = sFrameCallbackHandler;
                if (h == null) {
                    HandlerThread thread = new HandlerThread("gl-enhance-frame");
                    thread.setDaemon(true);
                    thread.start();
                    h = new Handler(thread.getLooper());
                    sFrameCallbackHandler = h;
                }
            }
        }
        return h;
    }
    private final MeasureHelper mMeasureHelper = new MeasureHelper();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final AtomicBoolean mFrameAvailable = new AtomicBoolean();
    private final AtomicLong mSourceFrameArrivals = new AtomicLong();
    private final AtomicLong mMissedFrameArrivals = new AtomicLong();
    private final AtomicBoolean mResetHistory = new AtomicBoolean();
    private final FloatBuffer mPositions = buffer(-1,-1, 1,-1, -1,1, 1,1);
    private final FloatBuffer mCoordinates = buffer(0,0, 1,0, 0,1, 1,1);
    private final float[] mTextureMatrix = new float[16];
    private static final int RING = 4;
    private final int[] mFbos = new int[RING];
    private final int[] mFrameTextures = new int[RING];
    private int mRingHead = -1;
    private int mValidFrames;
    private int mSynthFbo, mSynthTexture;
    private int mMemcProgram;
    private int mMemcPos, mMemcTex, mMemcF0, mMemcF1, mMemcF2, mMemcF3, mMemcAlpha, mMemcTier, mMemcTexel;
    private final VideoPostProcessPolicy mTiming = new VideoPostProcessPolicy();
    private final Object mProducerLock = new Object();
    private final ArrayList<ProducerSurface> mProducers = new ArrayList<>();
    private Surface mBoundSurface;
    private AbstractPlayer mBoundPlayer;

    private volatile AbstractPlayer mMediaPlayer;
    private volatile Surface mPlayerSurface;
    private volatile SurfaceTexture mSurfaceTexture;
    private boolean mProducerDetached;
    private volatile long mAttachGeneration;
    private volatile boolean mBindingEnabled, mSurfaceCreationFailed;
    private Runnable mOnBound, mOnFailure, mBindTimeout;
    private volatile VideoEnhanceConfig mConfiguration;
    private VideoEnhanceConfig mDrawConfiguration;
    private volatile boolean mPlaybackActive;
    private volatile boolean mReleaseRequested;
    private boolean mReleaseRetryScheduled;
    private volatile boolean mReleased;
    private volatile boolean mAttached;
    private volatile boolean mWindowVisible = true;
    private volatile boolean mViewPaused;
    private volatile int mVideoWidth, mVideoHeight;
    private volatile long mFrameArrivalNs;
    private boolean mContinuous;
    private volatile boolean mPostProcessSupported;
    private boolean mHasFrame;
    private boolean mHasPrevious;
    private boolean mFboHasFrame;
    private int mColourProgram, mOutputProgram, mOesTexture;
    private int mFboWidth, mFboHeight, mFailedWidth, mFailedHeight;
    private int mCurrentIndex, mPreviousIndex;
    private int mViewportWidth, mViewportHeight;
    private int cPosition, cCoordinate, cMatrix, cSat, cCon, cBri, cRgb, cUvBounds, cDeband, cDither;
    private final float[] mDebandBounds = new float[4];
    private final float[] mDebandParams = new float[4];
    private VideoShaders.RenderTargetCaps mTargetCaps =
            new VideoShaders.RenderTargetCaps(VideoShaders.FBO_RGBA8, VideoShaders.FBO_RGBA8);
    private int mEglContextVersion = 2;
    private int oPosition, oCoordinate, oViewport, oParams;
    private long mSourceFrames, mOutputFrames, mMixedOutputs;
    private volatile float mSourceFps, mOutputFps;
    private volatile boolean mRuntimeSrActive, mRuntimeInterpolationActive, mRuntimeColourActive;
    private volatile long mLastBlendNs;
    private volatile String mPostProcessFailure = "";
    private long mLastOutputNs, mStatsStartNs, mStatsSource, mStatsOutput, mStatsMixed, mStatsMissed;
    private long mStatsDrawTotalNs, mStatsDrawMaxNs, mStatsDrawCount;
    private boolean mLoggedSr, mLastSrActive;
    private int mDrawErrors;
    /** 新档位管线（4 帧 ring + 新 shader）是否可用；按需懒编译，不可用时自动走回原 2 帧基线管线。 */
    private boolean mTierPipelineOk;
    private boolean mTierShadersAttempted;
    /** 方案 v2.0 原版多 Pass 程序与中间目标（按需懒编译）及缓存的 attribute/uniform 句柄。 */
    private int mCubicProgram, mFlowEstProgram, mFlowWarpProgram, mEasuProgram, mRcasProgram;
    private int mCubicPos, mCubicTex, mCubicAlpha, mCubicB;
    private int mFlowEstPos, mFlowEstTex, mFlowEstInvSize;
    private int mFlowWarpPos, mFlowWarpTex, mFlowWarpInvSize, mFlowWarpAlpha;
    private int mEasuPos, mEasuTex, mEasuSrcSize;
    private int mRcasPos, mRcasTex, mRcasInvDstSize, mRcasSharpness;
    private boolean mDocPipelineOk;
    private boolean mDocShadersAttempted;
    private int mFlowFbo, mFlowTexture;
    private int mDstFbo, mDstTexture, mDstW, mDstH;
    /** 超分 3 档：ACNet 多 Pass 模型 + 亮度/色度合成程序（按需懒编译）。 */
    private MpvHookPipeline mAnimePipeline;
    private int mAnimeCompositeProgram, mAnimeCompositeMemcProgram, mAnimeLumaProgram;
    private int mAnimeCompPos, mAnimeCompTex, mAnimeLumaPos, mAnimeLumaTex;
    private int mAnimeMemcPos, mAnimeMemcTex, mAnimeMemcPhase, mAnimeMemcMode;
    private boolean mAnimeShadersAttempted;
    /** 4 帧源帧序号与对应的 2x R16F 超分亮度环：ACNet 仅在 24fps 新源帧运行一次，60fps 补帧直接复用插值。 */
    private final long[] mRingFrameId = new long[RING];
    private final long[] mSrLumaFrameId = new long[RING];
    private final int[] mSrLumaFbos = new int[RING];
    private final int[] mSrLumaTextures = new int[RING];
    private int mSrLumaW, mSrLumaH;
    private long mRingFrameSeq;
    /** 缓存同一源帧的 ACNet 亮度重建结果（兜底路径用）。 */
    private int mAnimeCachedSrcTex, mAnimeCachedSrcW, mAnimeCachedSrcH, mAnimeCachedLumaTex;
    private long mAnimeCachedSourceFrame = -1L;
    /** 喂给 ACNet 的亮度平面（源分辨率）。 */
    private int mSrcLumaFbo, mSrcLumaTexture, mSrcLumaW, mSrcLumaH;
    private boolean mAnimeTried;
    /** 诊断：当前帧实际走的渲染路径与 GPU 耗时。 */
    private String mLastPath = "BASELINE";
    private boolean mLoggedPath;
    private String mLoggedPathName = "";
    private int mLoggedSrTier = -1, mLoggedMemcTier = -1;
    private int mTimedFrames;
    private volatile long mFrameGpuNs;

    /** 供 UI 显示：最近一帧的渲染路径（BASELINE / SGSR_BASELINE / FSR_EASU_RCAS / ANIME_CNN）。 */
    public String getRenderPath() { return mLastPath; }

    /** 超分目标尺寸文本（如 3840 X 2160）；未分配时返回 null，供左上角信息展示。 */
    public String getSrTargetSizeText() {
        return mDstFbo != 0 && mDstW > 0 && mDstH > 0 ? (mDstW + " X " + mDstH) : null;
    }

    public long getLastFrameGpuNanos() { return mFrameGpuNs; }
    public GlEnhanceRenderView(Context context, int mode) { this(context, mode, false, false); }
    public GlEnhanceRenderView(Context context, int mode, int srTier, int memcTier) {
        this(context, mode, srTier > VideoEnhanceTiers.SR_OFF, memcTier > VideoEnhanceTiers.MEMC_OFF);
        mConfiguration = new VideoEnhanceConfig(mode, srTier, memcTier);
    }
    public GlEnhanceRenderView(Context context, int mode, boolean sr, boolean interp) {
        super(context);
        mConfiguration = new VideoEnhanceConfig(mode, sr, interp);
        setEGLContextClientVersion(2);
        setEGLConfigChooser(8, 8, 8, 8, 0, 0);
        setPreserveEGLContextOnPause(true);
        setEGLContextFactory(new ProducerContextFactory());
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    /** GLSurfaceView stops its GLThread when reparented, even with preserve-on-pause.
     * Detach the consumer while the old context is still alive so MediaCodec keeps
     * the same BufferQueue and output Surface across preview/fullscreen transitions.
     */
    private final class ProducerContextFactory implements EGLContextFactory {
        private EGLConfig mConfig;

        @Override public EGLContext createContext(EGL10 egl, EGLDisplay display, EGLConfig config) {
            mConfig = config;
            EGLContext ctx3 = egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT,
                    new int[]{0x3098, 3, EGL10.EGL_NONE});
            if (ctx3 != null && ctx3 != EGL10.EGL_NO_CONTEXT) {
                mEglContextVersion = 3;
                return ctx3;
            }
            mEglContextVersion = 2;
            return egl.eglCreateContext(display, config, EGL10.EGL_NO_CONTEXT,
                    new int[]{0x3098, 2, EGL10.EGL_NONE});
        }

        @Override public void destroyContext(EGL10 egl, EGLDisplay display, EGLContext context) {
            // EglHelper unbinds its window before this callback. A 1x1 pbuffer lets
            // SurfaceTexture detach and GL deletion run on the owning context.
            EGLSurface pbuffer = egl.eglCreatePbufferSurface(display, mConfig,
                    new int[]{EGL10.EGL_WIDTH, 1, EGL10.EGL_HEIGHT, 1, EGL10.EGL_NONE});
            boolean current = pbuffer != null && pbuffer != EGL10.EGL_NO_SURFACE
                    && egl.eglMakeCurrent(display, pbuffer, pbuffer, context);
            try {
                synchronized (mProducerLock) {
                    if (current) {
                        if (mSurfaceTexture != null && !mReleased && !mReleaseRequested) {
                            try {
                                mSurfaceTexture.detachFromGLContext();
                                mProducerDetached = true;
                                mOesTexture = 0; // detach deletes the old OES name.
                                Log.i(TAG, "producer context detached; surface="
                                        + System.identityHashCode(mPlayerSurface));
                            } catch (RuntimeException error) {
                                Log.e(TAG, "PRODUCER_PRESERVE_FAILED texture detach", error);
                            }
                        }
                        releaseGlResources();
                    } else {
                        Log.e(TAG, "PRODUCER_PRESERVE_FAILED pbuffer current error=" + egl.eglGetError());
                        // Names belonged to this dying context, never delete them in its successor.
                        resetAllGlHandlesAfterContextLoss();
                    }
                }
            } finally {
                if (current) egl.eglMakeCurrent(display, EGL10.EGL_NO_SURFACE,
                        EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
                if (pbuffer != null && pbuffer != EGL10.EGL_NO_SURFACE) egl.eglDestroySurface(display, pbuffer);
                egl.eglDestroyContext(display, context);
            }
        }
    }

    @Override public void attachToPlayer(@NonNull AbstractPlayer player) {
        attachToPlayer(player, null, null);
    }

    /** A bounded, one-shot acknowledgement of the actual main-thread setSurface call. */
    public void attachToPlayer(@NonNull AbstractPlayer player, Runnable onBound, Runnable onFailure) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(() -> attachToPlayer(player, onBound, onFailure));
            return;
        }
        if (mReleased || mReleaseRequested) {
            if (onFailure != null) onFailure.run();
            return;
        }
        if (onBound == null && onFailure == null && mBindTimeout != null && mMediaPlayer == player) {
            bindSurfaceToPlayer();
            return;
        }
        cancelPendingAttach();
        mMediaPlayer = player;
        mBindingEnabled = true;
        mOnBound = onBound;
        mOnFailure = onFailure;
        final long generation = mAttachGeneration;
        if (onBound != null || onFailure != null) {
            mBindTimeout = () -> {
                Log.e(TAG, "player surface bind timed out");
                finishAttach(generation, false);
            };
            mMain.postDelayed(mBindTimeout, BIND_TIMEOUT_MS);
        }
        resetFrameHistory();
        if (mSurfaceCreationFailed) finishAttach(generation, false);
        else bindSurfaceToPlayer();
    }

    private AbstractPlayer mProducerResumePlayer;
    private long mProducerResumeAtMs;

    private void bindSurfaceToPlayer() {
        final AbstractPlayer player = mMediaPlayer;
        final Surface surface = mPlayerSurface;
        final long generation = mAttachGeneration;
        if (player == null || surface == null || !mBindingEnabled) return;
        mMain.post(() -> {
            Throwable failure = null;
            synchronized (mProducerLock) {
                if (mReleased || mReleaseRequested || !mBindingEnabled || generation != mAttachGeneration
                        || mMediaPlayer != player || mPlayerSurface != surface) return;
                if (mProducerResumePlayer == player) {
                    long remaining = mProducerResumeAtMs - android.os.SystemClock.uptimeMillis();
                    if (remaining > 0) { mMain.postDelayed(this::bindSurfaceToPlayer, remaining); return; }
                }
                try {
                    if (!surface.isValid()) throw new IllegalStateException("Invalid GL producer surface");
                    if (player instanceof xyz.doikki.videoplayer.ijk.IjkPlayer
                            && mBoundSurface != null && mBoundSurface != surface && player.isPlaying()) {
                        // Let MediaCodec stop dequeuing the old consumer before reconfiguration.
                        // This is an output handoff, never a decoder/source restart or a seek.
                        player.pause();
                        mProducerResumePlayer = player;
                        mProducerResumeAtMs = android.os.SystemClock.uptimeMillis() + 100L;
                        mMain.postDelayed(this::bindSurfaceToPlayer, 100L);
                        return;
                    }
                    // A new EGL window/context does not require a new decoder output.
                    if (mBoundSurface != surface || mBoundPlayer != player) player.setSurface(surface);
                    mBoundSurface = surface;
                    mBoundPlayer = player;
                    if (mProducerResumePlayer == player) {
                        mProducerResumePlayer = null;
                        if (mPlaybackActive && !mReleaseRequested && !mReleased) player.start();
                    }
                } catch (Throwable error) { failure = error; }
                if (failure == null) {
                    try { releaseRetiredProducers(); }
                    catch (Throwable error) { Log.e(TAG, "retired producer cleanup failed", error); }
                }
            }
            if (failure != null) {
                Log.e(TAG, "player.setSurface failed", failure);
                finishAttach(generation, false);
            } else {
                Log.i(TAG, "player surface bound (main thread)");
                finishAttach(generation, true);
            }
        });
    }

    private void finishAttach(long generation, boolean success) {
        if (generation != mAttachGeneration) return;
        Runnable callback = success ? mOnBound : mOnFailure;
        clearAttachCallbacks();
        if (!success) {
            mBindingEnabled = false;
            mAttachGeneration++;
        }
        if (callback != null) callback.run();
    }

    private void clearAttachCallbacks() {
        if (mBindTimeout != null) mMain.removeCallbacks(mBindTimeout);
        mOnBound = mOnFailure = mBindTimeout = null;
    }

    /** Invalidate queued binds without releasing a possibly decoder-owned producer. */
    public void cancelPendingAttach() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Cancel requires main thread");
        mAttachGeneration++;
        mBindingEnabled = false;
        clearAttachCallbacks();
    }

    /** Another renderer has successfully bound: release must never clear its new output. */
    public void relinquishPlayer() {
        cancelPendingAttach();
        mMediaPlayer = null;
        mProducerResumePlayer = null;
        mProducerResumeAtMs = 0;
        mPlaybackActive = false;
        synchronized (mProducerLock) { mBoundSurface = null; mBoundPlayer = null; }
        updateRenderMode();
    }

    /** Reset cached video dimensions when reusing the player for a new source/episode. */
    public void resetVideoSize() {
        mVideoWidth = 0;
        mVideoHeight = 0;
        mResetHistory.set(true);
    }

    @Override public void setVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        boolean sizeChanged = mVideoWidth != width || mVideoHeight != height;
        if (sizeChanged) {
            mResetHistory.set(true);
            if (mPostProcessFailure.startsWith("FBO ")) {
                mPostProcessFailure = "";
                mFailedWidth = mFailedHeight = 0;
            }
        }
        mVideoWidth = width;
        mVideoHeight = height;
        mMeasureHelper.setVideoSize(width, height);
        synchronized (mProducerLock) {
            SurfaceTexture texture = mSurfaceTexture;
            if (texture != null) {
                try { texture.setDefaultBufferSize(width, height); }
                catch (Throwable error) { Log.w(TAG, "setDefaultBufferSize failed", error); }
            }
        }
        requestLayout();
        requestRender();
        Log.i(TAG, "setVideoSize " + width + "x" + height);
    }

    @Override public void setVideoRotation(int degree) {
        mMeasureHelper.setVideoRotation(degree);
        setRotation(degree);
    }
    @Override public void setScaleType(int scaleType) {
        mMeasureHelper.setScreenScale(scaleType);
        requestLayout();
    }
    @Override public View getView() { return this; }
    @Override public Bitmap doScreenShot() { return null; }

    public void setPlaybackActive(boolean active) {
        if (mPlaybackActive == active) return;
        mPlaybackActive = active;
        resetFrameHistory();
        updateRenderMode();
        requestRender();
        Log.i(TAG, "playback active=" + active + " interp=" + mConfiguration.interpolation);
    }
    public void resetFrameHistory() { mResetHistory.set(true); }
    public void setVideoEnhanceMode(int mode) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> setVideoEnhanceMode(mode)); return; }
        setVideoEnhancements(mode, mConfiguration.superResolution, mConfiguration.interpolation);
    }
    public void setVideoSrEnabled(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> setVideoSrEnabled(enabled)); return; }
        setVideoEnhancements(mConfiguration.preset.id, enabled, mConfiguration.interpolation);
    }
    public void setVideoInterpEnabled(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(() -> setVideoInterpEnabled(enabled)); return; }
        setVideoEnhancements(mConfiguration.preset.id, mConfiguration.superResolution, enabled);
    }
    public void setVideoEnhancements(int mode, boolean sr, boolean interp) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(() -> setVideoEnhancements(mode, sr, interp));
            return;
        }
        VideoEnhanceConfig configuration = new VideoEnhanceConfig(mode, sr, interp);
        if (mReleased || configuration.sameAs(mConfiguration)) return;
        mConfiguration = configuration;
        updateRenderMode();
        requestRender();
        Log.i(TAG, "runtime_config requested " + configuration);
    }

    /** 档位版运行时切换：srTier / memcTier 都是 0..3。 */
    public void setVideoEnhanceTiers(int mode, int srTier, int memcTier) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(() -> setVideoEnhanceTiers(mode, srTier, memcTier));
            return;
        }
        VideoEnhanceConfig configuration = new VideoEnhanceConfig(mode, srTier, memcTier);
        if (mReleased || configuration.sameAs(mConfiguration)) return;
        mConfiguration = configuration;
        updateRenderMode();
        requestRender();
        Log.i(TAG, "runtime_tiers requested " + configuration);
    }
    private boolean isRuntimePostProcessAvailable() {
        return mPostProcessSupported && mPostProcessFailure.length() == 0;
    }
    private boolean shouldAnimate() {
        return mConfiguration.interpolation && isRuntimePostProcessAvailable() && mPlaybackActive && mAttached
                && mWindowVisible && !mViewPaused && !mReleased && !mReleaseRequested;
    }
    private void resetFpsStats() {
        mSourceFps = mOutputFps = 0f;
        mStatsStartNs = mLastOutputNs = 0;
        mStatsSource = mStatsOutput = mStatsMixed = mStatsMissed = 0;
        mStatsDrawTotalNs = mStatsDrawMaxNs = mStatsDrawCount = 0;
        mSourceFrameArrivals.set(0);
        mMissedFrameArrivals.set(0);
        mLastBlendNs = 0;
    }
    private void updateRenderMode() {
        if (Looper.myLooper() != Looper.getMainLooper()) { mMain.post(this::updateRenderMode); return; }
        boolean continuous = shouldAnimate();
        if (mContinuous != continuous) {
            mContinuous = continuous;
            setRenderMode(continuous ? RENDERMODE_CONTINUOUSLY : RENDERMODE_WHEN_DIRTY);
            Log.i(TAG, "renderMode=" + (continuous ? "CONTINUOUS_60HZ_MAX" : "WHEN_DIRTY"));
        }
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAttached = true;
        updateRenderMode();
    }
    @Override protected void onDetachedFromWindow() {
        mAttached = false;
        updateRenderMode();
        super.onDetachedFromWindow();
    }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        mWindowVisible = visibility == VISIBLE;
        if (mMain != null) updateRenderMode();
    }
    @Override public void onPause() {
        mViewPaused = true;
        resetFpsStats();
        updateRenderMode();
        super.onPause();
    }
    @Override public void onResume() {
        super.onResume();
        mViewPaused = false;
        resetFpsStats();
        resetFrameHistory();
        updateRenderMode();
    }
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int[] size = mMeasureHelper.doMeasure(widthSpec, heightSpec);
        setMeasuredDimension(size[0], size[1]);
    }

    /** Called before the engine's asynchronous release, while it can still detach its output. */
    public void detachFromPlayer() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(this::detachFromPlayer);
            return;
        }
        tryDetachFromPlayer();
    }

    /** Final teardown retains the producer if the decoder rejects the detach. */
    public boolean tryDetachFromPlayer() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Detach requires main thread");
        cancelPendingAttach();
        if (mReleased) return true;
        AbstractPlayer player = mMediaPlayer;
        if (player != null) {
            try {
                player.setSurface(null);
                Log.i(TAG, "player surface detached (main thread)");
            } catch (Throwable error) {
                Log.e(TAG, "player surface detach failed; retaining bound producer", error);
                return false;
            }
        }
        relinquishPlayer();
        return true;
    }

    @Override public void release() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMain.post(this::release);
            return;
        }
        if (mReleased) return;
        mReleaseRequested = true;
        mPlaybackActive = false;
        finishRelease();
    }
    private void finishRelease() {
        if (mReleased) return;
        updateRenderMode();
        if (!tryDetachFromPlayer()) {
            Log.e(TAG, "RELEASE_DEFERRED still-bound producer retained");
            scheduleReleaseRetry();
            return;
        }
        // mReleased is terminal only after the decoder no longer targets the producer.
        mReleased = true;
        synchronized (mProducerLock) { releaseProducerSurfaces(); }
        try { queueEvent(this::releaseGlResources); }
        catch (Throwable error) { Log.i(TAG, "GL context already stopped; context owns remaining texture deletion"); }
        Log.i(TAG, "release requested source=" + mSourceFrames + " outputs=" + mOutputFrames);
    }
    private void scheduleReleaseRetry() {
        if (mReleaseRetryScheduled) return;
        mReleaseRetryScheduled = true;
        mMain.postDelayed(() -> {
            mReleaseRetryScheduled = false;
            if (mReleaseRequested && !mReleased) finishRelease();
        }, RELEASE_RETRY_DELAY_MS);
    }
    public boolean isReleased() {
        return mReleased;
    }

    @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        try {
            synchronized (mProducerLock) {
                mSurfaceCreationFailed = false;
                createGlResources();
            }
        } catch (Throwable error) {
            mSurfaceCreationFailed = true;
            Log.e(TAG, "GL producer creation failed", error);
            final long generation = mAttachGeneration;
            mMain.post(() -> finishAttach(generation, false));
        }
    }
    private void createGlResources() {
        if (mReleased || mReleaseRequested) return;
        releaseGlResources();
        mDrawErrors = 0;
        mSourceFrames = mOutputFrames = mMixedOutputs = 0;
        mSourceFps = mOutputFps = 0f;
        mSourceFrameArrivals.set(0);
        mLastBlendNs = 0;
        mRuntimeSrActive = mRuntimeInterpolationActive = mRuntimeColourActive = false;
        mPostProcessFailure = "";
        mStatsStartNs = mLastOutputNs = 0;
        mStatsSource = mStatsOutput = mStatsMixed = 0;
        mFailedWidth = mFailedHeight = 0;
        mPostProcessSupported = false;
        mDrawConfiguration = null;
        mTargetCaps = VideoShaders.probeRenderTargetCaps();
        mColourProgram = VideoShaders.createProgram(VideoShaders.OES_VERTEX, VideoShaders.colourFragment(true));
        if (mColourProgram == 0) {
            mPostProcessFailure = "OES shader 编译或链接失败";
            throw new IllegalStateException("OES colour shader unavailable");
        }
        cPosition = GLES20.glGetAttribLocation(mColourProgram, "aPosition");
        cCoordinate = GLES20.glGetAttribLocation(mColourProgram, "aTexCoord");
        cMatrix = GLES20.glGetUniformLocation(mColourProgram, "uTexMatrix");
        cSat = GLES20.glGetUniformLocation(mColourProgram, "uSat");
        cCon = GLES20.glGetUniformLocation(mColourProgram, "uCon");
        cBri = GLES20.glGetUniformLocation(mColourProgram, "uBri");
        cRgb = GLES20.glGetUniformLocation(mColourProgram, "uRgb");
        cUvBounds = GLES20.glGetUniformLocation(mColourProgram, "uUvBounds");
        cDeband = GLES20.glGetUniformLocation(mColourProgram, "uDeband");
        cDither = GLES20.glGetUniformLocation(mColourProgram, "uDither");
        GLES20.glUseProgram(mColourProgram);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(mColourProgram, "uTexture"), 0);
        // 原 2 帧基线管线：首帧只编译基础色域 + 基线输出 2 个程序；2/3 档 shader 按需懒编译。
        mOutputProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoShaders.OUTPUT_FRAGMENT);
        if (mOutputProgram != 0) {
            oPosition = GLES20.glGetAttribLocation(mOutputProgram, "aPosition");
            oCoordinate = GLES20.glGetAttribLocation(mOutputProgram, "aTexCoord");
            oViewport = GLES20.glGetUniformLocation(mOutputProgram, "uViewportInfo");
            oParams = GLES20.glGetUniformLocation(mOutputProgram, "uParams");
            GLES20.glUseProgram(mOutputProgram);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mOutputProgram, "uCurrFrameTex"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mOutputProgram, "uPrevFrameTex"), 1);
        }
        mTierPipelineOk = false;
        mTierShadersAttempted = false;
        mDocPipelineOk = false;
        mDocShadersAttempted = false;
        mAnimeShadersAttempted = false;
        mAnimeTried = false;
        if (mAnimePipeline != null) {
            mAnimePipeline.release();
            mAnimePipeline = null;
        }
        mPostProcessSupported = mOutputProgram != 0;
        if (!mPostProcessSupported) {
            // 若基线输出失败，仍尝试高级管线兜底
            if (ensureTierShaders()) {
                mPostProcessSupported = true;
            } else {
                mPostProcessFailure = "输出 shader 编译或链接失败";
                Log.w(TAG, "POSTPROCESS_FALLBACK all shaders failed; direct OES colour only");
            }
        }
        createProducerSurface();
        Log.i(TAG, "GL ready eglVer=" + mEglContextVersion
                + " version=" + GLES20.glGetString(GLES20.GL_VERSION)
                + " renderer=" + GLES20.glGetString(GLES20.GL_RENDERER)
                + " targets=" + mTargetCaps.summary);
        logConfiguration();
        updateRenderMode();
    }

    /** 懒编译 2/3 档通用时域/超分程序（首次启用 Lv2/Lv3 时在 GL 线程编译一次）。 */
    private boolean ensureTierShaders() {
        if (mTierShadersAttempted) return mTierPipelineOk;
        mTierShadersAttempted = true;
        mMemcProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoTierShaders.MEMC_FRAGMENT);
        if (mMemcProgram != 0) {
            mMemcPos = GLES20.glGetAttribLocation(mMemcProgram, "aPosition");
            mMemcTex = GLES20.glGetAttribLocation(mMemcProgram, "aTexCoord");
            mMemcF0 = GLES20.glGetUniformLocation(mMemcProgram, "uF0");
            mMemcF1 = GLES20.glGetUniformLocation(mMemcProgram, "uF1");
            mMemcF2 = GLES20.glGetUniformLocation(mMemcProgram, "uF2");
            mMemcF3 = GLES20.glGetUniformLocation(mMemcProgram, "uF3");
            mMemcAlpha = GLES20.glGetUniformLocation(mMemcProgram, "uAlpha");
            mMemcTier = GLES20.glGetUniformLocation(mMemcProgram, "uTier");
            mMemcTexel = GLES20.glGetUniformLocation(mMemcProgram, "uTexel");
            GLES20.glUseProgram(mMemcProgram);
            GLES20.glUniform1i(mMemcF0, 0);
            GLES20.glUniform1i(mMemcF1, 1);
            GLES20.glUniform1i(mMemcF2, 2);
            GLES20.glUniform1i(mMemcF3, 3);
        }
        mTierPipelineOk = mMemcProgram != 0;
        if (!mTierPipelineOk) {
            Log.w(TAG, "TIER_PIPELINE_UNAVAILABLE new tier shaders failed; fallback to baseline program");
        }
        return mTierPipelineOk;
    }

    /** 懒编译方案 v2.0 多 Pass 程序（FSR EASU/RCAS、4 帧 Cubic、Safe-Flow），并缓存全部句柄。 */
    private boolean ensureDocShaders() {
        if (mDocShadersAttempted) return mDocPipelineOk;
        mDocShadersAttempted = true;
        mCubicProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoDocShaders.TEMPORAL_CUBIC);
        mFlowEstProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoDocShaders.SAFE_FLOW_ESTIMATE);
        mFlowWarpProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoDocShaders.SAFE_FLOW_WARP);
        mEasuProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoDocShaders.FSR_EASU);
        mRcasProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX, VideoDocShaders.FSR_RCAS);
        mDocPipelineOk = mCubicProgram != 0 && mFlowEstProgram != 0 && mFlowWarpProgram != 0
                && mEasuProgram != 0 && mRcasProgram != 0;
        if (mDocPipelineOk) {
            GLES20.glUseProgram(mCubicProgram);
            mCubicPos = GLES20.glGetAttribLocation(mCubicProgram, "aPosition");
            mCubicTex = GLES20.glGetAttribLocation(mCubicProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mCubicProgram, "uFrameMinus1"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mCubicProgram, "uFrame0"), 1);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mCubicProgram, "uFrame1"), 2);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mCubicProgram, "uFrame2"), 3);
            mCubicAlpha = GLES20.glGetUniformLocation(mCubicProgram, "uAlpha");
            mCubicB = GLES20.glGetUniformLocation(mCubicProgram, "uMitchellB");

            GLES20.glUseProgram(mFlowEstProgram);
            mFlowEstPos = GLES20.glGetAttribLocation(mFlowEstProgram, "aPosition");
            mFlowEstTex = GLES20.glGetAttribLocation(mFlowEstProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowEstProgram, "uPrevLuma480p"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowEstProgram, "uCurrLuma480p"), 1);
            mFlowEstInvSize = GLES20.glGetUniformLocation(mFlowEstProgram, "uInvSize480p");

            GLES20.glUseProgram(mFlowWarpProgram);
            mFlowWarpPos = GLES20.glGetAttribLocation(mFlowWarpProgram, "aPosition");
            mFlowWarpTex = GLES20.glGetAttribLocation(mFlowWarpProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowWarpProgram, "uFrameMinus1"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowWarpProgram, "uFrame0"), 1);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowWarpProgram, "uFrame1"), 2);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowWarpProgram, "uFrame2"), 3);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mFlowWarpProgram, "uFlowTex480p"), 4);
            mFlowWarpInvSize = GLES20.glGetUniformLocation(mFlowWarpProgram, "uFlowInvSize");
            mFlowWarpAlpha = GLES20.glGetUniformLocation(mFlowWarpProgram, "uAlpha");

            GLES20.glUseProgram(mEasuProgram);
            mEasuPos = GLES20.glGetAttribLocation(mEasuProgram, "aPosition");
            mEasuTex = GLES20.glGetAttribLocation(mEasuProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mEasuProgram, "uInputTex"), 0);
            mEasuSrcSize = GLES20.glGetUniformLocation(mEasuProgram, "uSrcSize");

            GLES20.glUseProgram(mRcasProgram);
            mRcasPos = GLES20.glGetAttribLocation(mRcasProgram, "aPosition");
            mRcasTex = GLES20.glGetAttribLocation(mRcasProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mRcasProgram, "uEasuTex"), 0);
            mRcasInvDstSize = GLES20.glGetUniformLocation(mRcasProgram, "uInvDstSize");
            mRcasSharpness = GLES20.glGetUniformLocation(mRcasProgram, "uSharpnessStop");
        }
        Log.i(TAG, "doc_pipeline cubic=" + mCubicProgram + " flowEst=" + mFlowEstProgram
                + " flowWarp=" + mFlowWarpProgram + " easu=" + mEasuProgram + " rcas=" + mRcasProgram
                + " ok=" + mDocPipelineOk);
        return mDocPipelineOk;
    }

    /** 懒编译超分 3 档 ACNet 亮度/色度合成程序，并缓存全部句柄。 */
    private boolean ensureAnimeShaders() {
        if (mAnimeShadersAttempted) return mAnimeCompositeProgram != 0 && mAnimeLumaProgram != 0;
        mAnimeShadersAttempted = true;
        mAnimeCompositeProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX,
                VideoDocShaders.ANIME_COMPOSITE);
        mAnimeCompositeMemcProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX,
                VideoDocShaders.ANIME_COMPOSITE_MEMC);
        mAnimeLumaProgram = VideoShaders.createProgram(VideoShaders.OUTPUT_VERTEX,
                VideoDocShaders.LUMA_PREFILTER);
        if (mAnimeCompositeProgram != 0) {
            GLES20.glUseProgram(mAnimeCompositeProgram);
            mAnimeCompPos = GLES20.glGetAttribLocation(mAnimeCompositeProgram, "aPosition");
            mAnimeCompTex = GLES20.glGetAttribLocation(mAnimeCompositeProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeProgram, "uLumaTex"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeProgram, "uSrcTex"), 1);
        }
        if (mAnimeCompositeMemcProgram != 0) {
            GLES20.glUseProgram(mAnimeCompositeMemcProgram);
            mAnimeMemcPos = GLES20.glGetAttribLocation(mAnimeCompositeMemcProgram, "aPosition");
            mAnimeMemcTex = GLES20.glGetAttribLocation(mAnimeCompositeMemcProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uLuma0"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uLuma1"), 1);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uLuma2"), 2);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uSrcTex"), 3);
            mAnimeMemcPhase = GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uPhase");
            mAnimeMemcMode = GLES20.glGetUniformLocation(mAnimeCompositeMemcProgram, "uMode");
        }
        if (mAnimeLumaProgram != 0) {
            GLES20.glUseProgram(mAnimeLumaProgram);
            mAnimeLumaPos = GLES20.glGetAttribLocation(mAnimeLumaProgram, "aPosition");
            mAnimeLumaTex = GLES20.glGetAttribLocation(mAnimeLumaProgram, "aTexCoord");
            GLES20.glUniform1i(GLES20.glGetUniformLocation(mAnimeLumaProgram, "uTexture"), 0);
        }
        return mAnimeCompositeProgram != 0 && mAnimeLumaProgram != 0;
    }
    @Override public void onSurfaceChanged(GL10 gl, int width, int height) {
        mViewportWidth = width;
        if (mPostProcessFailure.startsWith("FBO ")) {
            mPostProcessFailure = "";
            mFailedWidth = mFailedHeight = 0;
        }
        mViewportHeight = height;
        mLoggedSr = false;
        requestRender();
    }

    @Override public void onDrawFrame(GL10 gl) {
        // Pacing must not hold the producer lock needed by the main-thread lifecycle.
        if (shouldAnimate() && mLastOutputNs > 0) {
            long remaining = OUTPUT_INTERVAL_NS - (System.nanoTime() - mLastOutputNs);
            if (remaining > 0) LockSupport.parkNanos(remaining);
        }
        synchronized (mProducerLock) { drawFrame(); }
    }
    private void drawFrame() {
        if (mReleased || mColourProgram == 0) return;
        try {
            long now = System.nanoTime();
            VideoEnhanceConfig configuration = mConfiguration;
            boolean changed = !configuration.sameAs(mDrawConfiguration);
            boolean reset = mResetHistory.getAndSet(false) || changed;
            if (changed) {
                mDrawConfiguration = configuration;
                mLoggedSr = false;
                mFboHasFrame = false;
                mTimedFrames = 0;
                mLoggedPath = false;
                GLES20.glGetError(); // 清掉历史错误，避免误报
                if (mPostProcessSupported && (mPostProcessFailure.startsWith("FBO ") || "GL 绘制错误".equals(mPostProcessFailure))) {
                    mPostProcessFailure = "";
                    mFailedWidth = mFailedHeight = 0;
                    mDrawErrors = 0;
                }
                Log.i(TAG, "runtime_config applied (GL thread) " + configuration);
                logConfiguration(configuration);
            }
            if (reset) {
                mTiming.reset();
                mHasPrevious = false;
                Arrays.fill(mSrLumaFrameId, 0L);
            }
            SurfaceTexture texture = mSurfaceTexture;
            boolean fresh = texture != null && mFrameAvailable.getAndSet(false);
            if (fresh) {
                texture.updateTexImage();
                texture.getTransformMatrix(mTextureMatrix);
                mHasFrame = true;
                mSourceFrames++;
                long arrivalNs = mFrameArrivalNs;
                if (arrivalNs <= 0) arrivalNs = System.nanoTime();
                mTiming.onSourceFrame(texture.getTimestamp(), arrivalNs);
            }
            int width = mViewportWidth, height = mViewportHeight;
            if (width <= 0 || height <= 0) return;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0, 0, 0, 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (!mHasFrame) return;
            boolean postProcessRequested = configuration.superResolution || configuration.interpolation;
            boolean hasVideoSize = mVideoWidth > 0 && mVideoHeight > 0;
            boolean postProcess = isRuntimePostProcessAvailable() && postProcessRequested && hasVideoSize;
            mRuntimeColourActive = configuration.preset.id != VideoEnhancePreset.ORIGINAL;
            mRuntimeInterpolationActive = false;
            boolean srAppliedNow = false;
            boolean memcAppliedNow = false;
            String srReason = postProcess ? "pending"
                    : (!hasVideoSize && postProcessRequested ? "awaitingVideoSize" : "postProcessOff:" + mPostProcessFailure);
            int sw = 0, sh = 0;
            if (postProcess) {
                sw = mVideoWidth;
                sh = mVideoHeight;
                boolean resized = mFboWidth != sw || mFboHeight != sh;
                postProcess = ensureFrameBuffers(sw, sh);
                if (postProcess) {
                    if (fresh || resized) {
                        mRingHead = (mRingHead + 1) % RING;
                        drawColour(mFbos[mRingHead], sw, sh, configuration.preset);
                        mRingFrameId[mRingHead] = ++mRingFrameSeq;
                        mSrLumaFrameId[mRingHead] = 0L;
                        mValidFrames = Math.min(mValidFrames + 1, RING);
                        mFboHasFrame = true;
                        mHasPrevious = mValidFrames >= 2;
                    } else if (!mFboHasFrame) {
                        mRingHead = (mRingHead + 1) % RING;
                        drawColour(mFbos[mRingHead], sw, sh, configuration.preset);
                        mRingFrameId[mRingHead] = ++mRingFrameSeq;
                        mSrLumaFrameId[mRingHead] = 0L;
                        mValidFrames = 1;
                        mFboHasFrame = true;
                        mHasPrevious = false;
                    }
                    float alpha = mHasPrevious
                            ? mTiming.blendAlpha(System.nanoTime(), configuration.interpolation, shouldAnimate())
                            : 0;
                    boolean sr = VideoPostProcessPolicy.superResolutionActive(configuration.superResolution,
                            sw, sh, width, height);
                    boolean advanced = configuration.srTier > VideoEnhanceTiers.SR_SGSR
                            || configuration.memcTier > VideoEnhanceTiers.MEMC_OVERSAMPLE;
                    boolean tierPath = advanced && ensureTierShaders();
                    long gpuStart = 0L;
                    boolean timing = DEBUG_GPU_TIMING && mTimedFrames < 3;
                    if (timing) { GLES20.glFinish(); gpuStart = System.nanoTime(); }
                    mLastPath = "BASELINE";
                    if (tierPath) {
                        int memcTier = configuration.memcTier;
                        int srcTexture = mFrameTextures[mRingHead];
                        if (memcTier > VideoEnhanceTiers.MEMC_OFF && mValidFrames >= 2 && alpha > 0.002f) {
                            int memcOut = (memcTier >= VideoEnhanceTiers.MEMC_CUBIC)
                                    ? drawMemcDoc(sw, sh, memcTier, alpha)
                                    : drawMemc(sw, sh, memcTier, alpha);
                            if (memcOut != 0) srcTexture = memcOut;
                        }
                        int srTier = sr ? configuration.srTier : VideoEnhanceTiers.SR_OFF;
                        boolean memcApplied = srcTexture != mFrameTextures[mRingHead];
                        boolean docSr = srTier >= VideoEnhanceTiers.SR_FSR
                                && drawSrDoc(width, height, srTier, srcTexture, sw, sh,
                                        memcTier, memcApplied ? alpha : 0f);
                        if (!docSr) {
                            // SR 0/1 档一律沿用原 SGSR 输出 shader（与 r41 前同一段 GLSL）。
                            // MEMC 已经合成过时不再重复做时间混合，直接把合成结果当同一帧上屏。
                            int prevTex = memcApplied ? srcTexture
                                    : mFrameTextures[mHasPrevious ? (mRingHead - 1 + RING) % RING : mRingHead];
                            drawOutputBaseline(width, height, sr, memcApplied ? 0f : alpha,
                                    configuration.preset, srcTexture, prevTex);
                        }
                        srAppliedNow = sr && srTier > VideoEnhanceTiers.SR_OFF;
                        memcAppliedNow = memcTier > VideoEnhanceTiers.MEMC_OFF;
                        srReason = srAppliedNow ? "active:" + mLastPath : (sr ? "srPassSkipped" : "policyInactive");
                        String srName = (mLastPath.startsWith("SR") || mLastPath.contains("FSR") || mLastPath.contains("ANIME"))
                                ? mLastPath
                                : (sr ? "SR1_SGSR" : "SR0_OFF");
                        String memcName = memcTier == VideoEnhanceTiers.MEMC_OFF ? "MEMC0_OFF"
                                : memcTier == VideoEnhanceTiers.MEMC_OVERSAMPLE ? "MEMC1_OVERSAMPLE"
                                : memcTier == VideoEnhanceTiers.MEMC_CUBIC ? "MEMC2_CUBIC" : "MEMC3_SAFEFLOW";
                        mLastPath = srName + "+" + memcName;
                    } else {
                        // 1 档基线（或高级管线不可用）：原 2 帧 ping-pong + 原输出 shader，行为与 r41 前一致
                        int prev = (mRingHead - 1 + RING) % RING;
                        drawOutputBaseline(width, height, sr, alpha, configuration.preset,
                                mFrameTextures[mRingHead],
                                mFrameTextures[mHasPrevious ? prev : mRingHead]);
                        srAppliedNow = sr;
                        memcAppliedNow = configuration.interpolation;
                        srReason = srAppliedNow ? "active:SGSR_BASELINE" : "policyInactive";
                    }
                    applyRuntimeState(srAppliedNow, memcAppliedNow, postProcess, srReason,
                            width, height, sw, sh, configuration);
                    if (alpha > 0.001f) {
                        mLastBlendNs = System.nanoTime();
                        mMixedOutputs++;
                    }
                    if (!mLoggedPath || !mLastPath.equals(mLoggedPathName)
                            || mLoggedSrTier != configuration.srTier
                            || mLoggedMemcTier != configuration.memcTier) {
                        mLoggedPath = true;
                        mLoggedPathName = mLastPath;
                        mLoggedSrTier = configuration.srTier;
                        mLoggedMemcTier = configuration.memcTier;
                        Log.i(TAG, "path=" + mLastPath + " srTier=" + configuration.srTier
                                + " memcTier=" + configuration.memcTier + " srActive=" + sr
                                + " src=" + sw + "x" + sh + " dst=" + (mDstFbo != 0 ? mDstW + "x" + mDstH : "-")
                                + " flow=" + (mFlowFbo != 0) + " memcFrames=" + mValidFrames
                                + " viewport=" + width + "x" + height + " glErr=" + GLES20.glGetError());
                    }
                    if (timing) {
                        GLES20.glFinish();
                        mFrameGpuNs = System.nanoTime() - gpuStart;
                        mTimedFrames++;
                        Log.i(TAG, "gpu_frame path=" + mLastPath + " cost_ms="
                                + (mFrameGpuNs / 1000000f));
                    }
                }
            }
            if (!postProcess) drawColour(0, width, height, configuration.preset);
            long drawElapsedNs = System.nanoTime() - now;
            mStatsDrawTotalNs += drawElapsedNs;
            if (drawElapsedNs > mStatsDrawMaxNs) mStatsDrawMaxNs = drawElapsedNs;
            mStatsDrawCount++;
            mOutputFrames++;
            mLastOutputNs = now;
            if (mOutputFrames <= 3 || mOutputFrames % 100 == 0) {
                Log.i(TAG, "drawFrame #" + mOutputFrames + " preset=" + configuration.preset.id + ":" + configuration.preset.name
                        + " source=" + mSourceFrames + " fbo=" + postProcess + " sr=" + (postProcess && mLastSrActive)
                        + " interp=" + configuration.interpolation + " viewport=" + width + "x" + height);
            }
            logFrameStats(now);
        } catch (Throwable error) {
            if (mDrawErrors++ < 3) Log.e(TAG, "draw failed", error);
            if (mDrawErrors == 3) {
                mPostProcessSupported = false;
                mPostProcessFailure = "GL 绘制错误";
                releaseFrameBuffers();
                updateRenderMode();
                Log.w(TAG, "POSTPROCESS_FALLBACK repeated draw errors; direct OES colour only");
            }
        }
    }

    @Override public void onFrameAvailable(SurfaceTexture texture) {
        if (mReleased || texture != mSurfaceTexture) return;
        mFrameArrivalNs = System.nanoTime();
        mSourceFrameArrivals.incrementAndGet();
        if (mFrameAvailable.getAndSet(true)) {
            mMissedFrameArrivals.incrementAndGet();
        }
        requestRender();
    }

    private boolean ensureFrameBuffers(int width, int height) {
        if (mFboWidth == width && mFboHeight == height && mFbos[0] != 0) return true;
        if (mFailedWidth == width && mFailedHeight == height) return false;
        releaseFrameBuffers();
        int[] max = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, max, 0);
        if (width <= 0 || height <= 0 || width > max[0] || height > max[0]) {
            failFrameBuffers(width, height, "GL_MAX_TEXTURE_SIZE=" + max[0]);
            return false;
        }
        GLES20.glGenTextures(RING, mFrameTextures, 0);
        GLES20.glGenFramebuffers(RING, mFbos, 0);
        for (int i = 0; i < RING; i++) {
            if (!createTarget(mFrameTextures[i], mFbos[i], width, height)) {
                failFrameBuffers(width, height, "ring#" + i);
                return false;
            }
        }
        int[] synthTex = new int[1];
        int[] synthFbo = new int[1];
        GLES20.glGenTextures(1, synthTex, 0);
        GLES20.glGenFramebuffers(1, synthFbo, 0);
        mSynthTexture = synthTex[0];
        mSynthFbo = synthFbo[0];
        if (!createTarget(mSynthTexture, mSynthFbo, width, height)) {
            failFrameBuffers(width, height, "synth");
            return false;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        mFboWidth = width; mFboHeight = height;
        mRingHead = -1;
        mValidFrames = 0;
        mHasPrevious = false;
        mTiming.reset();
        int bpp = VideoShaders.RenderTargetCaps.bytesPerPixel(mTargetCaps.rgbaFormat);
        Log.i(TAG, "FBO ring allocated " + RING + "x " + width + "x" + height
                + " + synth fmt=" + VideoShaders.RenderTargetCaps.formatName(mTargetCaps.rgbaFormat)
                + " bytes=" + ((long) width * height * bpp * (RING + 1)));
        return true;
    }

    private boolean createTarget(int texture, int fbo, int width, int height) {
        return createTargetWithFormat(texture, fbo, width, height, mTargetCaps.rgbaFormat);
    }

    private boolean createLumaTarget(int texture, int fbo, int width, int height) {
        return createTargetWithFormat(texture, fbo, width, height, mTargetCaps.lumaFormat);
    }

    private boolean createTargetWithFormat(int texture, int fbo, int width, int height, int preferredFormat) {
        if (preferredFormat != VideoShaders.FBO_RGBA8) {
            if (VideoShaders.allocateColorTarget(texture, fbo, width, height, preferredFormat)) {
                return true;
            }
            if (preferredFormat == VideoShaders.FBO_GLES3_R16F && mTargetCaps.hasHalfFloatRgba()
                    && VideoShaders.allocateColorTarget(texture, fbo, width, height, mTargetCaps.rgbaFormat)) {
                return true;
            }
            Log.w(TAG, "FBO " + width + "x" + height + " "
                    + VideoShaders.RenderTargetCaps.formatName(preferredFormat) + " failed; retrying RGBA8");
        }
        return VideoShaders.allocateColorTarget(texture, fbo, width, height, VideoShaders.FBO_RGBA8);
    }
    private void failFrameBuffers(int width,int height,String reason) {
        releaseFrameBuffers();
        mFailedWidth=width; mFailedHeight=height;
        mPostProcessFailure = "FBO " + width + "x" + height + " " + reason;
        Log.w(TAG,"POSTPROCESS_FALLBACK " + mPostProcessFailure);
        updateRenderMode();
    }
    private void drawColour(int framebuffer,int width,int height,VideoEnhancePreset p) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,framebuffer);
        GLES20.glViewport(0,0,width,height);
        GLES20.glUseProgram(mColourProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,mOesTexture);
        GLES20.glUniformMatrix4fv(cMatrix,1,false,mTextureMatrix,0);
        GLES20.glUniform1f(cSat,p.saturation); GLES20.glUniform1f(cCon,p.contrast);
        GLES20.glUniform1f(cBri,p.brightness); GLES20.glUniform3f(cRgb,p.red,p.green,p.blue);
        VideoShaders.computeDebandUniforms(mTextureMatrix, mVideoWidth, mVideoHeight, mDebandBounds, mDebandParams);
        if (cUvBounds >= 0) {
            GLES20.glUniform4f(cUvBounds, mDebandBounds[0], mDebandBounds[1], mDebandBounds[2], mDebandBounds[3]);
        }
        if (cDeband >= 0) {
            GLES20.glUniform4f(cDeband, mDebandParams[0], mDebandParams[1], mDebandParams[2], mDebandParams[3]);
        }
        if (cDither >= 0) {
            GLES20.glUniform1f(cDither, framebuffer == 0 ? 1f : 0f);
        }
        drawQuad(cPosition,cCoordinate);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,0);
    }

    /** 4 帧时域合成到源分辨率纹理；返回给超分 Pass 采样的纹理。 */
    private int drawMemc(int width, int height, int tier, float alpha) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSynthFbo);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(mMemcProgram);
        int f2 = mRingHead;
        int f1 = (mRingHead - 1 + RING) % RING;
        int f0 = (mRingHead - 2 + RING) % RING;
        int f3 = f2; // 没有前瞻帧：用当前帧顶替 t+2
        bindFrameTexture(0, mFrameTextures[f0]);
        bindFrameTexture(1, mFrameTextures[f1]);
        bindFrameTexture(2, mFrameTextures[f2]);
        bindFrameTexture(3, mFrameTextures[f3]);
        GLES20.glUniform1f(mMemcAlpha, tier == VideoEnhanceTiers.MEMC_OVERSAMPLE
                ? alpha : (1f - 2f * alpha));
        GLES20.glUniform1i(mMemcTier, tier);
        GLES20.glUniform2f(mMemcTexel, 1f / width, 1f / height);
        drawQuad(mMemcPos, mMemcTex);
        unbindFrameTextures(4);
        return mSynthTexture;
    }

    /** 原始基线输出：2 帧混合 + 原 SGSR 输出 shader（1 档与回退路径）。 */
    private void drawOutputBaseline(int width, int height, boolean sr, float alpha,
                                    VideoEnhancePreset preset, int currTexture, int prevTexture) {
        if (mOutputProgram == 0) return;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(mOutputProgram);
        bindFrameTexture(0, currTexture);
        bindFrameTexture(1, prevTexture);
        GLES20.glUniform4f(oViewport, 1f / mFboWidth, 1f / mFboHeight, mFboWidth, mFboHeight);
        GLES20.glUniform3f(oParams, sr ? 1f : 0f, preset.sgsrSharpness, alpha);
        drawQuad(oPosition, oCoordinate);
        unbindFrameTextures(2);
    }

    private void bindFrameTexture(int unit, int texture) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
    }

    private void unbindFrameTextures(int count) {
        for (int i = 0; i < count; i++) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    }
    // 运行状态去抖：单帧抖动不该让 UI 显示「超分已关闭」
    private int mSrOffStreak;
    private boolean mSrReported;
    private int mLastSrcW, mLastSrcH;
    private int mSrHeartbeat;

    /**
     * 发布运行时状态。只有「配置关闭 / 后处理硬失败 / 连续 30 帧都没生效」才把 SR 标成关闭；
     * 单帧的窗口尺寸抖动、丢帧、FBO 重建都不会让左上角提示闪烁。
     */
    private void applyRuntimeState(boolean srApplied, boolean memcApplied, boolean postProcess,
                                   String reason, int viewportW, int viewportH,
                                   int srcW, int srcH, VideoEnhanceConfig configuration) {
        if (srApplied) {
            mSrOffStreak = 0;
            mRuntimeSrActive = true;
        } else if (configuration.srTier <= VideoEnhanceTiers.SR_OFF || !mPostProcessSupported) {
            mRuntimeSrActive = false;
        } else if (++mSrOffStreak >= 30) {
            mRuntimeSrActive = false;
        }
        mRuntimeInterpolationActive = memcApplied;
        mLastSrActive = srApplied;
        if (++mSrHeartbeat >= 600) {
            mSrHeartbeat = 0;
            Log.i(TAG, "sr_heartbeat srApplied=" + srApplied + " state=" + mRuntimeSrActive
                    + " path=" + mLastPath + " cfgSr=" + configuration.srTier
                    + " src=" + srcW + "x" + srcH + " viewport=" + viewportW + "x" + viewportH
                    + " failure=" + mPostProcessFailure);
        }
        if (srApplied != mSrReported) {
            mSrReported = srApplied;
            Log.i(TAG, "sr_state=" + (srApplied ? "ON" : "OFF") + " reason=" + reason
                    + " cfgSr=" + configuration.srTier + " cfgMemc=" + configuration.memcTier
                    + " postProcess=" + postProcess + " streak=" + mSrOffStreak
                    + " src=" + srcW + "x" + srcH + " viewport=" + viewportW + "x" + viewportH
                    + " failure=" + mPostProcessFailure);
        }
        if (srcW > 0 && (srcW != mLastSrcW || srcH != mLastSrcH)) {
            mLastSrcW = srcW;
            mLastSrcH = srcH;
            Log.i(TAG, "src_changed " + srcW + "x" + srcH + " viewport=" + viewportW + "x" + viewportH);
        }
    }

    private void drawQuad(int position,int coordinate) {
        mPositions.position(0); mCoordinates.position(0);
        GLES20.glEnableVertexAttribArray(position); GLES20.glEnableVertexAttribArray(coordinate);
        GLES20.glVertexAttribPointer(position,2,GLES20.GL_FLOAT,false,0,mPositions);
        GLES20.glVertexAttribPointer(coordinate,2,GLES20.GL_FLOAT,false,0,mCoordinates);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        GLES20.glDisableVertexAttribArray(position); GLES20.glDisableVertexAttribArray(coordinate);
    }
    // ------------------------------------------------------------------ 方案 v2.0 原版多 Pass

    private static final int FLOW_W = 480, FLOW_H = 270;

    private boolean ensureFlowTarget() {
        if (mFlowFbo != 0 && mFlowTexture != 0) return true;
        int[] t = new int[1], f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glGenFramebuffers(1, f, 0);
        mFlowTexture = t[0];
        mFlowFbo = f[0];
        boolean ok = createTarget(mFlowTexture, mFlowFbo, FLOW_W, FLOW_H);
        if (!ok) {
            if (mFlowFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mFlowFbo}, 0);
            if (mFlowTexture != 0) GLES20.glDeleteTextures(1, new int[]{mFlowTexture}, 0);
            mFlowFbo = 0;
            mFlowTexture = 0;
            return false;
        }
        int bpp = VideoShaders.RenderTargetCaps.bytesPerPixel(mTargetCaps.rgbaFormat);
        Log.i(TAG, "vram_alloc flow " + FLOW_W + "x" + FLOW_H
                + " fmt=" + VideoShaders.RenderTargetCaps.formatName(mTargetCaps.rgbaFormat)
                + " = " + ((long) FLOW_W * FLOW_H * bpp / 1048576f) + " MB");
        return true;
    }

    private boolean ensureDstTarget(int w, int h) {
        if (mDstFbo != 0 && mDstW == w && mDstH == h) return true;
        if (mDstFbo != 0 || mDstTexture != 0) {
            if (mDstFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mDstFbo}, 0);
            if (mDstTexture != 0) GLES20.glDeleteTextures(1, new int[]{mDstTexture}, 0);
            mDstFbo = 0;
            mDstTexture = 0;
            mDstW = 0;
            mDstH = 0;
        }
        int[] t = new int[1], f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glGenFramebuffers(1, f, 0);
        mDstTexture = t[0];
        mDstFbo = f[0];
        mDstW = w;
        mDstH = h;
        boolean ok = createTarget(mDstTexture, mDstFbo, w, h);
        if (!ok) {
            if (mDstFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mDstFbo}, 0);
            if (mDstTexture != 0) GLES20.glDeleteTextures(1, new int[]{mDstTexture}, 0);
            mDstFbo = 0;
            mDstTexture = 0;
            mDstW = 0;
            mDstH = 0;
            return false;
        }
        int bpp = VideoShaders.RenderTargetCaps.bytesPerPixel(mTargetCaps.rgbaFormat);
        Log.i(TAG, "vram_alloc sr_dst " + w + "x" + h
                + " fmt=" + VideoShaders.RenderTargetCaps.formatName(mTargetCaps.rgbaFormat)
                + " = " + ((long) w * h * bpp / 1048576f) + " MB");
        return true;
    }

    private void bindUniformTexture(int program, String name, int unit, int texture) {
        GLES20.glUseProgram(program);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), unit);
        bindFrameTexture(unit, texture);
    }

    /**
     * 文档 §4.1 / §4.2 的时域合成。返回 0 表示该档位不可用，调用方回退到基线纹理。
     * MEMC 2 档 = 4 帧 Catmull-Rom；3 档 = 480p 光流估计 + 三重防锁合成（内部再回退 cubic）。
     */
    private int drawMemcDoc(int width, int height, int tier, float alpha) {
        if (!ensureDocShaders() || mSynthFbo == 0) return 0;
        int f2 = mRingHead;
        int f1 = (mRingHead - 1 + RING) % RING;
        int f0 = (mRingHead - 2 + RING) % RING;
        // VideoPostProcessPolicy 的 alpha 是 0..0.5 的混合权重；文档要 0..1 的亚帧相位。
        float phase = Math.max(0f, Math.min(1f, 1f - 2f * alpha));
        if (tier == VideoEnhanceTiers.MEMC_CUBIC) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSynthFbo);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(mCubicProgram);
            bindFrameTexture(0, mFrameTextures[f0]);
            bindFrameTexture(1, mFrameTextures[f1]);
            bindFrameTexture(2, mFrameTextures[f2]);
            bindFrameTexture(3, mFrameTextures[f2]);
            GLES20.glUniform1f(mCubicAlpha, phase);
            GLES20.glUniform1f(mCubicB, 0f);
            drawQuad(mCubicPos, mCubicTex);
            unbindFrameTextures(4);
            return mSynthTexture;
        }
        if (tier != VideoEnhanceTiers.MEMC_SAFE_FLOW || !ensureFlowTarget()) return 0;
        // Pass 1: 480p 光流
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mFlowFbo);
        GLES20.glViewport(0, 0, FLOW_W, FLOW_H);
        GLES20.glUseProgram(mFlowEstProgram);
        bindFrameTexture(0, mFrameTextures[f1]);
        bindFrameTexture(1, mFrameTextures[f2]);
        GLES20.glUniform2f(mFlowEstInvSize, 1f / FLOW_W, 1f / FLOW_H);
        drawQuad(mFlowEstPos, mFlowEstTex);
        unbindFrameTextures(2);
        // Pass 2: 三重防伪影锁合成
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSynthFbo);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(mFlowWarpProgram);
        bindFrameTexture(0, mFrameTextures[f0]);
        bindFrameTexture(1, mFrameTextures[f1]);
        bindFrameTexture(2, mFrameTextures[f2]);
        bindFrameTexture(3, mFrameTextures[f2]);
        bindFrameTexture(4, mFlowTexture);
        GLES20.glUniform2f(mFlowWarpInvSize, 1f / FLOW_W, 1f / FLOW_H);
        GLES20.glUniform1f(mFlowWarpAlpha, phase);
        drawQuad(mFlowWarpPos, mFlowWarpTex);
        unbindFrameTextures(5);
        return mSynthTexture;
    }

    /** 超分目标分辨率：固定为片源的 2 倍（与 viewport 无关），避免窗口尺寸抖动导致每帧重建 FBO。 */
    private int srDstWidth(int srcW) {
        return Math.min(Math.max(srcW * 2, 2), 4096);
    }

    private int srDstHeight(int srcH) {
        return Math.min(Math.max(srcH * 2, 2), 4096);
    }

    /**
     * 超分 2/3 档的文档实现。
     * 2 档：§3.1 EASU Pass 写到「片源 2x」的中间 FBO，RCAS Pass 再缩放到屏幕。
     * 3 档：§3.2 加载 assets/shaders 下的 ACNet 模型（MpvHookShaderCompiler 转译），
     *       CNN 重建亮度后按亮度比例回填色度；模型不可用时回退 2 档并打日志。
     * 返回 false 表示不可用，调用方回退到基线输出。
     */
    private boolean drawSrDoc(int width, int height, int tier, int srcTexture, int srcW, int srcH,
                              int memcTier, float memcAlpha) {
        if (!ensureDocShaders()) return false;
        int dstW = srDstWidth(srcW);
        int dstH = srDstHeight(srcH);
        if (tier >= VideoEnhanceTiers.SR_ANIME
                && drawAnimeSr(width, height, srcTexture, srcW, srcH, dstW, dstH, memcTier, memcAlpha)) {
            mLastPath = "ANIME_CNN";
            return true;
        }
        if (!ensureDstTarget(dstW, dstH)) return false;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mDstFbo);
        GLES20.glViewport(0, 0, dstW, dstH);
        GLES20.glUseProgram(mEasuProgram);
        bindFrameTexture(0, srcTexture);
        GLES20.glUniform4f(mEasuSrcSize, 1f / srcW, 1f / srcH, srcW, srcH);
        drawQuad(mEasuPos, mEasuTex);
        unbindFrameTextures(1);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(mRcasProgram);
        bindFrameTexture(0, mDstTexture);
        GLES20.glUniform2f(mRcasInvDstSize, 1f / dstW, 1f / dstH);
        GLES20.glUniform1f(mRcasSharpness, 0.25f);
        drawQuad(mRcasPos, mRcasTex);
        unbindFrameTextures(1);
        mLastPath = "FSR_EASU_RCAS";
        return true;
    }

    /**
     * 超分 3 档：ACNet（MIT, ACNetGLSL v3.2）亮度重建 + Rec.709 YUV 合成。
     *
     * <p>对于 MEMC 0/1/2 档，ACNet 仅在 24fps 新源帧运行一次并写入 4 帧 R16F 亮度环；
     * 60fps 补帧阶段跳过全部 12 个 CNN Pass，直接用单 Pass 对超分亮度做时域插值并合成色度，
     * 把 Adreno 690 的 GPU 负载降低约 56%，恢复满帧流畅。</p>
     */
    private boolean drawAnimeSr(int width, int height, int srcTexture, int srcW, int srcH,
                                int dstW, int dstH, int memcTier, float memcAlpha) {
        if (!ensureAnimeShaders() || !ensureAnimePipeline()) return false;
        if (!ensureSrcLuma(srcW, srcH)) return false;

        boolean canUseLumaRing = mRingHead >= 0 && memcTier <= VideoEnhanceTiers.MEMC_CUBIC
                && ensureSrLumaRing(dstW, dstH);
        if (canUseLumaRing) {
            int f2 = mRingHead;
            if (mSrLumaFrameId[f2] != mRingFrameId[f2] || mRingFrameId[f2] == 0L) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSrcLumaFbo);
                GLES20.glViewport(0, 0, srcW, srcH);
                GLES20.glUseProgram(mAnimeLumaProgram);
                bindFrameTexture(0, mFrameTextures[f2]);
                drawQuad(mAnimeLumaPos, mAnimeLumaTex);
                unbindFrameTextures(1);
                int built = mAnimePipeline.drawTo(mSrcLumaTexture, srcW, srcH, dstW, dstH,
                        mSrLumaFbos[f2], mSrLumaTextures[f2]);
                if (built == 0) return false;
                mSrLumaFrameId[f2] = mRingFrameId[f2];
            }
            int f1 = (f2 - 1 + RING) % RING;
            int f0 = (f2 - 2 + RING) % RING;
            boolean f1Ready = mValidFrames >= 2 && mRingFrameId[f1] > 0L
                    && mSrLumaFrameId[f1] == mRingFrameId[f1];
            if (memcTier > VideoEnhanceTiers.MEMC_OFF && memcAlpha > 0.002f && f1Ready
                    && mAnimeCompositeMemcProgram != 0) {
                boolean f0Ready = mValidFrames >= 3 && mRingFrameId[f0] > 0L
                        && mSrLumaFrameId[f0] == mRingFrameId[f0];
                int f0Use = f0Ready ? f0 : f1;
                float phase = memcTier == VideoEnhanceTiers.MEMC_OVERSAMPLE
                        ? memcAlpha
                        : Math.max(0f, Math.min(1f, 1f - 2f * memcAlpha));
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
                GLES20.glViewport(0, 0, width, height);
                GLES20.glUseProgram(mAnimeCompositeMemcProgram);
                bindFrameTexture(0, mSrLumaTextures[f0Use]);
                bindFrameTexture(1, mSrLumaTextures[f1]);
                bindFrameTexture(2, mSrLumaTextures[f2]);
                bindFrameTexture(3, srcTexture);
                GLES20.glUniform1f(mAnimeMemcPhase, phase);
                GLES20.glUniform1i(mAnimeMemcMode, memcTier);
                drawQuad(mAnimeMemcPos, mAnimeMemcTex);
                unbindFrameTextures(4);
                return true;
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(mAnimeCompositeProgram);
            bindFrameTexture(0, mSrLumaTextures[f2]);
            bindFrameTexture(1, srcTexture);
            drawQuad(mAnimeCompPos, mAnimeCompTex);
            unbindFrameTextures(2);
            return true;
        }

        boolean isRawRingHead = mRingHead >= 0 && srcTexture == mFrameTextures[mRingHead];
        int lumaTex;
        if (isRawRingHead && mAnimeCachedLumaTex != 0
                && mAnimeCachedSrcTex == srcTexture
                && mAnimeCachedSourceFrame == mSourceFrames
                && mAnimeCachedSrcW == srcW && mAnimeCachedSrcH == srcH) {
            lumaTex = mAnimeCachedLumaTex;
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mSrcLumaFbo);
            GLES20.glViewport(0, 0, srcW, srcH);
            GLES20.glUseProgram(mAnimeLumaProgram);
            bindFrameTexture(0, srcTexture);
            drawQuad(mAnimeLumaPos, mAnimeLumaTex);
            unbindFrameTextures(1);
            lumaTex = mAnimePipeline.draw(mSrcLumaTexture, srcW, srcH, dstW, dstH);
            if (lumaTex == 0) {
                mAnimeCachedLumaTex = 0;
                return false;
            }
            if (isRawRingHead) {
                mAnimeCachedSrcTex = srcTexture;
                mAnimeCachedSrcW = srcW;
                mAnimeCachedSrcH = srcH;
                mAnimeCachedSourceFrame = mSourceFrames;
                mAnimeCachedLumaTex = lumaTex;
            } else {
                mAnimeCachedLumaTex = 0;
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, width, height);
        GLES20.glUseProgram(mAnimeCompositeProgram);
        bindFrameTexture(0, lumaTex);
        bindFrameTexture(1, srcTexture);
        drawQuad(mAnimeCompPos, mAnimeCompTex);
        unbindFrameTextures(2);
        return true;
    }

    /** 4 帧 2x R16F 超分亮度环：让 ACNet 只在 24fps 新源帧运行。 */
    private boolean ensureSrLumaRing(int w, int h) {
        if (mSrLumaFbos[0] != 0 && mSrLumaW == w && mSrLumaH == h) return true;
        releaseSrLumaRing();
        GLES20.glGenTextures(RING, mSrLumaTextures, 0);
        GLES20.glGenFramebuffers(RING, mSrLumaFbos, 0);
        for (int i = 0; i < RING; i++) {
            if (!createLumaTarget(mSrLumaTextures[i], mSrLumaFbos[i], w, h)) {
                releaseSrLumaRing();
                return false;
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        mSrLumaW = w;
        mSrLumaH = h;
        Arrays.fill(mSrLumaFrameId, 0L);
        int bpp = VideoShaders.RenderTargetCaps.bytesPerPixel(mTargetCaps.lumaFormat);
        Log.i(TAG, "vram_alloc sr_luma_ring " + RING + "x " + w + "x" + h
                + " fmt=" + VideoShaders.RenderTargetCaps.formatName(mTargetCaps.lumaFormat)
                + " = " + ((long) w * h * bpp * RING / 1048576f) + " MB");
        return true;
    }

    private void releaseSrLumaRing() {
        if (mSrLumaFbos[0] != 0 || mSrLumaTextures[0] != 0) {
            GLES20.glDeleteFramebuffers(RING, mSrLumaFbos, 0);
            GLES20.glDeleteTextures(RING, mSrLumaTextures, 0);
        }
        Arrays.fill(mSrLumaFbos, 0);
        Arrays.fill(mSrLumaTextures, 0);
        Arrays.fill(mSrLumaFrameId, 0L);
        mSrLumaW = mSrLumaH = 0;
    }

    /** 源分辨率的亮度平面，供 mpv LUMA hook 模型使用。 */
    private boolean ensureSrcLuma(int w, int h) {
        if (mSrcLumaFbo != 0 && mSrcLumaW == w && mSrcLumaH == h) return true;
        if (mSrcLumaFbo != 0 || mSrcLumaTexture != 0) {
            if (mSrcLumaFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mSrcLumaFbo}, 0);
            if (mSrcLumaTexture != 0) GLES20.glDeleteTextures(1, new int[]{mSrcLumaTexture}, 0);
            mSrcLumaFbo = 0;
            mSrcLumaTexture = 0;
            mSrcLumaW = 0;
            mSrcLumaH = 0;
        }
        int[] t = new int[1];
        int[] f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glGenFramebuffers(1, f, 0);
        mSrcLumaTexture = t[0];
        mSrcLumaFbo = f[0];
        mSrcLumaW = w;
        mSrcLumaH = h;
        boolean ok = createLumaTarget(mSrcLumaTexture, mSrcLumaFbo, w, h);
        if (!ok) {
            if (mSrcLumaFbo != 0) GLES20.glDeleteFramebuffers(1, new int[]{mSrcLumaFbo}, 0);
            if (mSrcLumaTexture != 0) GLES20.glDeleteTextures(1, new int[]{mSrcLumaTexture}, 0);
            mSrcLumaFbo = 0;
            mSrcLumaTexture = 0;
            mSrcLumaW = 0;
            mSrcLumaH = 0;
            return false;
        }
        int bpp = VideoShaders.RenderTargetCaps.bytesPerPixel(mTargetCaps.lumaFormat);
        Log.i(TAG, "vram_alloc src_luma " + w + "x" + h
                + " fmt=" + VideoShaders.RenderTargetCaps.formatName(mTargetCaps.lumaFormat)
                + " = " + ((long) w * h * bpp / 1048576f) + " MB");
        return true;
    }

    private boolean ensureAnimePipeline() {
        if (mAnimePipeline != null) return true;
        if (mAnimeTried) return false;
        mAnimeTried = true;
        if (getContext() == null) return false;
        mAnimePipeline = MpvHookPipeline.load(getContext(), "shaders/acnet_f8b4_hdn.glsl", mTargetCaps);
        if (mAnimePipeline == null) {
            Log.w(TAG, "ANIME_MODEL_UNAVAILABLE shaders/acnet_f8b4_hdn.glsl; SR tier 3 falls back to FSR");
        } else {
            Log.i(TAG, "ANIME_MODEL_READY passes=" + mAnimePipeline.passCount()
                    + " halfFloat=" + mAnimePipeline.isHalfFloatActive()
                    + " " + mAnimePipeline.targetCapsSummary());
        }
        return mAnimePipeline != null;
    }

    private void createProducerSurface() {
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        mOesTexture = textures[0];
        if (mSurfaceTexture != null && mProducerDetached) {
            // attachToGLContext creates the OES object; do not bind this name beforehand.
            mSurfaceTexture.attachToGLContext(mOesTexture);
            mProducerDetached = false;
            configureProducerTexture();
            mFrameAvailable.set(true);
            Log.i(TAG, "producer context attached; surface=" + System.identityHashCode(mPlayerSurface));
            bindSurfaceToPlayer();
            return;
        }
        configureProducerTexture();
        SurfaceTexture texture = new SurfaceTexture(mOesTexture);
        Surface surface = null;
        try {
            surface = new Surface(texture);
            texture.setOnFrameAvailableListener(this, frameCallbackHandler());
            if (mVideoWidth > 0 && mVideoHeight > 0) texture.setDefaultBufferSize(mVideoWidth, mVideoHeight);
        } catch (Throwable error) {
            if (surface != null) surface.release();
            texture.release();
            throw error;
        }
        if (mSurfaceTexture != null) Log.e(TAG, "PRODUCER_RECREATED context migration unavailable");
        mSurfaceTexture = texture;
        mPlayerSurface = surface;
        mProducerDetached = false;
        mFrameAvailable.set(false);
        mProducers.add(new ProducerSurface(texture, surface));
        bindSurfaceToPlayer();
    }
    private void configureProducerTexture() {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mOesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }
    private void logConfiguration() { logConfiguration(mConfiguration); }
    private void logConfiguration(VideoEnhanceConfig configuration) {
        VideoEnhancePreset p=configuration.preset;
        Log.i(TAG,"mode="+p.id+"("+p.name+") sat="+p.saturation+" con="+p.contrast+" bri="+p.brightness
                +" rgb="+p.red+","+p.green+","+p.blue+" sr="+configuration.superResolution+" sharp="+p.sgsrSharpness
                +" interp="+configuration.interpolation+" maxAlpha="+VideoPostProcessPolicy.MAX_BLEND_ALPHA);
    }
    private void logFrameStats(long now) {
        long sourceArrivals = mSourceFrameArrivals.get();
        long missedArrivals = mMissedFrameArrivals.get();
        if (mStatsStartNs == 0) {
            mStatsStartNs = now;
            mStatsSource = sourceArrivals;
            mStatsOutput = mOutputFrames;
            mStatsMixed = mMixedOutputs;
            mStatsMissed = missedArrivals;
            mStatsDrawTotalNs = 0;
            mStatsDrawMaxNs = 0;
            mStatsDrawCount = 0;
            return;
        }
        long elapsed = now - mStatsStartNs;
        if (elapsed < 2_000_000_000L) return;
        float seconds = elapsed / 1_000_000_000f;
        mSourceFps = Math.max(0f, (sourceArrivals - mStatsSource) / seconds);
        mOutputFps = Math.max(0f, (mOutputFrames - mStatsOutput) / seconds);
        float drawAvgMs = mStatsDrawCount > 0 ? (mStatsDrawTotalNs / (float) mStatsDrawCount) / 1_000_000f : 0f;
        float drawMaxMs = mStatsDrawMaxNs / 1_000_000f;
        Log.i(TAG, String.format(java.util.Locale.US,
                "frame_stats seconds=%.2f sourceFps=%.1f outputFps=%.1f blended=%d missed=%d drawAvgMs=%.2f drawMaxMs=%.2f path=%s intervalNs=%d active=%b",
                seconds, mSourceFps, mOutputFps, (mMixedOutputs - mStatsMixed), (missedArrivals - mStatsMissed),
                drawAvgMs, drawMaxMs, mLastPath, mTiming.frameIntervalNs(), mPlaybackActive));
        mStatsStartNs=now; mStatsSource=sourceArrivals; mStatsOutput=mOutputFrames; mStatsMixed=mMixedOutputs;
        mStatsMissed=missedArrivals; mStatsDrawTotalNs=0; mStatsDrawMaxNs=0; mStatsDrawCount=0;
    }
    public float getSourceFrameRate() { return mSourceFps; }
    public float getOutputFrameRate() { return mOutputFps; }
    public boolean isSuperResolutionActive() { return mRuntimeSrActive; }
    public boolean isInterpolationActive() {
        return mRuntimeInterpolationActive || (mLastBlendNs > 0 && System.nanoTime() - mLastBlendNs < 2_000_000_000L);
    }
    public boolean isColourActive() { return mRuntimeColourActive; }
    public boolean isPostProcessSupported() { return isRuntimePostProcessAvailable(); }
    public String getPostProcessFailure() { return mPostProcessFailure; }
    private void releaseFrameBuffers() {
        boolean allocated = mFbos[0] != 0 || mFrameTextures[0] != 0 || mSynthFbo != 0;
        GLES20.glDeleteFramebuffers(RING, mFbos, 0);
        GLES20.glDeleteTextures(RING, mFrameTextures, 0);
        for (int i = 0; i < RING; i++) { mFbos[i] = 0; mFrameTextures[i] = 0; }
        if (mSynthFbo != 0) { int[] f = {mSynthFbo}; GLES20.glDeleteFramebuffers(1, f, 0); mSynthFbo = 0; }
        if (mSynthTexture != 0) { int[] t = {mSynthTexture}; GLES20.glDeleteTextures(1, t, 0); mSynthTexture = 0; }
        if (mFlowFbo != 0) { int[] f = {mFlowFbo}; GLES20.glDeleteFramebuffers(1, f, 0); mFlowFbo = 0; }
        if (mFlowTexture != 0) { int[] t = {mFlowTexture}; GLES20.glDeleteTextures(1, t, 0); mFlowTexture = 0; }
        if (mDstFbo != 0) { int[] f = {mDstFbo}; GLES20.glDeleteFramebuffers(1, f, 0); mDstFbo = 0; }
        if (mDstTexture != 0) { int[] t = {mDstTexture}; GLES20.glDeleteTextures(1, t, 0); mDstTexture = 0; }
        mDstW = mDstH = 0;
        if (mSrcLumaFbo != 0) { int[] f = {mSrcLumaFbo}; GLES20.glDeleteFramebuffers(1, f, 0); mSrcLumaFbo = 0; }
        if (mSrcLumaTexture != 0) { int[] t = {mSrcLumaTexture}; GLES20.glDeleteTextures(1, t, 0); mSrcLumaTexture = 0; }
        mSrcLumaW = mSrcLumaH = 0;
        releaseSrLumaRing();
        Arrays.fill(mRingFrameId, 0L);
        if (mAnimePipeline != null) { mAnimePipeline.release(); mAnimePipeline = null; }
        mAnimeCachedLumaTex = 0; mAnimeCachedSrcTex = 0; mAnimeCachedSourceFrame = -1L;
        mAnimeTried = false;
        mRingHead = -1; mValidFrames = 0;
        mFboWidth = mFboHeight = 0; mHasPrevious = false; mFboHasFrame = false;
        mTiming.reset();
        if (allocated) Log.i(TAG, "FBO ring released");
    }
    private static final class ProducerSurface {
        final SurfaceTexture texture;
        final Surface surface;
        ProducerSurface(SurfaceTexture texture, Surface surface) {
            this.texture = texture;
            this.surface = surface;
        }
        void release() {
            texture.setOnFrameAvailableListener(null);
            surface.release();
            texture.release();
        }
    }
    // Caller holds mProducerLock. Keep both the decoder's bound surface and the newest
    // producer alive until setSurface(newSurface) has returned on the main thread.
    private void releaseRetiredProducers() {
        Iterator<ProducerSurface> iterator = mProducers.iterator();
        while (iterator.hasNext()) {
            ProducerSurface producer = iterator.next();
            if (producer.surface != mPlayerSurface && producer.surface != mBoundSurface) {
                producer.release();
                iterator.remove();
                Log.i(TAG, "retired producer released; live=" + mProducers.size());
            }
        }
    }
    private void releaseProducerSurfaces() {
        for (ProducerSurface producer : mProducers) producer.release();
        mProducers.clear();
        mPlayerSurface = mBoundSurface = null;
        mBoundPlayer = null;
        mSurfaceTexture = null;
        mFrameAvailable.set(false);
        Log.i(TAG, "producer surfaces released; live=0");
    }
    private void releaseGlResources() {
        releaseFrameBuffers();
        if (mOesTexture!=0) GLES20.glDeleteTextures(1,new int[]{mOesTexture},0);
        if (mColourProgram!=0) GLES20.glDeleteProgram(mColourProgram);
        if (mOutputProgram!=0) GLES20.glDeleteProgram(mOutputProgram);
        if (mMemcProgram!=0) GLES20.glDeleteProgram(mMemcProgram);
        if (mCubicProgram != 0) { GLES20.glDeleteProgram(mCubicProgram); mCubicProgram = 0; }
        if (mFlowEstProgram != 0) { GLES20.glDeleteProgram(mFlowEstProgram); mFlowEstProgram = 0; }
        if (mFlowWarpProgram != 0) { GLES20.glDeleteProgram(mFlowWarpProgram); mFlowWarpProgram = 0; }
        if (mEasuProgram != 0) { GLES20.glDeleteProgram(mEasuProgram); mEasuProgram = 0; }
        if (mRcasProgram != 0) { GLES20.glDeleteProgram(mRcasProgram); mRcasProgram = 0; }
        if (mAnimeCompositeProgram != 0) { GLES20.glDeleteProgram(mAnimeCompositeProgram); mAnimeCompositeProgram = 0; }
        if (mAnimeCompositeMemcProgram != 0) { GLES20.glDeleteProgram(mAnimeCompositeMemcProgram); mAnimeCompositeMemcProgram = 0; }
        if (mAnimeLumaProgram != 0) { GLES20.glDeleteProgram(mAnimeLumaProgram); mAnimeLumaProgram = 0; }
        if (mSrcLumaFbo != 0) { int[] f = {mSrcLumaFbo}; GLES20.glDeleteFramebuffers(1, f, 0); mSrcLumaFbo = 0; }
        if (mSrcLumaTexture != 0) { int[] t = {mSrcLumaTexture}; GLES20.glDeleteTextures(1, t, 0); mSrcLumaTexture = 0; }
        mSrcLumaW = mSrcLumaH = 0;
        releaseSrLumaRing();
        Arrays.fill(mRingFrameId, 0L);
        if (mAnimePipeline != null) { mAnimePipeline.release(); mAnimePipeline = null; }
        mAnimeCachedLumaTex = 0; mAnimeCachedSrcTex = 0; mAnimeCachedSourceFrame = -1L;
        mAnimeTried = false;
        mAnimeShadersAttempted = false;
        mDocPipelineOk = false;
        mDocShadersAttempted = false;
        mTierPipelineOk = false;
        mTierShadersAttempted = false;
        mOesTexture=mColourProgram=mOutputProgram=mMemcProgram=0;
        mHasFrame=false; mLoggedSr=false;
    }

    /** pbuffer 失败时上下文已死亡：一次性清零全部 GL 句柄与状态，避免在继任上下文里误删旧名。 */
    private void resetAllGlHandlesAfterContextLoss() {
        mOesTexture = 0;
        mColourProgram = mOutputProgram = mMemcProgram = 0;
        mCubicProgram = mFlowEstProgram = mFlowWarpProgram = mEasuProgram = mRcasProgram = 0;
        mAnimeCompositeProgram = mAnimeCompositeMemcProgram = mAnimeLumaProgram = 0;
        Arrays.fill(mFbos, 0);
        Arrays.fill(mFrameTextures, 0);
        Arrays.fill(mSrLumaFbos, 0);
        Arrays.fill(mSrLumaTextures, 0);
        Arrays.fill(mRingFrameId, 0L);
        Arrays.fill(mSrLumaFrameId, 0L);
        mSrLumaW = mSrLumaH = 0;
        mSynthFbo = mSynthTexture = 0;
        mFlowFbo = mFlowTexture = 0;
        mDstFbo = mDstTexture = mDstW = mDstH = 0;
        mSrcLumaFbo = mSrcLumaTexture = mSrcLumaW = mSrcLumaH = 0;
        mRingHead = -1;
        mValidFrames = 0;
        mFboWidth = mFboHeight = 0;
        mHasFrame = mHasPrevious = mFboHasFrame = false;
        mLoggedSr = false;
        mTierPipelineOk = mTierShadersAttempted = false;
        mDocPipelineOk = mDocShadersAttempted = false;
        mAnimeShadersAttempted = mAnimeTried = false;
        mAnimePipeline = null;
        mAnimeCachedLumaTex = 0; mAnimeCachedSrcTex = 0; mAnimeCachedSourceFrame = -1L;
        mTiming.reset();
    }
    private static FloatBuffer buffer(float... values) {
        FloatBuffer buffer=ByteBuffer.allocateDirect(values.length*4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        buffer.put(values).position(0);
        return buffer;
    }
}
