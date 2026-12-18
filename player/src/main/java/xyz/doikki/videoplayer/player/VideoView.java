package xyz.doikki.videoplayer.player;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.player.R;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import xyz.doikki.videoplayer.controller.BaseVideoController;
import xyz.doikki.videoplayer.controller.MediaPlayerControl;
import xyz.doikki.videoplayer.render.IRenderView;
import xyz.doikki.videoplayer.render.GlEnhanceRenderView;
import xyz.doikki.videoplayer.render.GlEnhanceRenderViewFactory;
import xyz.doikki.videoplayer.render.TextureRenderView;
import xyz.doikki.videoplayer.render.TextureRenderViewFactory;
import xyz.doikki.videoplayer.render.VideoEnhanceConfig;
import xyz.doikki.videoplayer.render.RenderViewFactory;
import xyz.doikki.videoplayer.util.L;
import xyz.doikki.videoplayer.util.PlayerUtils;

/**
 * 播放器
 * Created by Doikki on 2017/4/7.
 */

public class VideoView<P extends AbstractPlayer> extends FrameLayout
        implements MediaPlayerControl, AbstractPlayer.PlayerEventListener {

    protected P mMediaPlayer;//播放器
    /** 应用内音量（0..2），跨 prepare / 切集保持；不写系统音量 */
    private float mVolumeLeft = 1.0f;
    private float mVolumeRight = 1.0f;
    private float mDuckVolumeFactor = 1f;
    private boolean mPausingForAudioFocus;
    protected PlayerFactory<P> mPlayerFactory;//工厂类，用于实例化播放核心
    @Nullable
    protected BaseVideoController mVideoController;//控制器

    /**
     * 真正承载播放器视图的容器
     */
    protected FrameLayout mPlayerContainer;

    protected IRenderView mRenderView;
    protected RenderViewFactory mRenderViewFactory;
    private final Handler mRenderHandler = new Handler(Looper.getMainLooper());
    private VideoEnhanceConfig mVideoEnhancementConfig = new VideoEnhanceConfig(0, false, false);
    private RenderHandoff mPendingRenderHandoff;

    private static final class RenderHandoff {
        final IRenderView previous, replacement;
        final AbstractPlayer player;
        final VideoEnhanceConfig configuration;
        boolean rollingBack;

        RenderHandoff(IRenderView previous, IRenderView replacement, AbstractPlayer player,
                      VideoEnhanceConfig configuration) {
            this.previous = previous;
            this.replacement = replacement;
            this.player = player;
            this.configuration = configuration;
        }
    }

    public static final int SCREEN_SCALE_DEFAULT = 0;
    public static final int SCREEN_SCALE_16_9 = 1;
    public static final int SCREEN_SCALE_4_3 = 2;
    public static final int SCREEN_SCALE_MATCH_PARENT = 3;
    public static final int SCREEN_SCALE_ORIGINAL = 4;
    public static final int SCREEN_SCALE_CENTER_CROP = 5;
    protected int mCurrentScreenScaleType;

    protected int[] mVideoSize = {0, 0};

    protected boolean mIsMute;//是否静音

    //--------- data sources ---------//
    protected String mUrl;//当前播放视频的地址
    protected String mProgressKey = null;
    protected Map<String, String> mHeaders;//当前视频地址的请求头
    protected AssetFileDescriptor mAssetFileDescriptor;//assets文件

    protected long mCurrentPosition;//当前正在播放视频的位置

    //播放器的各种状态
    public static final int STATE_ERROR = -1;
    public static final int STATE_IDLE = 0;
    public static final int STATE_PREPARING = 1;
    public static final int STATE_PREPARED = 2;
    public static final int STATE_PLAYING = 3;
    public static final int STATE_PAUSED = 4;
    public static final int STATE_PLAYBACK_COMPLETED = 5;
    public static final int STATE_BUFFERING = 6;
    public static final int STATE_BUFFERED = 7;
    public static final int STATE_START_ABORT = 8;//开始播放中止
    protected int mCurrentPlayState = STATE_IDLE;//当前播放器的状态

    public static final int PLAYER_NORMAL = 10;        // 普通播放器
    public static final int PLAYER_FULL_SCREEN = 11;   // 全屏播放器
    public static final int PLAYER_TINY_SCREEN = 12;   // 小屏播放器
    protected int mCurrentPlayerState = PLAYER_NORMAL;

    protected boolean mIsFullScreen;//是否处于全屏状态

    protected boolean mIsTinyScreen;//是否处于小屏状态
    protected int[] mTinyScreenSize = {0, 0};

    /**
     * 监听系统中音频焦点改变，见{@link #setEnableAudioFocus(boolean)}
     */
    protected boolean mEnableAudioFocus;
    @Nullable
    protected AudioFocusHelper mAudioFocusHelper;

    /**
     * OnStateChangeListener集合，保存了所有开发者设置的监听器
     */
    protected List<OnStateChangeListener> mOnStateChangeListeners;

    /**
     * 进度管理器，设置之后播放器会记录播放进度，以便下次播放恢复进度
     */
    @Nullable
    protected ProgressManager mProgressManager;

    /**
     * 循环播放
     */
    protected boolean mIsLooping;

    /**
     * {@link #mPlayerContainer}背景色，默认黑色
     */
    private int mPlayerBackgroundColor;

    public VideoView(@NonNull Context context) {
        this(context, null);
    }

    public VideoView(@NonNull Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VideoView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        //读取全局配置
        VideoViewConfig config = VideoViewManager.getConfig();
        mEnableAudioFocus = config.mEnableAudioFocus;
        mProgressManager = config.mProgressManager;
        mPlayerFactory = config.mPlayerFactory;
        mCurrentScreenScaleType = config.mScreenScaleType;
        setRenderViewFactory(config.mRenderViewFactory);

        //读取xml中的配置，并综合全局配置
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.VideoView);
        mEnableAudioFocus = a.getBoolean(R.styleable.VideoView_enableAudioFocus, mEnableAudioFocus);
        mIsLooping = a.getBoolean(R.styleable.VideoView_looping, false);
        mCurrentScreenScaleType = a.getInt(R.styleable.VideoView_screenScaleType, mCurrentScreenScaleType);
        mPlayerBackgroundColor = a.getColor(R.styleable.VideoView_playerBackgroundColor, Color.BLACK);
        a.recycle();

        initView();
    }

    /**
     * 初始化播放器视图
     */
    protected void initView() {
        mPlayerContainer = new FrameLayout(getContext());
        mPlayerContainer.setBackgroundColor(mPlayerBackgroundColor);
        LayoutParams params = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        this.addView(mPlayerContainer, params);
    }

    /**
     * 设置{@link #mPlayerContainer}的背景色
     */
    public void setPlayerBackgroundColor(int color) {
        mPlayerContainer.setBackgroundColor(color);
    }

    /**
     * 开始播放，注意：调用此方法后必须调用{@link #release()}释放播放器，否则会导致内存泄漏
     */
    @Override
    public void start() {
        if (isInIdleState()
                || isInStartAbortState()) {
            startPlay();
        } else if (isInPlaybackState()) {
            startInPlaybackState();
        }
    }

    /**
     * 第一次播放
     *
     * @return 是否成功开始播放
     */
    protected boolean startPlay() {
        //如果要显示移动网络提示则不继续播放
        if (showNetWarning()) {
            //中止播放
            setPlayState(STATE_START_ABORT);
            return false;
        }
        //监听音频焦点改变
        if (mEnableAudioFocus) {
            mAudioFocusHelper = new AudioFocusHelper(this);
        }
        //读取播放进度
        if (mProgressManager != null) {
            mCurrentPosition = mProgressManager.getSavedProgress(mProgressKey == null ? mUrl : mProgressKey);
        }
        initPlayer();
        addDisplay();
        startPrepare(false);
        return true;
    }

    /**
     * 是否显示移动网络提示，可在Controller中配置
     */
    protected boolean showNetWarning() {
        //播放本地数据源时不检测网络
        if (isLocalDataSource()) return false;
        return mVideoController != null && mVideoController.showNetWarning();
    }

    /**
     * 判断是否为本地数据源，包括 本地文件、Asset、raw
     */
    protected boolean isLocalDataSource() {
        if (mAssetFileDescriptor != null) {
            return true;
        } else if (!TextUtils.isEmpty(mUrl)) {
            Uri uri = Uri.parse(mUrl);
            return ContentResolver.SCHEME_ANDROID_RESOURCE.equals(uri.getScheme())
                    || ContentResolver.SCHEME_FILE.equals(uri.getScheme())
                    || "rawresource".equals(uri.getScheme());
        }
        return false;
    }

    /**
     * 初始化播放器
     */
    protected void initPlayer() {
        mMediaPlayer = mPlayerFactory.createPlayer(getContext());
        mMediaPlayer.setPlayerEventListener(this);
        setInitOptions();
        mMediaPlayer.initPlayer();
        setOptions();
    }

    /**
     * 初始化之前的配置项
     */
    protected void setInitOptions() {
    }

    /**
     * 初始化之后的配置项
     */
    protected void setOptions() {
        mMediaPlayer.setLooping(mIsLooping);
        applyVolume();
    }

    /**
     * 初始化视频渲染View
     */
    protected void addDisplay() {
        if (mRenderView != null) {
            detachRenderPlayer(mRenderView, mMediaPlayer);
            mPlayerContainer.removeView(mRenderView.getView());
            mRenderView.release();
        }
        mRenderView = mRenderViewFactory.createRenderView(getContext());
        mRenderView.attachToPlayer(mMediaPlayer);
        LayoutParams params = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER);
        mPlayerContainer.addView(mRenderView.getView(), 0, params);
    }

    /** Changes only the decoder output Surface, never its source, position or play/pause state. */
    public void setVideoEnhancements(int mode, boolean sr, boolean interp) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mRenderHandler.post(() -> setVideoEnhancements(mode, sr, interp));
            return;
        }
        VideoEnhanceConfig configuration = new VideoEnhanceConfig(mode, sr, interp);
        mVideoEnhancementConfig = configuration;
        mRenderViewFactory = usesEnhancementSurface(configuration)
                ? GlEnhanceRenderViewFactory.create(configuration.preset.id, sr, interp)
                : TextureRenderViewFactory.create();
        applyVideoEnhancements();
    }

    /** 档位版：srTier / memcTier 为 0..3，1 档即原来的布尔开启基线。 */
    public void setVideoEnhanceTiers(int mode, int srTier, int memcTier) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mRenderHandler.post(() -> setVideoEnhanceTiers(mode, srTier, memcTier));
            return;
        }
        VideoEnhanceConfig configuration = new VideoEnhanceConfig(mode, srTier, memcTier);
        mVideoEnhancementConfig = configuration;
        mRenderViewFactory = usesEnhancementSurface(configuration)
                ? GlEnhanceRenderViewFactory.createTiers(configuration.preset.id,
                        configuration.srTier, configuration.memcTier)
                : TextureRenderViewFactory.create();
        applyVideoEnhancements();
    }
    public VideoEnhanceConfig getVideoEnhancementConfig() {
        return mVideoEnhancementConfig;
    }

    private boolean usesEnhancementSurface(VideoEnhanceConfig configuration) {
        // IJK MediaCodec corrupts its first output after runtime consumer replacement on
        // some drivers. Keep its OES producer; all-off is identity OES with no FBO/loop.
        return configuration.usesGl() || mMediaPlayer instanceof xyz.doikki.videoplayer.ijk.IjkPlayer;
    }

    private void applyVideoEnhancements() {
        VideoEnhanceConfig configuration = mVideoEnhancementConfig;
        if (mPendingRenderHandoff != null) {
            Log.i("CarVideo", "runtime_config queued during surface handoff " + configuration);
            return;
        }
        if (mMediaPlayer == null || mRenderView == null) {
            Log.i("CarVideo", "runtime_config pending " + configuration + " state=" + mCurrentPlayState);
            return;
        }
        if (usesEnhancementSurface(configuration) && mRenderView instanceof GlEnhanceRenderView) {
            GlEnhanceRenderView gl = (GlEnhanceRenderView) mRenderView;
            gl.setVideoEnhanceTiers(configuration.preset.id, configuration.srTier, configuration.memcTier);
            gl.setPlaybackActive(isRenderPlaybackActive());
        } else if (!usesEnhancementSurface(configuration) && mRenderView instanceof TextureRenderView) {
            Log.i("CarVideo", "runtime_config TextureRenderView " + configuration);
        } else {
            replaceEnhancementRenderView(configuration);
        }
    }

    public void setVideoEnhanceMode(int mode) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mRenderHandler.post(() -> setVideoEnhanceMode(mode)); return; }
        setVideoEnhancements(mode, mVideoEnhancementConfig.superResolution, mVideoEnhancementConfig.interpolation);
    }

    public void setVideoSrEnabled(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mRenderHandler.post(() -> setVideoSrEnabled(enabled)); return; }
        setVideoEnhancements(mVideoEnhancementConfig.preset.id, enabled, mVideoEnhancementConfig.interpolation);
    }

    public void setVideoInterpEnabled(boolean enabled) {
        if (Looper.myLooper() != Looper.getMainLooper()) { mRenderHandler.post(() -> setVideoInterpEnabled(enabled)); return; }
        setVideoEnhancements(mVideoEnhancementConfig.preset.id, mVideoEnhancementConfig.superResolution, enabled);
    }

    private boolean isDecoderPlaying() {
        P player = mMediaPlayer;
        if (player == null) return false;
        try {
            return player.isPlaying();
        } catch (Throwable error) {
            Log.w("CarVideo", "playback info ignored; decoder state unavailable", error);
            return false;
        }
    }

    private boolean isRenderPlaybackActive() {
        return mCurrentPlayState == STATE_PLAYING || (mCurrentPlayState == STATE_BUFFERED && isPlaying());
    }

    private void replaceEnhancementRenderView(VideoEnhanceConfig configuration) {
        IRenderView previous = mRenderView;
        AbstractPlayer player = mMediaPlayer;
        IRenderView replacement = null;
        try {
            replacement = mRenderViewFactory.createRenderView(getContext());
            replacement.setScaleType(mCurrentScreenScaleType);
            replacement.setVideoSize(mVideoSize[0], mVideoSize[1]);
            replacement.setVideoRotation((int) previous.getView().getRotation());
            replacement.getView().setScaleX(previous.getView().getScaleX());
            if (replacement instanceof GlEnhanceRenderView) {
                ((GlEnhanceRenderView) replacement).setPlaybackActive(isRenderPlaybackActive());
            }
        } catch (Throwable error) {
            if (replacement != null) releaseRenderView(replacement);
            Log.e("CarVideo", "runtime_switch creation failed; previous output retained", error);
            return;
        }
        final RenderHandoff handoff = new RenderHandoff(previous, replacement, player, configuration);
        mPendingRenderHandoff = handoff;
        mRenderView = replacement;
        try {
            // Both Views and their producers stay alive until the new setSurface returns.
            mPlayerContainer.addView(replacement.getView(), 0, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
            bindRenderView(replacement, player, () -> commitRenderHandoff(handoff),
                    () -> rollbackRenderHandoff(handoff));
        } catch (Throwable error) {
            Log.e("CarVideo", "runtime_switch attach failed", error);
            rollbackRenderHandoff(handoff);
        }
    }

    private void bindRenderView(IRenderView renderView, AbstractPlayer player, Runnable onBound, Runnable onFailure) {
        // Texture callbacks can run inside the framework's draw traversal. Retire sibling
        // Views only after that traversal returns, never synchronously from surface creation.
        Runnable bound = () -> mRenderHandler.post(onBound);
        Runnable failure = () -> mRenderHandler.post(onFailure);
        if (renderView instanceof GlEnhanceRenderView) {
            ((GlEnhanceRenderView) renderView).attachToPlayer(player, bound, failure);
        } else if (renderView instanceof TextureRenderView) {
            ((TextureRenderView) renderView).attachToPlayer(player, bound, failure);
        } else {
            // A SurfaceView may be the old renderer on rollback; never detach its output first.
            try {
                View view = renderView.getView();
                if (!(view instanceof SurfaceView)) throw new IllegalStateException("Unsupported renderer rollback");
                SurfaceHolder holder = ((SurfaceView) view).getHolder();
                if (holder.getSurface() == null || !holder.getSurface().isValid()) {
                    throw new IllegalStateException("Previous SurfaceView output unavailable");
                }
                player.setSurface(holder.getSurface());
            } catch (Throwable error) {
                Log.e("CarVideo", "previous output bind failed", error);
                failure.run();
                return;
            }
            bound.run();
        }
    }

    private void commitRenderHandoff(RenderHandoff handoff) {
        if (mPendingRenderHandoff != handoff || handoff.rollingBack || mMediaPlayer != handoff.player) return;
        // Ownership transfer is not a detach: old GL release must not clear the new Surface.
        relinquishRenderPlayer(handoff.previous);
        releaseRenderView(handoff.previous);
        mPendingRenderHandoff = null;
        Log.i("CarVideo", "runtime_switch " + handoff.previous.getClass().getSimpleName() + " -> "
                + handoff.replacement.getClass().getSimpleName() + " " + handoff.configuration
                + " player=" + System.identityHashCode(handoff.player) + " state=" + mCurrentPlayState
                + " playing=" + isDecoderPlaying() + " decoderRestart=false");
        applyVideoEnhancements();
    }

    private void rollbackRenderHandoff(RenderHandoff handoff) {
        if (mPendingRenderHandoff != handoff || handoff.rollingBack || mMediaPlayer != handoff.player) return;
        handoff.rollingBack = true;
        cancelRenderAttach(handoff.replacement);
        try {
            handoff.previous.setScaleType(mCurrentScreenScaleType);
            handoff.previous.setVideoSize(mVideoSize[0], mVideoSize[1]);
            handoff.previous.setVideoRotation((int) handoff.replacement.getView().getRotation());
            handoff.previous.getView().setScaleX(handoff.replacement.getView().getScaleX());
        } catch (Throwable error) { Log.w("CarVideo", "rollback geometry restore failed", error); }
        // setSurface may have thrown after changing native state. Prove the old output is bound
        // before freeing the replacement, even when it never reported a successful bind.
        bindRenderView(handoff.previous, handoff.player, () -> {
            if (mPendingRenderHandoff != handoff || mMediaPlayer != handoff.player) return;
            mRenderView = handoff.previous;
            relinquishRenderPlayer(handoff.replacement);
            releaseRenderView(handoff.replacement);
            mPendingRenderHandoff = null;
            if (mRenderView instanceof GlEnhanceRenderView) {
                ((GlEnhanceRenderView) mRenderView).setPlaybackActive(isRenderPlaybackActive());
            }
            Log.w("CarVideo", "runtime_switch rolled back; previous output rebound, decoderRestart=false");
            // A failed snapshot must not cause an unbounded retry loop. Newer settings still win.
            if (!handoff.configuration.sameAs(mVideoEnhancementConfig)) applyVideoEnhancements();
        }, () -> {
            if (mPendingRenderHandoff == handoff) {
                Log.e("CarVideo", "runtime_switch rollback failed; both producers retained until release");
            }
        });
    }

    private void cancelRenderAttach(IRenderView renderView) {
        if (renderView instanceof GlEnhanceRenderView) ((GlEnhanceRenderView) renderView).cancelPendingAttach();
        else if (renderView instanceof TextureRenderView) ((TextureRenderView) renderView).cancelPendingAttach();
    }

    private void relinquishRenderPlayer(IRenderView renderView) {
        if (renderView instanceof GlEnhanceRenderView) ((GlEnhanceRenderView) renderView).relinquishPlayer();
        else if (renderView instanceof TextureRenderView) ((TextureRenderView) renderView).relinquishPlayer();
    }

    private boolean detachRenderPlayer(IRenderView renderView, AbstractPlayer player) {
        if (renderView instanceof GlEnhanceRenderView) return ((GlEnhanceRenderView) renderView).tryDetachFromPlayer();
        if (renderView instanceof TextureRenderView) return ((TextureRenderView) renderView).tryDetachFromPlayer();
        try {
            if (player != null) {
                player.setDisplay(null);
                player.setSurface(null);
            }
            return true;
        } catch (Throwable error) {
            Log.e("CarVideo", "final output detach failed; retaining producer", error);
            return false;
        }
    }

    private void releaseRenderView(IRenderView renderView) {
        View view = renderView.getView();
        // Only retire native callbacks after a successful bind (or during final teardown).
        if (view instanceof TextureView) {
            ((TextureView) view).setSurfaceTextureListener(null);
        } else if (!(renderView instanceof GlEnhanceRenderView) && renderView instanceof SurfaceHolder.Callback
                && view instanceof SurfaceView) {
            ((SurfaceView) view).getHolder().removeCallback((SurfaceHolder.Callback) renderView);
        }
        try {
            try { mPlayerContainer.removeView(view); }
            finally { renderView.release(); }
        } catch (Throwable error) { Log.e("CarVideo", "retired renderer cleanup failed", error); }
    }

    private void releaseFinalRenderView(IRenderView renderView, AbstractPlayer player, boolean detached) {
        if (renderView == null) return;
        if (detached) relinquishRenderPlayer(renderView);
        if (!detached && !detachRenderPlayer(renderView, player)) {
            if (renderView instanceof GlEnhanceRenderView) {
                // GL's separate OES producer survives removal of its window, and release retries.
                releaseRenderView(renderView);
                return;
            }
            if (renderView instanceof TextureRenderView) renderView.release();
            // Keep Texture/Surface views attached: removing their listener/window too early
            // lets the framework abandon the still-bound producer before detach can be retried.
            mRenderHandler.postDelayed(() -> releaseFinalRenderView(renderView, player, false), 50L);
            return;
        }
        releaseRenderView(renderView);
    }

    /**
     * 开始准备播放（直接播放）
     */
    protected void startPrepare(boolean reset) {
        startPrepare(reset, false);
    }

    protected void startPrepare(boolean reset, boolean rebindRenderView) {
        if (reset) {
            mMediaPlayer.reset();
            //重新设置option，media player reset之后，option会失效
            setOptions();
            if (rebindRenderView && mRenderView != null
                    && (mPendingRenderHandoff == null || !mPendingRenderHandoff.rollingBack)) {
                mRenderView.attachToPlayer(mMediaPlayer);
            }
        }
        if (prepareDataSource()) {
            if (mAudioFocusHelper != null && !isMute()) {
                mAudioFocusHelper.requestFocus();
            }
            mMediaPlayer.setStartPosition(mCurrentPosition);
            mMediaPlayer.prepareAsync();
            setPlayState(STATE_PREPARING);
            setPlayerState(isFullScreen() ? PLAYER_FULL_SCREEN : isTinyScreen() ? PLAYER_TINY_SCREEN : PLAYER_NORMAL);
        }
    }

    /**
     * 设置播放数据
     *
     * @return 播放数据是否设置成功
     */
    protected boolean prepareDataSource() {
        if (mAssetFileDescriptor != null) {
            mMediaPlayer.setDataSource(mAssetFileDescriptor);
            return true;
        } else if (!TextUtils.isEmpty(mUrl)) {
            mMediaPlayer.setDataSource(mUrl, mHeaders);
            return true;
        }
        return false;
    }

    /**
     * 播放状态下开始播放
     */
    protected void startInPlaybackState() {
        // Acquire MEDIA/MOVIE AudioFocus before AudioTrack.start() so CarAudioService binds
        // the track to an active, unducked media focus context on Android Automotive.
        if (mAudioFocusHelper != null && !isMute() && !mAudioFocusHelper.requestFocusGranted()) {
            return;
        }
        mMediaPlayer.start();
        setPlayState(STATE_PLAYING);
        mPlayerContainer.setKeepScreenOn(true);
    }

    /**
     * 暂停播放
     */
    void pauseForAudioFocus() {
        mPausingForAudioFocus = true;
        try { pause(); }
        finally { mPausingForAudioFocus = false; }
    }

    @Override
    public void pause() {
        if (isInPlaybackState()) {
            // Honor user pause even during a brief internal IJK producer handoff.
            if (mMediaPlayer.isPlaying()) mMediaPlayer.pause();
            setPlayState(STATE_PAUSED);
            if (!mPausingForAudioFocus && mAudioFocusHelper != null) {
                mAudioFocusHelper.abandonFocus();
            }
            mPlayerContainer.setKeepScreenOn(false);
        }
    }

    /**
     * 继续播放
     */
    public void resume() {
        // Audio-only / freeform playback may still be running when the Activity returns.
        if (isInPlaybackState() && mMediaPlayer.isPlaying()) {
            if (mAudioFocusHelper != null && !isMute()) mAudioFocusHelper.requestFocus();
            applyVolume();
        }
        if (isInPlaybackState() && !mMediaPlayer.isPlaying()) {
            assert mRenderView != null;
            View renderView = mRenderView.getView();
            if (renderView instanceof GlEnhanceRenderView) {
                // GLSurfaceView owns the EGL window; the decoder must keep using its OES producer.
                if (mPendingRenderHandoff == null || !mPendingRenderHandoff.rollingBack) {
                    mRenderView.attachToPlayer(mMediaPlayer);
                }
                android.util.Log.i("GlEnhance", "resume uses SurfaceTexture producer");
                resumePlay();
            } else if (renderView instanceof SurfaceView) {
                final SurfaceView surfaceView = (SurfaceView) renderView;
                final IRenderView resumeRenderView = mRenderView;
                final AbstractPlayer resumePlayer = mMediaPlayer;
                final SurfaceHolder holder = surfaceView.getHolder();
                if (holder.getSurface() != null && holder.getSurface().isValid()) {
                    mMediaPlayer.setDisplay(holder);
                    resumePlay();
                } else {
                    holder.addCallback(new SurfaceHolder.Callback() {
                        @Override
                        public void surfaceCreated(SurfaceHolder holder) {
                            if (mRenderView != resumeRenderView || mMediaPlayer != resumePlayer) {
                                holder.removeCallback(this);
                                return;
                            }
                            if (mRenderView != null) {
                                mRenderView.setScaleType(mCurrentScreenScaleType);
                                mRenderView.setVideoSize(mVideoSize[0], mVideoSize[1]);
                            }
                            mMediaPlayer.setDisplay(holder);
                            resumePlay();
                            // 移除回调，避免重复调用
                            holder.removeCallback(this);
                        }

                        @Override
                        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                        }

                        @Override
                        public void surfaceDestroyed(SurfaceHolder holder) {
                        }
                    });
                }
            } else {
                resumePlay();
            }
        }
    }

    /** Hook invoked after AudioFocus is acquired and right before {@code mMediaPlayer.start()} on resume. */
    protected void onBeforeResumeStart() {
    }

    private void resumePlay(){
        if (mAudioFocusHelper != null && !isMute() && !mAudioFocusHelper.requestFocusGranted()) {
            return;
        }
        onBeforeResumeStart();
        mMediaPlayer.start();
        setPlayState(STATE_PLAYING);
        mPlayerContainer.setKeepScreenOn(true);
    }

    /** Stop decoder for episode/line reuse while resetting state machine back to IDLE. */
    public void stopForReuse() {
        if (mMediaPlayer != null) {
            try {
                mMediaPlayer.stop();
            } catch (Throwable error) {
                Log.w("CarVideo", "stopForReuse failed", error);
            }
        }
        if (mRenderView instanceof GlEnhanceRenderView) {
            ((GlEnhanceRenderView) mRenderView).resetVideoSize();
        }
        mCurrentPosition = 0;
        mPlayerContainer.setKeepScreenOn(false);
        setPlayState(STATE_IDLE);
    }

    /** Forward host lifecycle pause to GL render view to stop GL thread cleanly. */
    public void onHostPause() {
        if (mRenderView instanceof GlEnhanceRenderView) {
            ((GlEnhanceRenderView) mRenderView).onPause();
        }
    }

    /** Forward host lifecycle resume to GL render view. */
    public void onHostResume() {
        if (mRenderView instanceof GlEnhanceRenderView) {
            ((GlEnhanceRenderView) mRenderView).onResume();
        }
    }

    /** True when the current render view matches the configured RenderViewFactory type. */
    public boolean isRenderViewCompatibleWithFactory() {
        if (mRenderView == null || mRenderViewFactory == null) return false;
        if (mRenderViewFactory instanceof GlEnhanceRenderViewFactory) {
            return mRenderView instanceof GlEnhanceRenderView;
        }
        if (mRenderViewFactory instanceof TextureRenderViewFactory) {
            return mRenderView instanceof TextureRenderView;
        }
        return !(mRenderView instanceof GlEnhanceRenderView) && !(mRenderView instanceof TextureRenderView);
    }
    /**
     * 释放播放器
     */
    public void release() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mRenderHandler.post(this::release);
            return;
        }
        boolean wasActive = !isInIdleState();
        if (wasActive || mMediaPlayer != null || mRenderView != null || mPendingRenderHandoff != null) {
            RenderHandoff handoff = mPendingRenderHandoff;
            mPendingRenderHandoff = null;
            IRenderView renderView = mRenderView;
            IRenderView previous = handoff != null ? handoff.previous : null;
            AbstractPlayer player = mMediaPlayer;
            cancelRenderAttach(renderView);
            cancelRenderAttach(previous);
            // Before commit the old renderer still owns the decoder output, even though
            // mRenderView already exposes the incoming View to size/rotation/resume callers.
            boolean detached = detachRenderPlayer(previous != null ? previous : renderView, player);
            if (player != null) {
                try {
                    player.setSurface(null);
                    player.setDisplay(null);
                } catch (Throwable error) {
                    Log.w("CarVideo", "pre-release surface detach failed", error);
                }
            }
            try {
                if (player != null) player.release();
            } finally {
                mMediaPlayer = null;
                try { releaseFinalRenderView(renderView, player, detached); }
                finally { releaseFinalRenderView(previous, player, detached); }
                if (!(renderView instanceof GlEnhanceRenderView) || ((GlEnhanceRenderView) renderView).isReleased()) {
                    mRenderView = null;
                }
            }
            if (wasActive) {
                //释放Assets资源
                if (mAssetFileDescriptor != null) {
                    try {
                        mAssetFileDescriptor.close();
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                }
                //关闭AudioFocus监听
                if (mAudioFocusHelper != null) {
                    mAudioFocusHelper.abandonFocus();
                    mAudioFocusHelper = null;
                }
                //关闭屏幕常亮
                mPlayerContainer.setKeepScreenOn(false);
                //保存播放进度
                saveProgress();
                //重置播放进度
                mCurrentPosition = 0;
                //切换转态
                setPlayState(STATE_IDLE);
            }
        }
        mVideoSize[0] = 0;
        mVideoSize[1] = 0;
    }

    /**
     * 保存播放进度
     */
    protected void saveProgress() {
        if (mProgressManager != null && mCurrentPosition > 0) {
            L.d("saveProgress: " + mCurrentPosition);
            mProgressManager.saveProgress(mProgressKey == null ? mUrl : mProgressKey, mCurrentPosition);
        }
    }

    /**
     * 是否处于播放状态
     */
    protected boolean isInPlaybackState() {
        return mMediaPlayer != null
                && mCurrentPlayState != STATE_ERROR
                && mCurrentPlayState != STATE_IDLE
                && mCurrentPlayState != STATE_PREPARING
                && mCurrentPlayState != STATE_START_ABORT
                && mCurrentPlayState != STATE_PLAYBACK_COMPLETED;
    }

    /**
     * 是否处于未播放状态
     */
    protected boolean isInIdleState() {
        return mCurrentPlayState == STATE_IDLE;
    }

    /**
     * 播放中止状态
     */
    private boolean isInStartAbortState() {
        return mCurrentPlayState == STATE_START_ABORT;
    }

    /**
     * 重新播放
     *
     * @param resetPosition 是否从头开始播放
     */
    @Override
    public void replay(boolean resetPosition) {
        if (resetPosition) {
            mCurrentPosition = 0;
        }
        if (mMediaPlayer == null) {
            start();
            return;
        }
        if (mMediaPlayer.keepRenderViewOnReset()) {
            mMediaPlayer.reset();
            setOptions();
            mMediaPlayer.setOptions();
            startPrepare(false);
        } else {
            startPrepare(true, true);
        }
    }

    /**
     * 获取视频总时长
     */
    @Override
    public long getDuration() {
        if (isInPlaybackState()) {
            return mMediaPlayer.getDuration();
        }
        return 0;
    }

    /**
     * 获取当前播放的位置
     */
    @Override
    public long getCurrentPosition() {
        if (isInPlaybackState()) {
            mCurrentPosition = mMediaPlayer.getCurrentPosition();
            return mCurrentPosition;
        }
        return 0;
    }

    /**
     * 调整播放进度
     */
    @Override
    public void seekTo(long pos) {
        if (isInPlaybackState()) {
            mMediaPlayer.seekTo(pos);
        }
    }

    /**
     * 是否处于播放状态
     */
    @Override
    public boolean isPlaying() {
        return isInPlaybackState() && mMediaPlayer.isPlaying();
    }

    /**
     * 获取当前缓冲百分比
     */
    @Override
    public int getBufferedPercentage() {
        return mMediaPlayer != null ? mMediaPlayer.getBufferedPercentage() : 0;
    }

    /**
     * 设置静音
     */
    @Override
    public void setMute(boolean isMute) {
        this.mIsMute = isMute;
        if (!isMute && isPlaying() && mAudioFocusHelper != null && !mAudioFocusHelper.requestFocusGranted()) {
            pauseForAudioFocus();
            applyVolume();
            return;
        }
        applyVolume();
    }

    /**
     * 是否处于静音状态
     */
    @Override
    public boolean isMute() {
        return mIsMute;
    }

    /**
     * 视频缓冲完毕，准备开始播放时回调
     */
    @Override
    public void onPrepared() {
        // Custom players may not implement the common start-position contract.
        if (mCurrentPosition > 0 && !mMediaPlayer.isStartPositionApplied()) {
            mMediaPlayer.seekTo(mCurrentPosition);
        }
        setPlayState(STATE_PREPARED);
        if (!isMute() && mAudioFocusHelper != null && !mAudioFocusHelper.requestFocusGranted()) {
            pauseForAudioFocus();
        }
    }

    /**
     * 播放信息回调，播放中的缓冲开始与结束，开始渲染视频第一帧，视频旋转信息
     */
    @Override
    public void onInfo(int what, int extra) {
        switch (what) {
            case AbstractPlayer.MEDIA_INFO_BUFFERING_START:
                // A stale buffering callback must not replace an explicit user pause.
                if (mCurrentPlayState != STATE_PAUSED) {
                    setPlayState(STATE_BUFFERING);
                }
                break;
            case AbstractPlayer.MEDIA_INFO_BUFFERING_END:
                // Buffering callbacks can arrive after pause. Only the decoder's active playback
                // may promote the logical/UI/GL state back into buffered playback.
                if (mCurrentPlayState == STATE_PAUSED || !isDecoderPlaying()) {
                    Log.i("CarVideo", "buffering end ignored state=" + mCurrentPlayState);
                    break;
                }
                setPlayState(STATE_BUFFERED);
                break;
            case AbstractPlayer.MEDIA_INFO_RENDERING_START: // 视频/音频开始渲染
                // A replacement Surface can render its retained frame while the engine is paused.
                if (mCurrentPlayState == STATE_PAUSED || !isDecoderPlaying()) {
                    Log.i("CarVideo", "rendering start ignored state=" + mCurrentPlayState);
                    break;
                }
                setPlayState(STATE_PLAYING);
                mPlayerContainer.setKeepScreenOn(true);
                break;
            case AbstractPlayer.MEDIA_INFO_VIDEO_ROTATION_CHANGED:
                if (mRenderView != null) mRenderView.setVideoRotation(extra);
                break;
        }
    }

    /**
     * 视频播放出错回调
     */
    @Override
    public void onError() {
        mPlayerContainer.setKeepScreenOn(false);
        setPlayState(STATE_ERROR);
    }

    /**
     * 视频播放完成回调
     */
    @Override
    public void onCompletion() {
        mPlayerContainer.setKeepScreenOn(false);
        mCurrentPosition = 0;
        if (mProgressManager != null) {
            //播放完成，清除进度
            mProgressManager.saveProgress(mProgressKey == null ? mUrl : mProgressKey, 0);
        }
        setPlayState(STATE_PLAYBACK_COMPLETED);
    }

    /**
     * 获取当前播放器的状态
     */
    public int getCurrentPlayerState() {
        return mCurrentPlayerState;
    }

    /**
     * 获取当前的播放状态
     */
    public int getCurrentPlayState() {
        return mCurrentPlayState;
    }

    /**
     * 获取缓冲速度
     */
    @Override
    public long getTcpSpeed() {
        return mMediaPlayer != null ? mMediaPlayer.getTcpSpeed() : 0;
    }

    /**
     * 设置播放速度
     */
    @Override
    public void setSpeed(float speed) {
        if (isInPlaybackState()) {
            mMediaPlayer.setSpeed(speed);
        }
    }

    @Override
    public float getSpeed() {
        if (isInPlaybackState()) {
            return mMediaPlayer.getSpeed();
        }
        return 1f;
    }

    /**
     * 设置视频地址
     */
    public void setUrl(String url) {
        setUrl(url, null);
    }

    /**
     * 设置包含请求头信息的视频地址
     *
     * @param url     视频地址
     * @param headers 请求头
     */
    public void setUrl(String url, Map<String, String> headers) {
        mAssetFileDescriptor = null;
        mUrl = url;
        mHeaders = headers;
        mVideoSize[0] = 0;
        mVideoSize[1] = 0;
    }

    /**
     * 用于播放assets里面的视频文件
     */
    public void setAssetFileDescriptor(AssetFileDescriptor fd) {
        mUrl = null;
        this.mAssetFileDescriptor = fd;
    }

    public void setProgressKey(String key) {
        mProgressKey = key;
    }

    /**
     * 一开始播放就seek到预先设置好的位置
     */
    public void skipPositionWhenPlay(int position) {
        this.mCurrentPosition = position;
    }

    /**
     * 设置音量 0.0f-1.0f 之间
     *
     * @param v1 左声道音量
     * @param v2 右声道音量
     */
    public void setVolume(float v1, float v2) {
        mVolumeLeft = v1;
        mVolumeRight = v2;
        applyVolume();
    }

    /** 临时压低音量（音频焦点丢失），不改变保存的应用音量。 */
    public void duckVolume(float factor) {
        mDuckVolumeFactor = Float.isNaN(factor) ? 1f : Math.max(0f, Math.min(1f, factor));
        applyVolume();
    }

    /** 恢复保存的应用音量（强制刷新底层输出，避免切窗后被缓存短路）。 */
    public void restoreVolume() {
        mDuckVolumeFactor = 1f;
        forceApplyVolume();
    }

    /** Subclasses with dedup caches override this to force a downstream player/sink sync. */
    protected void forceApplyVolume() {
        applyVolume();
    }

    protected float getVolumeFactor() {
        return mIsMute ? 0f : mDuckVolumeFactor;
    }

    /** Reapply output without changing the user's saved volume or temporary focus state. */
    protected void applyVolume() {
        if (mMediaPlayer != null) {
            float factor = getVolumeFactor();
            mMediaPlayer.setVolume(mVolumeLeft * factor, mVolumeRight * factor);
        }
    }

    /**
     * 设置进度管理器，用于保存播放进度
     */
    public void setProgressManager(@Nullable ProgressManager progressManager) {
        this.mProgressManager = progressManager;
    }

    /**
     * 循环播放， 默认不循环播放
     */
    public void setLooping(boolean looping) {
        mIsLooping = looping;
        if (mMediaPlayer != null) {
            mMediaPlayer.setLooping(looping);
        }
    }

    /**
     * 是否开启AudioFocus监听， 默认开启，用于监听其它地方是否获取音频焦点，如果有其它地方获取了
     * 音频焦点，此播放器将做出相应反应，具体实现见{@link AudioFocusHelper}
     */
    public void setEnableAudioFocus(boolean enableAudioFocus) {
        mEnableAudioFocus = enableAudioFocus;
    }

    /**
     * 自定义播放核心，继承{@link PlayerFactory}实现自己的播放核心
     */
    public void setPlayerFactory(PlayerFactory<P> playerFactory) {
        if (playerFactory == null) {
            throw new IllegalArgumentException("PlayerFactory can not be null!");
        }
        mPlayerFactory = playerFactory;
    }

    /**
     * 自定义RenderView，继承{@link RenderViewFactory}实现自己的RenderView
     */
    public void setRenderViewFactory(RenderViewFactory renderViewFactory) {
        if (renderViewFactory == null) {
            throw new IllegalArgumentException("RenderViewFactory can not be null!");
        }
        mRenderViewFactory = renderViewFactory;
        if (renderViewFactory instanceof GlEnhanceRenderViewFactory) {
            mVideoEnhancementConfig = ((GlEnhanceRenderViewFactory) renderViewFactory).getConfiguration();
        } else {
            mVideoEnhancementConfig = new VideoEnhanceConfig(0, false, false);
        }
    }

    /**
     * 进入全屏
     */
    @Override
    public void startFullScreen() {
        if (mIsFullScreen)
            return;

        ViewGroup decorView = getDecorView();
        if (decorView == null)
            return;

        mIsFullScreen = true;

        //隐藏NavigationBar和StatusBar
        hideSysBar(decorView);

        //从当前FrameLayout中移除播放器视图
        this.removeView(mPlayerContainer);
        //将播放器视图添加到DecorView中即实现了全屏
        decorView.addView(mPlayerContainer);

        setPlayerState(PLAYER_FULL_SCREEN);
    }

    private void hideSysBar(ViewGroup decorView) {
        int uiOptions = decorView.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            uiOptions |= View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
        }
        decorView.setSystemUiVisibility(uiOptions);
        getActivity().getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus && mIsFullScreen) {
            //重新获得焦点时保持全屏状态
            hideSysBar(getDecorView());
        }
    }

    /**
     * 退出全屏
     */
    @Override
    public void stopFullScreen() {
        if (!mIsFullScreen)
            return;

        ViewGroup decorView = getDecorView();
        if (decorView == null)
            return;

        mIsFullScreen = false;

        //显示NavigationBar和StatusBar
        showSysBar(decorView);

        //把播放器视图从DecorView中移除并添加到当前FrameLayout中即退出了全屏
        decorView.removeView(mPlayerContainer);
        this.addView(mPlayerContainer);

        setPlayerState(PLAYER_NORMAL);
    }

    private void showSysBar(ViewGroup decorView) {
        int uiOptions = decorView.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            uiOptions &= ~View.SYSTEM_UI_FLAG_HIDE_NAVIGATION;
        }
        decorView.setSystemUiVisibility(uiOptions);
        getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    /**
     * 获取DecorView
     */
    protected ViewGroup getDecorView() {
        Activity activity = getActivity();
        if (activity == null) return null;
        return (ViewGroup) activity.getWindow().getDecorView();
    }

    /**
     * 获取activity中的content view,其id为android.R.id.content
     */
    protected ViewGroup getContentView() {
        Activity activity = getActivity();
        if (activity == null) return null;
        return activity.findViewById(android.R.id.content);
    }

    /**
     * 获取Activity，优先通过Controller去获取Activity
     */
    protected Activity getActivity() {
        Activity activity;
        if (mVideoController != null) {
            activity = PlayerUtils.scanForActivity(mVideoController.getContext());
            if (activity == null) {
                activity = PlayerUtils.scanForActivity(getContext());
            }
        } else {
            activity = PlayerUtils.scanForActivity(getContext());
        }
        return activity;
    }

    /**
     * 判断是否处于全屏状态
     */
    @Override
    public boolean isFullScreen() {
        return mIsFullScreen;
    }

    /**
     * 开启小屏
     */
    public void startTinyScreen() {
        if (mIsTinyScreen) return;
        ViewGroup contentView = getContentView();
        if (contentView == null) return;
        this.removeView(mPlayerContainer);
        int width = mTinyScreenSize[0];
        if (width <= 0) {
            width = PlayerUtils.getScreenWidth(getContext(), false) / 2;
        }

        int height = mTinyScreenSize[1];
        if (height <= 0) {
            height = width * 9 / 16;
        }

        LayoutParams params = new LayoutParams(width, height);
        params.gravity = Gravity.BOTTOM | Gravity.END;
        contentView.addView(mPlayerContainer, params);
        mIsTinyScreen = true;
        setPlayerState(PLAYER_TINY_SCREEN);
    }

    /**
     * 退出小屏
     */
    public void stopTinyScreen() {
        if (!mIsTinyScreen) return;

        ViewGroup contentView = getContentView();
        if (contentView == null) return;
        contentView.removeView(mPlayerContainer);
        LayoutParams params = new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        this.addView(mPlayerContainer, params);

        mIsTinyScreen = false;
        setPlayerState(PLAYER_NORMAL);
    }

    public boolean isTinyScreen() {
        return mIsTinyScreen;
    }

    @Override
    public void onVideoSizeChanged(int videoWidth, int videoHeight) {
        mVideoSize[0] = videoWidth;
        mVideoSize[1] = videoHeight;

        if (mRenderView != null) {
            mRenderView.setScaleType(mCurrentScreenScaleType);
            mRenderView.setVideoSize(videoWidth, videoHeight);
        }
    }

    /**
     * 设置控制器，传null表示移除控制器
     */
    public void setVideoController(@Nullable BaseVideoController mediaController) {
        mPlayerContainer.removeView(mVideoController);
        mVideoController = mediaController;
        if (mediaController != null) {
            mediaController.setMediaPlayer(this);
            LayoutParams params = new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            mPlayerContainer.addView(mVideoController, params);
        }
    }

    /**
     * 设置视频比例
     */
    @Override
    public void setScreenScaleType(int screenScaleType) {
        mCurrentScreenScaleType = screenScaleType;
        if (mRenderView != null) {
            mRenderView.setScaleType(screenScaleType);
        }
    }

    /**
     * 设置镜像旋转，暂不支持SurfaceView
     */
    @Override
    public void setMirrorRotation(boolean enable) {
        if (mRenderView != null) {
            mRenderView.getView().setScaleX(enable ? -1 : 1);
        }
    }

    /**
     * 截图，暂不支持SurfaceView
     */
    @Override
    public Bitmap doScreenShot() {
        if (mRenderView != null) {
            return mRenderView.doScreenShot();
        }
        return null;
    }

    /**
     * 获取视频宽高,其中width: mVideoSize[0], height: mVideoSize[1]
     */
    @Override
    public int[] getVideoSize() {
        return mVideoSize;
    }

    /**
     * 旋转视频画面
     *
     * @param rotation 角度
     */
    @Override
    public void setRotation(float rotation) {
        if (mRenderView != null) {
            mRenderView.setVideoRotation((int) rotation);
        }
    }

    /**
     * 设置小屏的宽高
     *
     * @param tinyScreenSize 其中tinyScreenSize[0]是宽，tinyScreenSize[1]是高
     */
    public void setTinyScreenSize(int[] tinyScreenSize) {
        this.mTinyScreenSize = tinyScreenSize;
    }

    /**
     * 向Controller设置播放状态，用于控制Controller的ui展示
     */
    protected void setPlayState(int playState) {
        mCurrentPlayState = playState;
        if (mVideoController != null) {
            mVideoController.setPlayState(playState);
        }
        if (mOnStateChangeListeners != null) {
            for (OnStateChangeListener l : PlayerUtils.getSnapshot(mOnStateChangeListeners)) {
                if (l != null) {
                    l.onPlayStateChanged(playState);
                }
            }
        }
    }

    /**
     * 向Controller设置播放器状态，包含全屏状态和非全屏状态
     */
    protected void setPlayerState(int playerState) {
        mCurrentPlayerState = playerState;
        if (mVideoController != null) {
            mVideoController.setPlayerState(playerState);
        }
        if (mOnStateChangeListeners != null) {
            for (OnStateChangeListener l : PlayerUtils.getSnapshot(mOnStateChangeListeners)) {
                if (l != null) {
                    l.onPlayerStateChanged(playerState);
                }
            }
        }
    }

    /**
     * 播放状态改变监听器
     */
    public interface OnStateChangeListener {
        void onPlayerStateChanged(int playerState);

        void onPlayStateChanged(int playState);
    }

    /**
     * OnStateChangeListener的空实现。用的时候只需要重写需要的方法
     */
    public static class SimpleOnStateChangeListener implements OnStateChangeListener {
        @Override
        public void onPlayerStateChanged(int playerState) {
        }

        @Override
        public void onPlayStateChanged(int playState) {
        }
    }

    /**
     * 添加一个播放状态监听器，播放状态发生变化时将会调用。
     */
    public void addOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners == null) {
            mOnStateChangeListeners = new ArrayList<>();
        }
        mOnStateChangeListeners.add(listener);
    }

    /**
     * 移除某个播放状态监听
     */
    public void removeOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners != null) {
            mOnStateChangeListeners.remove(listener);
        }
    }

    /**
     * 设置一个播放状态监听器，播放状态发生变化时将会调用，
     * 如果你想同时设置多个监听器，推荐 {@link #addOnStateChangeListener(OnStateChangeListener)}。
     */
    public void setOnStateChangeListener(@NonNull OnStateChangeListener listener) {
        if (mOnStateChangeListeners == null) {
            mOnStateChangeListeners = new ArrayList<>();
        } else {
            mOnStateChangeListeners.clear();
        }
        mOnStateChangeListeners.add(listener);
    }

    /**
     * 移除所有播放状态监听
     */
    public void clearOnStateChangeListeners() {
        if (mOnStateChangeListeners != null) {
            mOnStateChangeListeners.clear();
        }
    }

    /**
     * 改变返回键逻辑，用于activity
     */
    public boolean onBackPressed() {
        return mVideoController != null && mVideoController.onBackPressed();
    }

    @Override
    protected Parcelable onSaveInstanceState() {
        L.d("onSaveInstanceState: " + mCurrentPosition);
        //activity切到后台后可能被系统回收，故在此处进行进度保存
        saveProgress();
        return super.onSaveInstanceState();
    }
}
