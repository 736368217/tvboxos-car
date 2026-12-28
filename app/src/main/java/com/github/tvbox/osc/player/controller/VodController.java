package com.github.tvbox.osc.player.controller;

import android.app.Activity;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Message;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.webkit.WebView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import me.jessyan.autosize.utils.AutoSizeUtils;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.IJKCode;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.car.CarEnhance;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.subtitle.widget.SimpleSubtitleView;
import com.google.android.exoplayer2.ui.SubtitleView;
import com.github.tvbox.osc.ui.adapter.ParseAdapter;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.github.tvbox.osc.ui.dialog.SelectDialog;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.M3u8;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.SystemUsage;
import com.github.tvbox.osc.util.ScreenUtils;
import com.github.tvbox.osc.util.SubtitleHelper;
import com.github.tvbox.osc.util.VideoParseRuler;
import com.github.tvbox.osc.util.thunder.Jianpian;
import com.github.tvbox.osc.util.thunder.Thunder;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.HttpHeaders;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.jetbrains.annotations.NotNull;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xwalk.core.XWalkView;

import java.io.UnsupportedEncodingException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import java.util.Date;
import java.util.Map;
import java.util.Locale;

import com.github.tvbox.osc.player.MyVideoView;
import xyz.doikki.videoplayer.controller.MediaPlayerControl;
import xyz.doikki.videoplayer.player.VideoView;
import xyz.doikki.videoplayer.render.VideoEnhancePreset;
import xyz.doikki.videoplayer.render.VideoEnhanceTiers;

import static xyz.doikki.videoplayer.util.PlayerUtils.stringForTime;
import static xyz.doikki.videoplayer.util.PlayerUtils.safeTimeMs;

public class VodController extends BaseController {
    private static final float PORTRAIT_EPISODE_SWIPE_DP = 80f;
    private static final long PORTRAIT_EPISODE_TITLE_SHOW_MS = 3000L;
    private boolean portraitEpisodeSwipeTriggered;
    private final Runnable portraitEpisodeTitleRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isBottomVisible()) mTopRoot1.setVisibility(GONE);
        }
    };

    public VodController(@NonNull @NotNull Context context) {
        super(context);
        mHandlerCallback = new HandlerCallback() {
            @Override
            public void callback(Message msg) {
                switch (msg.what) {
                    case 1000: { // seek 刷新
                        if (previewMode) {
                            hideAllOverlaysForPreview();
                            break;
                        }
                        mProgressRoot.setVisibility(VISIBLE);
                        break;
                    }
                    case 1001: { // seek 关闭
                        mProgressRoot.setVisibility(GONE);
                        break;
                    }
                    case 1002: { // 显示底部菜单
                        applyShowBottom();
                        break;
                    }
                    case 1003: { // 隐藏底部菜单
                        applyHideBottom();
                        break;
                    }
                    case 1004: { // 设置速度
                        if (isInPlaybackState()) {
                            try {
                                float speed = (float) mPlayerConfig.getDouble("sp");
                                mControlWrapper.setSpeed(speed);
                            } catch (JSONException e) {
                                e.printStackTrace();
                            }
                        } else
                            mHandler.sendEmptyMessageDelayed(1004, 100);
                        break;
                    }
                }
            }
        };
    }

    @Override
    protected boolean isControlBarVisible() {
        return isBottomVisible();
    }

    @Override
    protected boolean isPreviewTapMode() {
        return previewMode;
    }

    @Override
    protected void onGestureSlideStarted() {
        if (isBottomVisible()) {
            hideBottom();
        }
    }

    @Override
    public boolean onDown(MotionEvent e) {
        portraitEpisodeSwipeTriggered = false;
        return super.onDown(e);
    }

    @Override
    public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
        if (isPortraitEpisodeSwipe(e1, e2)) {
            if (!portraitEpisodeSwipeTriggered && Math.abs(e2.getY() - e1.getY()) >= portraitEpisodeSwipeThreshold()) {
                portraitEpisodeSwipeTriggered = true;
                if (listener != null) {
                    if (e2.getY() < e1.getY()) listener.playNext(false);
                    else listener.playPre();
                    showPortraitEpisodeTitle();
                }
            }
            return true;
        }
        return super.onScroll(e1, e2, distanceX, distanceY);
    }

    private boolean isPortraitEpisodeSwipe(MotionEvent e1, MotionEvent e2) {
        if (e1 == null || e2 == null || !canHandleGesture(e1)) return false;
        if (getResources().getConfiguration().orientation != Configuration.ORIENTATION_PORTRAIT) return false;
        return Math.abs(e2.getY() - e1.getY()) > Math.abs(e2.getX() - e1.getX());
    }

    private float portraitEpisodeSwipeThreshold() {
        return getResources().getDisplayMetrics().density * PORTRAIT_EPISODE_SWIPE_DP;
    }

    private void showPortraitEpisodeTitle() {
        if (previewMode || isBottomVisible()) return;
        mHandler.removeCallbacks(portraitEpisodeTitleRunnable);
        mTopRoot1.setVisibility(VISIBLE);
        mHandler.postDelayed(portraitEpisodeTitleRunnable, PORTRAIT_EPISODE_TITLE_SHOW_MS);
    }

    SeekBar mSeekBar;
    TextView mCurrentTime;
    TextView mTotalTime;
    boolean mIsDragging;
    private boolean mSeekBarKeyTracking;
    LinearLayout mProgressRoot;
    TextView mProgressText;
    ImageView mProgressIcon;
    ImageView mLockView;
    LinearLayout mBottomRoot;
    LinearLayout mPlayBtnGroup;
    LinearLayout mTopRoot1;
    LinearLayout mTopRoot2;
    LinearLayout mParseRoot;
    TvRecyclerView mGridParseView;
    TextView mPlayTitle;
    TextView mPlayTitle1;
    TextView mPlayLabel;
    TextView mPlayLoadNetSpeedRightTop;
    TextView mSysUsageRightTop;
    private int mLastCpu = -1, mLastMem = -1, mLastAppCpu = -1;
    TextView mNextBtn;
    TextView mPreBtn;
    TextView mPlayToggleBtn;
    TextView mEpisodeBtn;
    TextView mLineBtn;
    TextView mMoreBtn;
    HorizontalScrollView mPrimaryScroll;
    HorizontalScrollView mMorePanel;
    TextView mLineBadge;
    TextView mStatsChip;
    LinearLayout mStatsDetailRow;
    LinearLayout mBufferingHud;
    TextView mStallSwitchLineBtn;
    View mPausePlayPill;
    private boolean mMoreExpanded = false;
    private boolean mStatsExpanded = false;
    private int mLineCount = 1;
    private String mCurrentLineName = "";
    private int mAudioTrackCount = 0;
    private int mVideoTrackCount = 0;
    private static final long STALL_SWITCH_LINE_DELAY_MS = 10_000L;
    private boolean mIsBufferingState = false;
    private long mBufferingStartMs = 0L;
    private long mPausedOverlayShownAtMs = 0L;
    private int mSeekStartPosition = 0;
    TextView mPlayerScaleBtn;
    TextView mPlayerSpeedBtn;
    TextView mPlayerIJKBtn;
    TextView mPlayerRetry;
    TextView mPlayrefresh;
    TextView mHlsPrefetchBtn;
    public TextView mPlayerTimeStartEndText;
    public TextView mPlayerTimeStartBtn;
    public TextView mPlayerTimeSkipBtn;
    public TextView mPlayerTimeResetBtn;
    TextView mPlayPauseTime;
    TextView mPlayLoadNetSpeed;
    TextView mVideoSize;
    public SimpleSubtitleView mSubtitleView;
    public SimpleSubtitleView mLyricView;
    public SubtitleView mExoSubtitleView;
    TextView mZimuBtn;
    TextView mAudioTrackBtn;
    TextView mVideoTrackBtn;
    public TextView mLandscapePortraitBtn;
    private View backBtn;//返回键
    private boolean isClickBackBtn;
    TextView seekTime; //右上角进度时间显示
    TextView mScreenDisplay; //增加屏显开关
    LinearLayout tv_screen_display; //增加屏显布局
    TextView mCastBtn;
    TextView net_play_speed;
    private MyVideoView mCarVideoView;
    private TextView mCarVideoBtn, mCarSrBtn, mCarInterpBtn;
    private TextView mAudioCompareBtn;
    private TextView mVideoFrameRate;
    private boolean mFpsTickerRunning;
    private boolean showParse;

    LockRunnable lockRunnable = new LockRunnable();
    private boolean isLock = false;
    private boolean previewMode = false;

    /** 详情页小窗单击时回调宿主放大，避免在小窗里弹控制条。 */
    public interface OnPreviewTapListener {
        void onPreviewTap();
    }

    private OnPreviewTapListener previewTapListener;

    public void setOnPreviewTapListener(OnPreviewTapListener listener) {
        this.previewTapListener = listener;
    }
    Handler myHandle;
    Runnable myRunnable;
    int myHandleSeconds = 10000;//闲置多少毫秒秒关闭底栏  默认6秒

    int videoPlayState = 0;
    private final Runnable mFpsTicker = new Runnable() {
        @Override
        public void run() {
            updateFrameRateDisplay();
            if (mFpsTickerRunning) mHandler.postDelayed(this, 1000L);
        }
    };

    private static final java.util.concurrent.ExecutorService SYS_USAGE_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "vod-sys-usage");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicBoolean mSysUsageSampling =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    @SuppressLint("SimpleDateFormat")
    private final SimpleDateFormat mClockFormat = new SimpleDateFormat("HH:mm", Locale.US);
    private final Date mClockDate = new Date();
    private String mLastClockText = "";
    private String mLastSpeedText = "";
    private String mLastVideoSizeText = "";

    private final Runnable myRunnable2 = new Runnable() {
        @SuppressLint("SetTextI18n")
        @Override
        public void run() {
            mClockDate.setTime(System.currentTimeMillis());
            String clockText = mClockFormat.format(mClockDate);
            if (!clockText.equals(mLastClockText)) {
                mLastClockText = clockText;
                mPlayPauseTime.setText(clockText);
            }
            long mSpeed = mControlWrapper == null ? 0L : mControlWrapper.getTcpSpeed();
            // 右上角显示真实字节速率（KB/s、MB/s），不再换算成 bps。
            String speedText = PlayerHelper.getDisplaySpeedBytes(mSpeed, true);
            if (!speedText.equals(mLastSpeedText)) {
                mLastSpeedText = speedText;
                mPlayLoadNetSpeedRightTop.setText(speedText);
                net_play_speed.setText(speedText);
            }
            if (mIsBufferingState && !previewMode && !fragmentTipVisible) {
                if (mBufferingHud != null) mBufferingHud.setVisibility(VISIBLE);
                if (mPlayLoadNetSpeed != null) {
                    mPlayLoadNetSpeed.setText("缓冲中 · " + speedText);
                    mPlayLoadNetSpeed.setVisibility(VISIBLE);
                }
                if (mStallSwitchLineBtn != null) {
                    long stalledMs = mBufferingStartMs > 0L ? (SystemClock.elapsedRealtime() - mBufferingStartMs) : 0L;
                    boolean showSwitchLine = mLineCount > 1 && stalledMs >= STALL_SWITCH_LINE_DELAY_MS;
                    mStallSwitchLineBtn.setVisibility(showSwitchLine ? VISIBLE : GONE);
                }
            }
            // 小窗预览不刷新诊断文本：宽度不够，会互相压字并盖住字幕。
            if (mControlWrapper != null) {
                String videoSizeText = previewMode ? null : buildVideoSizeText(mControlWrapper.getVideoSize());
                if (videoSizeText != null && !videoSizeText.equals(mLastVideoSizeText)) {
                    mLastVideoSizeText = videoSizeText;
                    if (!previewMode) mVideoSize.setText(videoSizeText);
                }
            }
            if (mSysUsageRightTop != null && !previewMode && mStatsExpanded && isBottomVisible()) {
                refreshSystemUsageAsync();
            } else if (mSysUsageRightTop != null && mSysUsageRightTop.getVisibility() != GONE) {
                mSysUsageRightTop.setVisibility(GONE);
            }

            mHandler.postDelayed(this, 1000);
        }
    };
    
    private void showLockView() {
        if (previewMode || getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
            if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT && isLock) {
                isLock = false;
                setLocked(false);
            }
            mHandler.removeCallbacks(lockRunnable);
            if (mLockView != null) {
                mLockView.setVisibility(INVISIBLE);
            }
            return;
        }
        if (mLockView != null) {
            mLockView.setImageResource(isLock ? R.drawable.icon_lock : R.drawable.icon_unlock);
            mLockView.setVisibility(VISIBLE);
        }
        mHandler.removeCallbacks(lockRunnable);
        if (isLock) {
            mHandler.postDelayed(lockRunnable, 3000);
        }
    }

    public void setPreviewMode(boolean previewMode) {
        this.previewMode = previewMode;
        setGestureEnabled(!previewMode);
        setDoubleTapTogglePlayEnabled(!previewMode);
        if (previewMode) {
            hideAllOverlaysForPreview();
        } else {
            mHandler.removeCallbacks(lockRunnable);
            if (mLockView != null) {
                mLockView.setVisibility(INVISIBLE);
            }
            if (!isBottomVisible()) {
                int disPlay = Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE);
                if (mTopRoot2 != null) mTopRoot2.setVisibility(disPlay);
                if (tv_screen_display != null) tv_screen_display.setVisibility(disPlay);
                if (seekTime != null) seekTime.setVisibility(disPlay);
                if (net_play_speed != null) net_play_speed.setVisibility(disPlay);
                if (mPlayPauseTime != null) mPlayPauseTime.setVisibility(disPlay);
            }
        }
        applyDiagnosticsVisibility();
    }

    /**
     * 详情页小窗预览模式下禁止显示任何控制栏、顶部状态栏、返回箭头与暂停遮罩，
     * 避免控件占满小窗画面。退出全屏或任意控制触发都会经由此处彻底收起。
     */
    private void refreshSystemUsageAsync() {
        if (!mSysUsageSampling.compareAndSet(false, true)) return;
        Context ctx = getContext();
        if (ctx == null) {
            mSysUsageSampling.set(false);
            return;
        }
        final Context appCtx = ctx.getApplicationContext();
        SYS_USAGE_EXECUTOR.execute(() -> {
            try {
                int[] usage = SystemUsage.sample(appCtx);
                int cpu = usage != null && usage.length > 0 ? usage[0] : -1;
                int mem = usage != null && usage.length > 1 ? usage[1] : -1;
                int appCpu = SystemUsage.appCpuPercent();
                post(() -> {
                    if (!isAttachedToWindow()) return;
                    mLastCpu = cpu;
                    mLastMem = mem;
                    mLastAppCpu = appCpu;
                    if (mSysUsageRightTop == null || previewMode || !mStatsExpanded || !isBottomVisible()) {
                        if (mSysUsageRightTop != null) mSysUsageRightTop.setVisibility(GONE);
                        return;
                    }
                    String usageText = buildUsageText();
                    if (usageText == null) {
                        mSysUsageRightTop.setVisibility(GONE);
                    } else {
                        mSysUsageRightTop.setText(usageText);
                        mSysUsageRightTop.setTextColor(worstOfLast() >= 90 ? 0xFFFF6B6B : 0xFFFFFFFF);
                        mSysUsageRightTop.setVisibility(VISIBLE);
                    }
                });
            } finally {
                mSysUsageSampling.set(false);
            }
        });
    }

    private void hideAllOverlaysForPreview() {
        if (myHandle != null && myRunnable != null) myHandle.removeCallbacks(myRunnable);
        if (mHandler != null) {
            mHandler.removeMessages(1000);
            mHandler.removeMessages(1002);
            mHandler.removeMessages(1003);
            mHandler.removeCallbacks(lockRunnable);
            mHandler.removeCallbacks(portraitEpisodeTitleRunnable);
        }
        if (mBottomRoot != null) mBottomRoot.setVisibility(GONE);
        if (mMorePanel != null) mMorePanel.setVisibility(GONE);
        mMoreExpanded = false;
        if (mTopRoot1 != null) mTopRoot1.setVisibility(GONE);
        if (mTopRoot2 != null) mTopRoot2.setVisibility(GONE);
        if (mPlayLoadNetSpeedRightTop != null) mPlayLoadNetSpeedRightTop.setVisibility(GONE);
        if (mStatsChip != null) mStatsChip.setVisibility(GONE);
        if (mStatsDetailRow != null) mStatsDetailRow.setVisibility(GONE);
        if (mSysUsageRightTop != null) mSysUsageRightTop.setVisibility(GONE);
        if (mBufferingHud != null) mBufferingHud.setVisibility(GONE);
        if (mPlayLoadNetSpeed != null) mPlayLoadNetSpeed.setVisibility(GONE);
        if (mStallSwitchLineBtn != null) mStallSwitchLineBtn.setVisibility(GONE);
        if (mPlayPauseTime != null) mPlayPauseTime.setVisibility(GONE);
        if (net_play_speed != null) net_play_speed.setVisibility(GONE);
        if (tv_screen_display != null) tv_screen_display.setVisibility(GONE);
        if (seekTime != null) seekTime.setVisibility(GONE);
        if (mProgressRoot != null) mProgressRoot.setVisibility(GONE);
        if (mPlayTitle != null) mPlayTitle.setVisibility(GONE);
        if (backBtn != null) backBtn.setVisibility(INVISIBLE);
        if (isLock) {
            isLock = false;
            setLocked(false);
        }
        if (mLockView != null) mLockView.setVisibility(INVISIBLE);
        mIsDragging = false;
        mSeekBarKeyTracking = false;
        setLoadingVisible(false);
        hidePauseRoot();
    }

    private void applyStatsExpandedVisibility() {
        boolean showTopDetails = !previewMode && isBottomVisible();
        boolean showSysUsage = showTopDetails && mStatsExpanded;
        if (mStatsChip != null) {
            mStatsChip.setSelected(mStatsExpanded);
            mStatsChip.setTextColor(Color.WHITE);
        }
        // 全屏顶栏默认显示「原始 → 超分」分辨率与「片源 → 输出」帧率，不折叠隐藏。
        if (mStatsDetailRow != null) {
            mStatsDetailRow.setVisibility(showTopDetails ? VISIBLE : GONE);
        }
        if (mSysUsageRightTop != null) {
            if (!showSysUsage) {
                mSysUsageRightTop.setVisibility(GONE);
            } else {
                String usageText = buildUsageText();
                if (usageText != null) {
                    mSysUsageRightTop.setText(usageText);
                    mSysUsageRightTop.setTextColor(worstOfLast() >= 90 ? 0xFFFF6B6B : 0xFFFFFFFF);
                    mSysUsageRightTop.setVisibility(VISIBLE);
                } else {
                    mSysUsageRightTop.setVisibility(GONE);
                }
                refreshSystemUsageAsync();
            }
        }
    }

    private void updateMorePanelVisibility() {
        if (mMorePanel != null) {
            mMorePanel.setVisibility(mMoreExpanded ? VISIBLE : GONE);
        }
        if (mMoreBtn != null) {
            mMoreBtn.setSelected(mMoreExpanded);
            mMoreBtn.setText(mMoreExpanded ? "收起" : "更多…");
            mMoreBtn.setTextColor(Color.WHITE);
        }
    }

    private void updatePlayToggleButton() {
        if (mPlayToggleBtn == null) return;
        boolean playing = mControlWrapper != null && mControlWrapper.isPlaying();
        mPlayToggleBtn.setText(playing ? "暂停" : "播放");
        mPlayToggleBtn.setSelected(!playing);
        mPlayToggleBtn.setTextColor(Color.WHITE);
    }

    public void setLineInfo(String lineName, int lineCount) {
        mCurrentLineName = lineName == null ? "" : lineName.trim();
        mLineCount = Math.max(1, lineCount);
        if (mLineBadge != null) {
            if (TextUtils.isEmpty(mCurrentLineName)) {
                mLineBadge.setVisibility(GONE);
            } else {
                mLineBadge.setText(mCurrentLineName);
                mLineBadge.setVisibility(VISIBLE);
            }
        }
        if (mLineBtn != null) {
            mLineBtn.setText(mLineCount > 1 ? "线路(" + mLineCount + ")" : "线路");
        }
    }

    public void setTrackCounts(int audioCount, int videoCount) {
        mAudioTrackCount = Math.max(0, audioCount);
        mVideoTrackCount = Math.max(0, videoCount);
        if (mAudioTrackBtn != null) {
            mAudioTrackBtn.setVisibility(mAudioTrackCount > 1 ? VISIBLE : GONE);
        }
        if (mVideoTrackBtn != null) {
            mVideoTrackBtn.setVisibility(mVideoTrackCount > 1 ? VISIBLE : GONE);
        }
    }

    private void resetAutoHideTimer() {
        if (myHandle == null || myRunnable == null) return;
        myHandle.removeCallbacks(myRunnable);
        if (!previewMode && !mIsDragging && isBottomVisible()) {
            myHandle.postDelayed(myRunnable, myHandleSeconds);
        }
    }

    /**
     * 分辨率 / 帧率 / 占用率三块诊断徽标只在「大画面」显示。
     *
     * <p>详情页小窗只有几百像素宽，而徽标是按 2880 宽设计的：塞进小窗后互相压字，
     * 还会盖住画面和字幕（用户实测截图即如此）。小窗里这些信息既看不清也没意义，
     * 直接隐藏；进入全屏（含详情页全屏预览）后恢复。</p>
     */
    private void applyDiagnosticsVisibility() {
        int visibility = previewMode ? GONE : VISIBLE;
        if (mVideoSize != null) {
            mVideoSize.setVisibility(visibility);
            if (!previewMode && mControlWrapper != null) {
                mVideoSize.setText(buildVideoSizeText(mControlWrapper.getVideoSize()));
            }
        }
        if (mVideoFrameRate != null) mVideoFrameRate.setVisibility(visibility);
        if (previewMode && mSysUsageRightTop != null) mSysUsageRightTop.setVisibility(GONE);
        if (previewMode && mStatsDetailRow != null) mStatsDetailRow.setVisibility(GONE);
    }

    @Override
    public void setMediaPlayer(MediaPlayerControl mediaPlayer) {
        mCarVideoView = mediaPlayer instanceof MyVideoView ? (MyVideoView) mediaPlayer : null;
        super.setMediaPlayer(mediaPlayer);
        updateCarEnhanceButtons();
    }

    /** 播放增强按钮显示当前档位与选中态。 */
    private void updateCarEnhanceButtons() {
        if (mCarVideoBtn != null) {
            int mode = CarEnhance.videoMode();
            boolean enabled = CarEnhance.videoEnhanceEnabled();
            String label = mode == VideoEnhancePreset.ANIME_DARK ? "滤镜·暗光"
                    : mode == VideoEnhancePreset.ANIME_DAY ? "滤镜·日间" : "滤镜关";
            mCarVideoBtn.setText(label);
            mCarVideoBtn.setSelected(enabled);
            mCarVideoBtn.setTextColor(Color.WHITE);
        }
        if (mCarSrBtn != null) {
            boolean boostOn = CarEnhance.videoEnhanceBoostEnabled();
            mCarSrBtn.setText("超分补帧" + (boostOn ? "开" : "关"));
            mCarSrBtn.setSelected(boostOn);
            mCarSrBtn.setTextColor(Color.WHITE);
        }
        if (mCarInterpBtn != null) {
            mCarInterpBtn.setVisibility(GONE);
        }
        updateAudioButtons();
        updateHlsPrefetchButton();
        updateFrameRateDisplay();
    }

    private void updateAudioButtons() {
        if (mAudioCompareBtn != null) {
            boolean audioOn = CarEnhance.audioEnhancementEnabled();
            mAudioCompareBtn.setText("智能音效" + (audioOn ? "开" : "关"));
            mAudioCompareBtn.setSelected(audioOn);
            mAudioCompareBtn.setTextColor(Color.WHITE);
        }
    }

    private static boolean isHlsPrefetchEnabledPref() {
        try {
            Object raw = Hawk.get(HawkConfig.HLS_PREFETCH_ENABLED, true);
            if (raw instanceof Boolean) return (Boolean) raw;
            if ("false".equalsIgnoreCase(String.valueOf(raw))) return false;
        } catch (Throwable ignored) {}
        return true;
    }

    private void updateHlsPrefetchButton() {
        if (mHlsPrefetchBtn != null) {
            boolean enabled = isHlsPrefetchEnabledPref();
            mHlsPrefetchBtn.setText("多路加速" + (enabled ? "开" : "关"));
            mHlsPrefetchBtn.setSelected(enabled);
            mHlsPrefetchBtn.setTextColor(Color.WHITE);
        }
    }

    private void toggleHlsPrefetch() {
        resetAutoHideTimer();
        boolean next = !isHlsPrefetchEnabledPref();
        Hawk.put(HawkConfig.HLS_PREFETCH_ENABLED, next);
        xyz.doikki.videoplayer.exo.ExoMediaSourceHelper.getInstance(getContext())
                .setHlsPrefetchEnabled(next);
        updateHlsPrefetchButton();
        LOG.i("echo-hls-prefetch-toggle enabled=" + next);
        com.github.tvbox.osc.diag.DiagLog.event("hls_prefetch_toggle enabled=" + next);
        CarEnhance.toast(getContext(), next ? "多路加速已开启 · 正在重连" : "多路加速已关闭 · 正在重连");
        com.github.tvbox.osc.util.OkGoHelper.evictMediaConnections(null);
        if (listener != null) {
            listener.replay(false);
        }
        hideBottom();
    }

    private void toggleSmartAudio() {
        resetAutoHideTimer();
        CarEnhance.toggleAudioEnhancement(mCarVideoView);
        updateAudioButtons();
        CarEnhance.toast(getContext(), CarEnhance.audioEnhancementEnabled() ? "智能音效已开启" : "原始声音直通");
    }

    private void updateFrameRateDisplay() {
        if (mVideoFrameRate == null) return;
        // 片源帧率仅读取流元数据/帧 PTS 间隔中位数，绝不用 GL 墙钟到达率替代（防卡顿显示 3 fps）。
        float source = mCarVideoView == null ? 0f : mCarVideoView.getSourceFrameRate();
        float output = mCarVideoView == null ? 0f : mCarVideoView.getRendererOutputFrameRate();
        if (isUsableFrameRate(output)) {
            mVideoFrameRate.setText("片源 " + formatFrameRate(source) + " fps → 输出 "
                    + formatFrameRate(output) + " fps");
        } else {
            mVideoFrameRate.setText("片源 " + formatFrameRate(source) + " fps");
        }
        mVideoFrameRate.setVisibility(previewMode ? GONE : VISIBLE);
    }

    /**
     * 左上角分辨率：原始分辨率；超分真正生效时追加渲染视口的当前分辨率。
     * 只在实际渲染尺寸可用时追加，避免把片源尺寸当成超分输出。
     */
    private String buildVideoSizeText(int[] size) {
        if (size == null || size.length < 2 || size[0] <= 0 || size[1] <= 0) return "--";
        String text = size[0] + " X " + size[1];
        if (previewMode) return text;
        if (mCarVideoView != null && mCarVideoView.hasEnhancedRenderer()
                && mCarVideoView.isSuperResolutionRuntimeActive()) {
            // 直接读它会让左上角「超分 WxH」时有时无。
            String srSize = mCarVideoView.getSrTargetSizeText();
            if (srSize == null) {
                View renderView = mCarVideoView.getRenderViewForDiagnostics();
                if (renderView != null && renderView.getWidth() > 0 && renderView.getHeight() > 0) {
                    srSize = renderView.getWidth() + " X " + renderView.getHeight();
                }
            }
            if (srSize != null) text = text + " → 超分 " + srSize;
        }
        return text;
    }

    /** 右上角徽标文案：只显示能取到的项。 */
    private String buildUsageText() {
        StringBuilder builder = new StringBuilder();
        if (mLastCpu >= 0) builder.append("CPU ").append(mLastCpu).append('%');
        if (mLastAppCpu >= 0) {
            if (builder.length() > 0) builder.append(" · ");
            builder.append("应用 ").append(mLastAppCpu).append('%');
        }
        if (mLastMem >= 0) {
            if (builder.length() > 0) builder.append(" · ");
            builder.append("内存 ").append(mLastMem).append('%');
        }
        if (com.github.tvbox.osc.diag.CabinAudioRecorder.get().isActivelyRecording()) {
            if (builder.length() > 0) builder.append(" · ");
            builder.append("● 录音中");
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    private int worstOfLast() {
        return Math.max(mLastCpu, Math.max(mLastAppCpu, mLastMem));
    }

    /** 播放页单键同时开关超分与补帧（档位在「设置 → 高级设置」中调整）。 */
    private void toggleEnhanceSwitch() {
        boolean enabled = CarEnhance.toggleVideoEnhanceBoost();
        CarEnhance.applyVideo(mCarVideoView);
        updateCarEnhanceButtons();
        if (!enabled) {
            CarEnhance.toast(getContext(), "超分与补帧已关闭");
            return;
        }
        int sr = CarEnhance.srTier();
        int memc = CarEnhance.memcTier();
        CarEnhance.toast(getContext(), "已开启 · 超分Lv" + sr + " / 补帧Lv" + memc);
    }

    /** 滤镜只开放原画、动漫暗光和动漫日间三档。 */
    private void showCarVideoDialog() {
        final int[] filterModes = {
                VideoEnhancePreset.ORIGINAL,
                VideoEnhancePreset.ANIME_DARK,
                VideoEnhancePreset.ANIME_DAY
        };
        final SelectDialog<String> dialog = new SelectDialog<>(mActivity);
        dialog.setTip("滤镜");
        List<String> options = new ArrayList<>();
        for (int mode : filterModes) {
            VideoEnhancePreset preset = VideoEnhancePreset.forMode(mode);
            options.add(preset.name + " · " + preset.description);
        }
        int currentMode = CarEnhance.videoMode();
        int current = 0;
        for (int i = 0; i < filterModes.length; i++) {
            if (filterModes[i] == currentMode) {
                current = i;
                break;
            }
        }
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<String>() {
            @Override
            public void click(String value, int pos) {
                int mode = filterModes[Math.max(0, Math.min(pos, filterModes.length - 1))];
                CarEnhance.setVideoMode(mode);
                CarEnhance.applyVideo(mCarVideoView);
                updateCarEnhanceButtons();
                String state = mCarVideoView == null ? "已保存 · 下次播放生效"
                        : mCarVideoView.isHdrVideo() && mode != VideoEnhancePreset.ORIGINAL
                        ? "HDR 视频 · 调色旁路" : "画面预设已应用";
                CarEnhance.toast(getContext(), state);
                dialog.dismiss();
            }

            @Override
            public String getDisplay(String value) {
                return value;
            }
        }, SelectDialogAdapter.stringDiff, options, current);
        dialog.show();
    }


    private void showSystemStats() {
        if (getContext() == null) return;
        new com.github.tvbox.osc.ui.dialog.SystemStatsDialog(getContext(), this::collectStats).show();
    }

    /** 详情弹窗用的全量运行数据；取不到的项直接不放进列表。 */
    private java.util.List<String[]> collectStats() {
        refreshSystemUsageAsync();
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        addStat(rows, "系统 CPU", mLastCpu >= 0 ? mLastCpu + "%" : null);
        addStat(rows, "应用 CPU", mLastAppCpu >= 0 ? mLastAppCpu + "%" : null);
        addStat(rows, "系统内存", mLastMem >= 0 ? mLastMem + "%" : null);
        int pss = SystemUsage.appMemoryMb(getContext());
        addStat(rows, "应用内存(PSS)", pss >= 0 ? pss + " MB" : null);
        addStat(rows, "Java 堆", SystemUsage.javaHeap());
        int threads = SystemUsage.threads();
        addStat(rows, "线程数", threads >= 0 ? String.valueOf(threads) : null);
        addStat(rows, "开机时长", SystemUsage.uptime());
        if (mCarVideoView != null) {
            float source = mCarVideoView.getSourceFrameRate();
            float output = mCarVideoView.getRendererOutputFrameRate();
            addStat(rows, "片源帧率", isUsableFrameRate(source) ? formatFrameRate(source) + " fps" : null);
            addStat(rows, "输出帧率", isUsableFrameRate(output) ? formatFrameRate(output) + " fps" : null);
            addStat(rows, "渲染器", mCarVideoView.hasEnhancedRenderer() ? "GL 增强" : "原生");
            addStat(rows, "渲染路径", mCarVideoView.getRenderPath());
            long gpuNs = mCarVideoView.getLastFrameGpuNanos();
            addStat(rows, "单帧 GPU", gpuNs > 0 ? (gpuNs / 1000000f) + " ms" : null);
            addStat(rows, "超分", mCarVideoView.hasEnhancedRenderer()
                    ? (mCarVideoView.isSuperResolutionRuntimeActive() ? "生效" : "待帧/关闭") : "不支持");
            addStat(rows, "时域平滑", mCarVideoView.hasEnhancedRenderer()
                    ? (mCarVideoView.isInterpolationRuntimeActive() ? "生效" : "待帧/关闭") : "不支持");
        }
        try {
            int[] size = mControlWrapper.getVideoSize();
            if (size != null && size.length >= 2 && size[0] > 0) {
                addStat(rows, "片源分辨率", size[0] + " X " + size[1]);
            }
        } catch (Throwable ignored) {
        }
        try {
            addStat(rows, "实时速率", PlayerHelper.getDisplaySpeedBytes(mControlWrapper.getTcpSpeed(), true));
        } catch (Throwable ignored) {
        }
        return rows;
    }

    private void addStat(java.util.List<String[]> rows, String label, String value) {
        if (rows == null || label == null || value == null || value.length() == 0) return;
        rows.add(new String[]{label, value});
    }

    private boolean isUsableFrameRate(float frameRate) {
        return frameRate > 0f && !Float.isNaN(frameRate) && !Float.isInfinite(frameRate);
    }

    private String formatFrameRate(float frameRate) {
        if (!isUsableFrameRate(frameRate)) return "--";
        String value = String.format(Locale.US, "%.2f", frameRate);
        while (value.endsWith("0")) value = value.substring(0, value.length() - 1);
        if (value.endsWith(".")) value = value.substring(0, value.length() - 1);
        return value;
    }

    private void startFpsTicker() {
        if (mFpsTickerRunning) return;
        mFpsTickerRunning = true;
        updateFrameRateDisplay();
        mHandler.postDelayed(mFpsTicker, 1000L);
    }

    private void stopFpsTicker() {
        mFpsTickerRunning = false;
        mHandler.removeCallbacks(mFpsTicker);
    }

    protected void initView() {
        super.initView();
        mCurrentTime = findViewById(R.id.curr_time);
        mTotalTime = findViewById(R.id.total_time);
        mPlayTitle = findViewById(R.id.tv_info_name);
        mPlayTitle1 = findViewById(R.id.tv_info_name1);
        mPlayLabel = findViewById(R.id.play_label);
        mPlayLoadNetSpeedRightTop = findViewById(R.id.tv_play_load_net_speed_right_top);
        mSysUsageRightTop = findViewById(R.id.tv_sys_usage_right_top);
        mLineBadge = findViewById(R.id.tv_line_badge);
        mStatsChip = findViewById(R.id.tv_stats_chip);
        mStatsDetailRow = findViewById(R.id.tv_stats_detail_row);
        mBufferingHud = findViewById(R.id.tv_buffering_hud);
        mStallSwitchLineBtn = findViewById(R.id.tv_stall_switch_line);
        mPausePlayPill = findViewById(R.id.tv_pause_play_pill);
        if (mSysUsageRightTop != null) {
            mSysUsageRightTop.setOnClickListener(v -> {
                resetAutoHideTimer();
                showSystemStats();
            });
        }
        if (mStatsChip != null) {
            mStatsChip.setOnClickListener(v -> {
                resetAutoHideTimer();
                mStatsExpanded = !mStatsExpanded;
                applyStatsExpandedVisibility();
            });
            mStatsChip.setOnLongClickListener(v -> {
                resetAutoHideTimer();
                showSystemStats();
                return true;
            });
        }
        if (mLineBadge != null) {
            mLineBadge.setOnClickListener(v -> {
                if (listener != null) listener.showLineDialog();
                hideBottom();
            });
        }
        if (mStallSwitchLineBtn != null) {
            mStallSwitchLineBtn.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (listener != null) listener.switchNextLine();
            });
        }
        if (mPausePlayPill != null) {
            mPausePlayPill.setOnClickListener(v -> {
                if (!previewMode && !isLocked() && isInPlaybackState()
                        && com.github.tvbox.osc.car.PlaybackTouchPolicy.isPausePillClickAllowed(
                                mPausedOverlayShownAtMs, android.os.SystemClock.uptimeMillis())) {
                    togglePlay();
                }
            });
            installCarButtonTouch(mPausePlayPill, false);
        }
        mSeekBar = findViewById(R.id.seekBar);
        CircleThumbDrawable seekThumb = new CircleThumbDrawable(getContext());
        mSeekBar.setThumb(seekThumb);
        mSeekBar.setThumbOffset(seekThumb.getIntrinsicWidth() / 2);
        installDampedSeekBarTouch(mSeekBar);
        mProgressRoot = findViewById(R.id.tv_progress_container);
        mProgressIcon = findViewById(R.id.tv_progress_icon);
        mProgressText = findViewById(R.id.tv_progress_text);
        mBottomRoot = findViewById(R.id.bottom_container);
        mTopRoot1 = findViewById(R.id.tv_top_l_container);
        mTopRoot2 = findViewById(R.id.tv_top_r_container);
        mPlayBtnGroup = findViewById(R.id.play_btn_group);
        if (mPlayBtnGroup != null) {
            // 远端 spider.jar 可能动态向 play_btn_group 注入「弹幕搜索」等按钮：
            // 1. 凡包含「弹幕」字样的注入按钮一律隐藏并移除（用户明确要求删除「弹幕搜索」）；
            // 2. 其他合法注入按钮保持车机 44mm 胶囊样式。
            mPlayBtnGroup.setOnHierarchyChangeListener(new android.view.ViewGroup.OnHierarchyChangeListener() {
                @Override
                public void onChildViewAdded(View parent, View child) {
                    if (isDanmakuInjected(child)) {
                        removeDanmakuChild(parent, child);
                        return;
                    }
                    // 部分远端 spider 先 addView 再 setText("弹幕搜索")，或套在 ViewGroup 容器内，延后一帧再校验一次
                    child.post(() -> {
                        if (isDanmakuInjected(child)) {
                            removeDanmakuChild(parent, child);
                        }
                    });
                    if (child instanceof TextView) {
                        TextView tv = (TextView) child;
                        int h = AutoSizeUtils.mm2px(getContext(), 44);
                        int padX = getResources().getDimensionPixelSize(R.dimen.vs_18);
                        int gap = getResources().getDimensionPixelSize(R.dimen.vs_10);
                        android.view.ViewGroup.LayoutParams rawLp = tv.getLayoutParams();
                        LinearLayout.LayoutParams lp = rawLp instanceof LinearLayout.LayoutParams
                                ? (LinearLayout.LayoutParams) rawLp
                                : new LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, h);
                        lp.height = h;
                        lp.gravity = android.view.Gravity.CENTER_VERTICAL;
                        lp.setMarginStart(0);
                        lp.setMarginEnd(gap);
                        lp.leftMargin = 0;
                        lp.rightMargin = gap;
                        tv.setLayoutParams(lp);
                        tv.setGravity(android.view.Gravity.CENTER);
                        tv.setPadding(padX, 0, padX, 0);
                        tv.setSingleLine(true);
                        tv.setBackgroundResource(R.drawable.button_player_pill);
                        tv.setTextColor(Color.WHITE);
                        tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, getResources().getDimension(R.dimen.ts_20));
                    }
                }

                @Override
                public void onChildViewRemoved(View parent, View child) {
                }
            });
        }
        mPrimaryScroll = findViewById(R.id.play_primary_scroll);
        mMorePanel = findViewById(R.id.play_more_panel);
        mPlayToggleBtn = findViewById(R.id.play_toggle);
        mEpisodeBtn = findViewById(R.id.play_episode);
        mLineBtn = findViewById(R.id.play_line);
        mMoreBtn = findViewById(R.id.play_more);
        tv_screen_display = findViewById(R.id.tv_screen_display);
        net_play_speed = findViewById(R.id.net_play_speed);
        mParseRoot = findViewById(R.id.parse_root);
        mGridParseView = findViewById(R.id.mGridParseView);
        mPlayerRetry = findViewById(R.id.play_retry);
        mPlayrefresh = findViewById(R.id.play_refresh);
        mNextBtn = findViewById(R.id.play_next);
        mPreBtn = findViewById(R.id.play_pre);
        mPlayerScaleBtn = findViewById(R.id.play_scale);
        mPlayerSpeedBtn = findViewById(R.id.play_speed);
        mPlayerIJKBtn = findViewById(R.id.play_ijk);
        mPlayerTimeStartEndText = findViewById(R.id.play_time_start_end_text);
        mPlayerTimeStartBtn = findViewById(R.id.play_time_start);
        mPlayerTimeSkipBtn = findViewById(R.id.play_time_end);
        mPlayerTimeResetBtn = findViewById(R.id.play_time_reset);
        mPlayPauseTime = findViewById(R.id.tv_sys_time);
        mPlayLoadNetSpeed = findViewById(R.id.tv_play_load_net_speed);
        mVideoSize = findViewById(R.id.tv_videosize);
        mVideoFrameRate = findViewById(R.id.tv_framerate);
        mCarVideoBtn = findViewById(R.id.play_car_video);
        mCarSrBtn = findViewById(R.id.play_car_sr);
        mCarInterpBtn = findViewById(R.id.play_car_interp);
        mAudioCompareBtn = findViewById(R.id.play_audio_compare);
        mAudioCompareBtn.setOnClickListener(v -> toggleSmartAudio());
        mHlsPrefetchBtn = findViewById(R.id.play_hls_prefetch);
        if (mHlsPrefetchBtn != null) {
            mHlsPrefetchBtn.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                toggleHlsPrefetch();
            });
        }
        if (mPlayToggleBtn != null) {
            mPlayToggleBtn.setOnClickListener(v -> {
                resetAutoHideTimer();
                if (isInPlaybackState()) {
                    togglePlay();
                    updatePlayToggleButton();
                }
            });
        }
        if (mEpisodeBtn != null) {
            mEpisodeBtn.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (listener != null) listener.showEpisodeDialog();
                hideBottom();
            });
        }
        if (mLineBtn != null) {
            mLineBtn.setOnClickListener(v -> {
                FastClickCheckUtil.check(v);
                if (listener != null) listener.showLineDialog();
                hideBottom();
            });
        }
        if (mMoreBtn != null) {
            mMoreBtn.setOnClickListener(v -> {
                resetAutoHideTimer();
                mMoreExpanded = !mMoreExpanded;
                updateMorePanelVisibility();
            });
        }
        installCarButtonTouch(mPlayToggleBtn, true);
        installCarButtonTouch(mPreBtn, true);
        installCarButtonTouch(mNextBtn, true);
        installCarButtonTouch(mEpisodeBtn, true);
        installCarButtonTouch(mLineBtn, true);
        installCarButtonTouch(mPlayerSpeedBtn, true);
        installCarButtonTouch(mAudioCompareBtn, true);
        installCarButtonTouch(mHlsPrefetchBtn, true);
        installCarButtonTouch(mPlayrefresh, true);
        installCarButtonTouch(mMoreBtn, true);
        installCarButtonTouch(mCarVideoBtn, true);
        installCarButtonTouch(mCarSrBtn, true);
        installCarButtonTouch(mPlayerScaleBtn, true);
        installCarButtonTouch(mPlayerTimeStartBtn, true);
        installCarButtonTouch(mPlayerTimeSkipBtn, true);
        installCarButtonTouch(mPlayerTimeResetBtn, true);
        installCarButtonTouch(mPlayerRetry, true);
        installCarButtonTouch(mZimuBtn, true);
        installCarButtonTouch(mScreenDisplay, true);
        OnTouchListener resetTimerOnTouch = (v, event) -> {
            resetAutoHideTimer();
            return false;
        };
        if (mBottomRoot != null) mBottomRoot.setOnTouchListener(resetTimerOnTouch);
        if (mPrimaryScroll != null) mPrimaryScroll.setOnTouchListener(resetTimerOnTouch);
        if (mMorePanel != null) mMorePanel.setOnTouchListener(resetTimerOnTouch);
        mCarVideoBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                resetAutoHideTimer();
                FastClickCheckUtil.check(v);
                showCarVideoDialog();
            }
        });
        mCarSrBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                resetAutoHideTimer();
                FastClickCheckUtil.check(v);
                toggleEnhanceSwitch();
            }
        });
        if (mCarInterpBtn != null) {
            mCarInterpBtn.setVisibility(GONE);
        }
        updateCarEnhanceButtons();
        mSubtitleView = findViewById(R.id.subtitle_view);
        mLyricView = findViewById(R.id.lyric_view);
        mExoSubtitleView = findViewById(R.id.exo_subtitle_view);
        mZimuBtn = findViewById(R.id.zimu_select);
        mAudioTrackBtn = findViewById(R.id.audio_track_select);
        mVideoTrackBtn = findViewById(R.id.video_track_select);
        mLandscapePortraitBtn = findViewById(R.id.landscape_portrait);
        backBtn = findViewById(R.id.tv_back);
        seekTime = findViewById(R.id.tv_seek_time);
        mScreenDisplay = findViewById(R.id.screen_display);
        mCastBtn = findViewById(R.id.play_cast);
        backBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
                    setLandscapePortrait();
                    hideBottom();
                    return;
                }
                if (getContext() instanceof Activity) {
                    isClickBackBtn = true;
                    ((Activity) getContext()).onBackPressed();
                }
            }
        });
        installCarButtonTouch(backBtn, false);
        mLockView = findViewById(R.id.tv_lock);
        mLockView.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                isLock = !isLock;
                setLocked(isLock);
                mLockView.setImageResource(isLock ? R.drawable.icon_lock : R.drawable.icon_unlock);
                if (isLock) {
                    hideBottom();
                }
                showLockView();
            }
        });
        installCarButtonTouch(mLockView, false);
        View rootView = findViewById(R.id.rootView);
        rootView.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (previewMode) {
                    return false;
                }
                if (isLock) {
                    if (event.getAction() == MotionEvent.ACTION_UP) {
                        showLockView();
                    }
                }
                return isLock;
            }
        });

        initSubtitleInfo();

        myHandle = new Handler();
        myRunnable = new Runnable() {
            @Override
            public void run() {
                hideBottom();
            }
        };

        mPlayPauseTime.post(new Runnable() {
            @Override
            public void run() {
                mHandler.post(myRunnable2);
            }
        });

        mGridParseView.setLayoutManager(new V7LinearLayoutManager(getContext(), 0, false));
        ParseAdapter parseAdapter = new ParseAdapter();
        parseAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                ParseBean parseBean = parseAdapter.getItem(position);
                // 当前默认解析需要刷新
                int currentDefault = parseAdapter.getData().indexOf(ApiConfig.get().getDefaultParse());
                parseAdapter.notifyItemChanged(currentDefault);
                ApiConfig.get().setDefaultParse(parseBean);
                parseAdapter.notifyItemChanged(position);
                listener.changeParse(parseBean);
                hideBottom();
            }
        });
        mGridParseView.setAdapter(parseAdapter);
        parseAdapter.setNewData(ApiConfig.get().getParseBeanList());

        mSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }

                updateSeekBarTime(progress);
                if (mControlWrapper != null) {
                    int duration = safeTimeMs(mControlWrapper.getDuration());
                    int target = safeTimeMs(getSeekBarPosition(progress));
                    updateSeekUI(mSeekStartPosition, target, duration);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                beginSeekBarTracking();
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                finishSeekBarTracking();
            }
        });
        mSeekBar.setOnHoverListener(new OnHoverListener() {
            @Override
            public boolean onHover(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_HOVER_ENTER:
                        keepSeekBarActive();
                        v.setSelected(true);
                        v.refreshDrawableState();
                        v.jumpDrawablesToCurrentState();
                        v.invalidate();
                        break;
                    case MotionEvent.ACTION_HOVER_MOVE:
                        keepSeekBarActive();
                        break;
                    case MotionEvent.ACTION_HOVER_EXIT:
                        v.setSelected(false);
                        v.refreshDrawableState();
                        v.jumpDrawablesToCurrentState();
                        v.invalidate();
                        break;
                }
                return false;
            }
        });
        mSeekBar.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    boolean hasParse = mParseRoot.getVisibility() == VISIBLE && mGridParseView.getAdapter() != null && mGridParseView.getAdapter().getItemCount() > 0;
                    mSeekBar.setNextFocusUpId(hasParse ? R.id.mGridParseView : R.id.play_next);
                    keepSeekBarActive();
                    v.setSelected(true);
                    v.refreshDrawableState();
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                } else {
                    v.setSelected(false);
                    v.refreshDrawableState();
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    if (mSeekBarKeyTracking) {
                        finishSeekBarTracking();
                    }
                }
            }
        });
        mSeekBar.setOnKeyListener(new OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
                    return false;
                }
                if (!isInPlaybackState()) {
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    beginSeekBarTracking();
                    mSeekBarKeyTracking = true;
                    v.setSelected(true);
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    moveSeekBarByKey(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    return true;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    v.setSelected(v.hasFocus());
                    v.jumpDrawablesToCurrentState();
                    v.invalidate();
                    if (mSeekBarKeyTracking) {
                        finishSeekBarTracking();
                    }
                    return true;
                }
                return true;
            }
        });
        mSeekBar.setOnGenericMotionListener(new OnGenericMotionListener() {
            @Override
            public boolean onGenericMotion(View v, MotionEvent event) {
                if (event.getAction() != MotionEvent.ACTION_SCROLL || !isInPlaybackState()) {
                    return false;
                }
                float scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (scroll == 0) {
                    scroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                }
                if (scroll == 0) {
                    return false;
                }
                beginSeekBarTracking();
                moveSeekBarByKey(scroll > 0 ? 1 : -1);
                finishSeekBarTracking();
                return true;
            }
        });
        mPlayerRetry.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                listener.replay(true);
                hideBottom();
            }
        });
        mPlayrefresh.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                com.github.tvbox.osc.util.OkGoHelper.evictMediaConnections(null);
                listener.replay(false);
                hideBottom();
            }
        });
        mNextBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                listener.playNext(false);
                hideBottom();
            }
        });
        setOnTvLongClickListener(mNextBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                FastClickCheckUtil.check(view);
                listener.showEpisodeDialog();
                hideBottom();
                return true;
            }
        });
        mPreBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                listener.playPre();
                hideBottom();
            }
        });
        setOnTvLongClickListener(mPreBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                FastClickCheckUtil.check(view);
                listener.showEpisodeDialog();
                hideBottom();
                return true;
            }
        });
        mPlayerScaleBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                showScaleDialog();
            }
        });
        setOnTvLongClickListener(mPlayerScaleBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                resetAutoHideTimer();
                FastClickCheckUtil.check(view);
                try {
                    mPlayerConfig.put("sc", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    mControlWrapper.setScreenScaleType(0);
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerSpeedBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                showSpeedDialog();
            }
        });

        setOnTvLongClickListener(mPlayerSpeedBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                resetAutoHideTimer();
                FastClickCheckUtil.check(view);
                try {
                    mPlayerConfig.put("sp", 1.0f);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    mControlWrapper.setSpeed(1.0f);
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerIJKBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                try {
                    String ijk = mPlayerConfig.getString("ijk");
                    List<IJKCode> codecs = ApiConfig.get().getIjkCodes();
                    for (int i = 0; i < codecs.size(); i++) {
                        if (ijk.equals(codecs.get(i).getName())) {
                            if (i >= codecs.size() - 1)
                                ijk = codecs.get(0).getName();
                            else {
                                ijk = codecs.get(i + 1).getName();
                            }
                            break;
                        }
                    }
                    mPlayerConfig.put("ijk", ijk);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    listener.replay(false);
                    hideBottom();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
//        增加播放页面片头片尾时间重置
        mPlayerTimeResetBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                resetAutoHideTimer();
                try {
                    mPlayerConfig.put("et", 0);
                    mPlayerConfig.put("st", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    Toast.makeText(getContext(), "片头片尾已重置", Toast.LENGTH_SHORT).show();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        mPlayerTimeStartBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                try {
                    int current = safeTimeMs(mControlWrapper.getCurrentPosition());
                    int duration = safeTimeMs(mControlWrapper.getDuration());
                    if (duration <= 0 || current > duration / 2) {
                        Toast.makeText(getContext(), "请在前半段设置片头", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    mPlayerConfig.put("st", current / 1000);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    Toast.makeText(getContext(), "已设片头 " + stringForTime(current), Toast.LENGTH_SHORT).show();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        setOnTvLongClickListener(mPlayerTimeStartBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                resetAutoHideTimer();
                try {
                    mPlayerConfig.put("st", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mPlayerTimeSkipBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                try {
                    int current = safeTimeMs(mControlWrapper.getCurrentPosition());
                    int duration = safeTimeMs(mControlWrapper.getDuration());
                    if (duration <= 0 || current < duration / 2) {
                        Toast.makeText(getContext(), "请在后半段设置片尾", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    mPlayerConfig.put("et", (duration - current) / 1000);
                    skipEnd = false;
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                    Toast.makeText(getContext(), "已设片尾 " + stringForTime(duration - current), Toast.LENGTH_SHORT).show();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
            }
        });
        setOnTvLongClickListener(mPlayerTimeSkipBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                resetAutoHideTimer();
                try {
                    mPlayerConfig.put("et", 0);
                    updatePlayerCfgView();
                    listener.updatePlayerCfg();
                } catch (JSONException e) {
                    e.printStackTrace();
                }
                return true;
            }
        });
        mZimuBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.selectSubtitle();
                hideBottom();
            }
        });
        setOnTvLongClickListener(mZimuBtn, new OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                mSubtitleView.setVisibility(View.GONE);
                mSubtitleView.destroy();
                mSubtitleView.clearSubtitleCache();
                mSubtitleView.isInternal = false;
                mLyricView.setVisibility(View.GONE);
                mLyricView.destroy();
                mLyricView.clearSubtitleCache();
                mExoSubtitleView.setVisibility(View.GONE);
                hideBottom();
                Toast.makeText(getContext(), "字幕已关闭", Toast.LENGTH_SHORT).show();
                return true;
            }
        });
        mAudioTrackBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.selectAudioTrack();
                hideBottom();
            }
        });
        mVideoTrackBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                listener.selectVideoTrack();
                hideBottom();
            }
        });
        mLandscapePortraitBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                FastClickCheckUtil.check(view);
                setLandscapePortrait();
                hideBottom();
            }
        });
        //屏显
        int disPlay = Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE);
        mTopRoot2.setVisibility(disPlay);
        tv_screen_display.setVisibility(disPlay);
        seekTime.setVisibility(disPlay);
        net_play_speed.setVisibility(disPlay);
        mPlayPauseTime.setVisibility(disPlay);
        mScreenDisplay.setSelected(disPlay == VISIBLE);
        mScreenDisplay.setTextColor(Color.WHITE);
        mScreenDisplay.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                int disPlay = (Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE) == VISIBLE) ? GONE : VISIBLE;
                tv_screen_display.setVisibility(disPlay);
                seekTime.setVisibility(disPlay);
                net_play_speed.setVisibility(disPlay);
                if (disPlay == VISIBLE) mPlayPauseTime.setVisibility(disPlay);
                Hawk.put(HawkConfig.SCREEN_DISPLAY, disPlay);
                mScreenDisplay.setSelected(disPlay == VISIBLE);
                mScreenDisplay.setTextColor(disPlay == VISIBLE ? getResources().getColor(R.color.color_02F8E1) : Color.WHITE);
                hideBottom();
            }
        });
        mCastBtn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View view) {
                resetAutoHideTimer();
                if (listener != null) listener.clickCast();
            }
        });
        // B01 车机隐藏投屏与 IJK 硬解按钮
        mCastBtn.setVisibility(GONE);
        mPlayerIJKBtn.setVisibility(GONE);
        if (mPlayToggleBtn != null && mMoreBtn != null) {
            mMoreBtn.setNextFocusRightId(R.id.play_toggle);
            mPlayToggleBtn.setNextFocusLeftId(R.id.play_more);
            mPlayToggleBtn.setNextFocusRightId(R.id.play_pre);
            mPreBtn.setNextFocusLeftId(R.id.play_toggle);
            mPreBtn.setNextFocusRightId(R.id.play_next);
            mNextBtn.setNextFocusLeftId(R.id.play_pre);
        }
    }

    private void showScaleDialog() {
        try {
            int scaleType = mPlayerConfig.getInt("sc");
            ArrayList<Integer> scales = new ArrayList<>();
            for (int i = 0; i <= 5; i++) scales.add(i);
            SelectDialog<Integer> dialog = new SelectDialog<>(mActivity);
            dialog.setTip("请选择画面尺寸");
            dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<Integer>() {
                @Override
                public void click(Integer value, int pos) {
                    try {
                        dialog.cancel();
                        mPlayerConfig.put("sc", value);
                        updatePlayerCfgView();
                        listener.updatePlayerCfg();
                        mControlWrapper.setScreenScaleType(value);
                    } catch (JSONException e) {
                        e.printStackTrace();
                    }
                }

                @Override
                public String getDisplay(Integer value) {
                    return PlayerHelper.getScaleName(value);
                }
            }, new DiffUtil.ItemCallback<Integer>() {
                @Override
                public boolean areItemsTheSame(@NonNull @NotNull Integer oldItem, @NonNull @NotNull Integer newItem) {
                    return oldItem.intValue() == newItem.intValue();
                }

                @Override
                public boolean areContentsTheSame(@NonNull @NotNull Integer oldItem, @NonNull @NotNull Integer newItem) {
                    return oldItem.intValue() == newItem.intValue();
                }
            }, scales, scaleType);
            dialog.show();
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    private void showSpeedDialog() {
        try {
            float speed = (float) mPlayerConfig.getDouble("sp");
            ArrayList<Float> speeds = new ArrayList<>();
            float[] speedOptions = {0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.25f, 2.5f, 3.0f};
            for (float value : speedOptions) speeds.add(value);
            int defaultPos = speeds.indexOf(speed);
            SelectDialog<Float> dialog = new SelectDialog<>(mActivity);
            dialog.setTip("请选择播放倍速");
            dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<Float>() {
                @Override
                public void click(Float value, int pos) {
                    try {
                        dialog.cancel();
                        mPlayerConfig.put("sp", value);
                        updatePlayerCfgView();
                        listener.updatePlayerCfg();
                        mControlWrapper.setSpeed(value);
                    } catch (JSONException e) {
                        e.printStackTrace();
                    }
                }

                @Override
                public String getDisplay(Float value) {
                    return value + "x";
                }
            }, new DiffUtil.ItemCallback<Float>() {
                @Override
                public boolean areItemsTheSame(@NonNull @NotNull Float oldItem, @NonNull @NotNull Float newItem) {
                    return oldItem.equals(newItem);
                }

                @Override
                public boolean areContentsTheSame(@NonNull @NotNull Float oldItem, @NonNull @NotNull Float newItem) {
                    return oldItem.equals(newItem);
                }
            }, speeds, defaultPos < 0 ? 1 : defaultPos);
            dialog.show();
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    private void hideLiveAboutBtn() {
        if (mControlWrapper != null && mControlWrapper.getDuration() == 0) {
            mPlayerSpeedBtn.setVisibility(GONE);
            mPlayerTimeStartEndText.setVisibility(GONE);
            mPlayerTimeStartBtn.setVisibility(GONE);
            mPlayerTimeSkipBtn.setVisibility(GONE);
            mPlayerTimeResetBtn.setVisibility(GONE);
        } else {
            mPlayerSpeedBtn.setVisibility(View.VISIBLE);
            mPlayerTimeStartEndText.setVisibility(GONE);
            mPlayerTimeStartBtn.setVisibility(View.VISIBLE);
            mPlayerTimeSkipBtn.setVisibility(View.VISIBLE);
            mPlayerTimeResetBtn.setVisibility(View.VISIBLE);
        }
    }

    public void initLandscapePortraitBtnInfo() {
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        if (mCurrentTime != null) mCurrentTime.setVisibility(isPortrait ? GONE : VISIBLE);
        if (mTotalTime != null) mTotalTime.setVisibility(isPortrait ? GONE : VISIBLE);
        if (isPortrait) {
            if (backBtn != null) backBtn.setVisibility(INVISIBLE);
            if (mLockView != null) mLockView.setVisibility(INVISIBLE);
        }
        updatePortraitMenu(isPortrait);

        if (mLandscapePortraitBtn == null) return;
        boolean showButton = false;
        if (mControlWrapper != null && mActivity != null && !ScreenUtils.isTv(mActivity)) {
            int[] videoSize = mControlWrapper.getVideoSize();
            int width = videoSize[0];
            int height = videoSize[1];
            long duration = safeTimeMs(mControlWrapper.getDuration());
            boolean shortVideo = duration > 0 && duration < 12 * 60 * 1000L;
            showButton = width > 0 && height > 0 && (width <= height || shortVideo) && ScreenUtils.getSqrt(mActivity) < 10.0;
        }
        mLandscapePortraitBtn.setVisibility(showButton ? VISIBLE : GONE);
        if (showButton) mLandscapePortraitBtn.setText(isPortrait ? "横屏" : "竖屏");
    }

    private void updatePortraitMenu(boolean isPortrait) {
        if (isPortrait) {
            mParseRoot.setVisibility(GONE);
            mPlayLabel.setVisibility(GONE);
            mPlayrefresh.setVisibility(GONE);
            mPlayerScaleBtn.setVisibility(GONE);
            mPlayerIJKBtn.setVisibility(GONE);
            mPlayerTimeStartEndText.setVisibility(GONE);
            mPlayerTimeStartBtn.setVisibility(GONE);
            mPlayerTimeSkipBtn.setVisibility(GONE);
            mPlayerTimeResetBtn.setVisibility(GONE);
            mCastBtn.setVisibility(GONE);
            mZimuBtn.setVisibility(GONE);
            mAudioTrackBtn.setVisibility(GONE);
            mVideoTrackBtn.setVisibility(GONE);
            mScreenDisplay.setVisibility(GONE);
            return;
        }

        mParseRoot.setVisibility(showParse ? VISIBLE : GONE);
        mPlayrefresh.setVisibility(VISIBLE);
        mPlayerScaleBtn.setVisibility(VISIBLE);
        mPlayerTimeStartEndText.setVisibility(GONE);
        mPlayerTimeStartBtn.setVisibility(VISIBLE);
        mPlayerTimeSkipBtn.setVisibility(VISIBLE);
        mPlayerTimeResetBtn.setVisibility(VISIBLE);
        mZimuBtn.setVisibility(VISIBLE);
        mScreenDisplay.setVisibility(VISIBLE);
        mCastBtn.setVisibility(GONE);
        mPlayerIJKBtn.setVisibility(GONE);
        if (mPlayerConfig != null) updatePlayerCfgView();
    }

    void setLandscapePortrait() {
        if (mActivity == null) return;
        if (mActivity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT) {
            mLandscapePortraitBtn.setText("竖屏");
            mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            mLandscapePortraitBtn.setText("横屏");
            mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        initLandscapePortraitBtnInfo();
    }

    void initSubtitleInfo() {
        int subtitleTextSize = SubtitleHelper.getTextSize(mActivity);
        mSubtitleView.setTextSize(subtitleTextSize);
    }

    @Override
    protected int getLayoutId() {
        return R.layout.player_vod_control_view;
    }

    public void showParse(boolean userJxList) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            post(() -> showParse(userJxList));
            return;
        }
        showParse = userJxList;
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        if (mParseRoot != null) {
            mParseRoot.setVisibility(showParse && !isPortrait ? VISIBLE : GONE);
        }
    }

    private JSONObject mPlayerConfig = null;

    public void setPlayerConfig(JSONObject playerCfg) {
        this.mPlayerConfig = playerCfg;
        updatePlayerCfgView();
    }

    void updatePlayerCfgView() {
        try {
            int scaleType = mPlayerConfig.getInt("sc");
            double speed = mPlayerConfig.getDouble("sp");
            int start = mPlayerConfig.getInt("st");
            int end = mPlayerConfig.getInt("et");
            mPlayerScaleBtn.setText(PlayerHelper.getScaleName(scaleType));
            mPlayerScaleBtn.setSelected(scaleType != 0);
            mPlayerScaleBtn.setTextColor(Color.WHITE);
            mPlayerIJKBtn.setVisibility(GONE);
            mPlayerSpeedBtn.setText(speed + "x");
            boolean speedModified = Math.abs(speed - 1.0) > 0.01;
            mPlayerSpeedBtn.setSelected(speedModified);
            mPlayerSpeedBtn.setTextColor(Color.WHITE);
            mPlayerTimeStartBtn.setText(start == 0 ? "片头" : "片头 " + stringForTime(start * 1000));
            mPlayerTimeStartBtn.setSelected(start > 0);
            mPlayerTimeStartBtn.setTextColor(Color.WHITE);
            mPlayerTimeSkipBtn.setText(end == 0 ? "片尾" : "片尾 " + stringForTime(end * 1000));
            mPlayerTimeSkipBtn.setSelected(end > 0);
            mPlayerTimeSkipBtn.setTextColor(Color.WHITE);
            mAudioTrackBtn.setVisibility(mAudioTrackCount > 1 ? VISIBLE : GONE);
            mVideoTrackBtn.setVisibility(mVideoTrackCount > 1 ? VISIBLE : GONE);
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }


    public void setTitle(String playTitleInfo) {
        mPlayTitle.setText(playTitleInfo);
        mPlayTitle1.setText(playTitleInfo);
    }

    public void resetSpeed() {
        skipEnd = true;
        mHandler.removeMessages(1004);
        mHandler.sendEmptyMessageDelayed(1004, 100);
    }

    public interface VodControlListener {
        void playNext(boolean rmProgress);

        void playPre();

        void showEpisodeDialog();

        void showLineDialog();

        void switchNextLine();

        void prepared();

        void changeParse(ParseBean pb);

        void updatePlayerCfg();

        void replay(boolean replay);

        void errReplay();

        void selectSubtitle();

        void selectAudioTrack();

        void selectVideoTrack();


        void startPlayUrl(String url, HashMap<String, String> headers);

        void onM3u8ProxyUrl(String proxyUrl, String sourceUrl);

        void clickCast();

        void setAllowSwitchPlayer(boolean isAllow);
    }

    public void setListener(VodControlListener listener) {
        this.listener = listener;
    }

    private VodControlListener listener;

    private boolean skipEnd = true;

    private void keepSeekBarActive() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        if (myHandle != null && myRunnable != null) {
            myHandle.removeCallbacks(myRunnable);
            myHandle.postDelayed(myRunnable, myHandleSeconds);
        }
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (mBottomRoot != null && mBottomRoot.getVisibility() != VISIBLE) {
            mHandler.sendEmptyMessage(1002);
        }
    }

    private void beginSeekBarTracking() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        if (myHandle != null && myRunnable != null) {
            myHandle.removeCallbacks(myRunnable);
        }
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (mBottomRoot != null && mBottomRoot.getVisibility() != VISIBLE) {
            mHandler.sendEmptyMessage(1002);
        }
        if (mIsDragging) {
            return;
        }
        mIsDragging = true;
        mSeekStartPosition = mControlWrapper == null ? 0 : safeTimeMs(mControlWrapper.getCurrentPosition());
        mControlWrapper.stopProgress();
        mControlWrapper.stopFadeOut();
    }

    private void finishSeekBarTracking() {
        long newPosition = mControlWrapper == null ? 0L : getSeekBarPosition(mSeekBar.getProgress());
        if (mControlWrapper != null) {
            mControlWrapper.seekTo(newPosition);
        }
        mIsDragging = false;
        mSeekBarKeyTracking = false;
        mHandler.removeMessages(1001);
        mHandler.sendEmptyMessageDelayed(1001, 400);
        if (mControlWrapper != null) {
            mControlWrapper.startProgress();
            mControlWrapper.startFadeOut();
        }
        resetAutoHideTimer();
    }

    private long getSeekBarPosition(int progress) {
        long duration = safeTimeMs(mControlWrapper.getDuration());
        int max = mSeekBar == null ? 0 : mSeekBar.getMax();
        if (duration <= 0 || max <= 0) {
            return 0;
        }
        return (duration * progress) / max;
    }

    private void updateSeekBarTime(int progress) {
        long newPosition = getSeekBarPosition(progress);
        if (mCurrentTime != null) {
            mCurrentTime.setText(stringForTime(safeTimeMs(newPosition)));
        }
    }

    /**
     * 车机按钮宽容点击与防连击去抖：
     * 1) 允许手指在按钮边界外 48px 内抖动仍正常触发点击（防止车内颠簸取消按钮点击）；
     * 2) 处于横向滚动栏内且水平拖动 >72px 时让位于滚动；
     * 3) 350ms 防抖避免颠簸双击导致暂停后瞬间续播或连跳两集。
     */
    private void installCarButtonTouch(final View view, final boolean insideHorizontalScroll) {
        if (view == null) return;
        view.setOnTouchListener(new OnTouchListener() {
            private float downRawX;
            private boolean cancelled;
            private long lastClickTimeMs;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int action = event.getActionMasked();
                android.view.ViewParent parent = v.getParent();
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        cancelled = false;
                        // 阻止外层 HorizontalScrollView 在 ~18px 系统 touchSlop 就抢走点击导致车内轻微手抖取消按钮触发；
                        // 仅当横向滑动超过 BUTTON_SCROLL_CANCEL_PX (72px) 时才放手给滚动条。
                        if (parent != null) {
                            parent.requestDisallowInterceptTouchEvent(true);
                        }
                        v.setPressed(true);
                        resetAutoHideTimer();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (insideHorizontalScroll
                                && Math.abs(event.getRawX() - downRawX)
                                        > com.github.tvbox.osc.car.PlaybackTouchPolicy.BUTTON_SCROLL_CANCEL_PX) {
                            cancelled = true;
                            v.setPressed(false);
                            if (parent != null) {
                                parent.requestDisallowInterceptTouchEvent(false);
                            }
                            return false;
                        }
                        boolean inside = com.github.tvbox.osc.car.PlaybackTouchPolicy.isInsideForgivingBounds(
                                event.getX(), event.getY(), v.getWidth(), v.getHeight(),
                                com.github.tvbox.osc.car.PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX);
                        v.setPressed(!cancelled && inside);
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (parent != null) {
                            parent.requestDisallowInterceptTouchEvent(false);
                        }
                        boolean insideUp = com.github.tvbox.osc.car.PlaybackTouchPolicy.isInsideForgivingBounds(
                                event.getX(), event.getY(), v.getWidth(), v.getHeight(),
                                com.github.tvbox.osc.car.PlaybackTouchPolicy.BUTTON_HIT_SLOP_PX);
                        v.setPressed(false);
                        if (!cancelled && insideUp) {
                            long now = android.os.SystemClock.uptimeMillis();
                            if (com.github.tvbox.osc.car.PlaybackTouchPolicy.isDebounceAllowed(lastClickTimeMs, now)) {
                                lastClickTimeMs = now;
                                v.performClick();
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        if (parent != null) {
                            parent.requestDisallowInterceptTouchEvent(false);
                        }
                        cancelled = true;
                        v.setPressed(false);
                        return false;
                    default:
                        return false;
                }
            }
        });
    }

    /**
     * 进度条钝化防误触：
     * - 落在当前进度滑块 96px 内：直接按原生 SeekBar 拖动手感处理；
     * - 落在远离滑块的轨道上（例如去点上方暂停/下一集时手指蹭到进度条）：
     *   轻点不跳进度；只有明确横向拖动 >=36px 才开始拖动进度条并提交跳转。
     */
    private void installDampedSeekBarTouch(final SeekBar seekBar) {
        if (seekBar == null) return;
        seekBar.setOnTouchListener(new OnTouchListener() {
            private float downX;
            private boolean nativeThumbMode;
            private boolean manualDragActive;

            private float thumbCenterX(SeekBar sb) {
                int padL = sb.getPaddingLeft();
                int trackW = Math.max(1, sb.getWidth() - padL - sb.getPaddingRight());
                int max = Math.max(1, sb.getMax());
                return padL + (trackW * (float) sb.getProgress()) / max;
            }

            private int progressForX(SeekBar sb, float x) {
                int padL = sb.getPaddingLeft();
                int trackW = Math.max(1, sb.getWidth() - padL - sb.getPaddingRight());
                float ratio = Math.max(0f, Math.min(1f, (x - padL) / trackW));
                return Math.round(ratio * sb.getMax());
            }

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!seekBar.isEnabled() || !isInPlaybackState()) return true;
                int action = event.getActionMasked();
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        resetAutoHideTimer();
                        downX = event.getX();
                        manualDragActive = false;
                        nativeThumbMode = Math.abs(downX - thumbCenterX(seekBar))
                                <= com.github.tvbox.osc.car.PlaybackTouchPolicy.SEEKBAR_THUMB_TOLERANCE_PX;
                        return !nativeThumbMode;
                    case MotionEvent.ACTION_MOVE:
                        if (nativeThumbMode) return false;
                        float x = event.getX();
                        if (!manualDragActive && com.github.tvbox.osc.car.PlaybackTouchPolicy.shouldAcceptSeekBarTouch(
                                downX, x, thumbCenterX(seekBar))) {
                            manualDragActive = true;
                            beginSeekBarTracking();
                        }
                        if (manualDragActive) {
                            int progress = progressForX(seekBar, x);
                            seekBar.setProgress(progress);
                            updateSeekBarTime(progress);
                            if (mControlWrapper != null) {
                                int duration = safeTimeMs(mControlWrapper.getDuration());
                                int target = safeTimeMs(getSeekBarPosition(progress));
                                updateSeekUI(mSeekStartPosition, target, duration);
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (nativeThumbMode) {
                            nativeThumbMode = false;
                            return false;
                        }
                        if (manualDragActive) {
                            manualDragActive = false;
                            if (action == MotionEvent.ACTION_UP) {
                                finishSeekBarTracking();
                            } else {
                                mIsDragging = false;
                                if (mControlWrapper != null) {
                                    mControlWrapper.startProgress();
                                    mControlWrapper.startFadeOut();
                                }
                                resetAutoHideTimer();
                            }
                        }
                        return true;
                    default:
                        return !nativeThumbMode;
                }
            }
        });
    }

    private void moveSeekBarByKey(int dir) {
        int duration = safeTimeMs(mControlWrapper.getDuration());
        if (duration <= 0 || mSeekBar.getMax() <= 0) {
            return;
        }
        int progress = mSeekBar.getProgress() + getSeekBarKeyProgress(duration) * dir;
        if (progress < 0) {
            progress = 0;
        } else if (progress > mSeekBar.getMax()) {
            progress = mSeekBar.getMax();
        }
        mSeekBar.setProgress(progress);
        updateSeekBarTime(progress);
        updateSeekUI(safeTimeMs(mControlWrapper.getCurrentPosition()), safeTimeMs(getSeekBarPosition(progress)), duration);
    }

    private int getSeekBarKeyProgress(int duration) {
        long increment;
        if (duration > 3 * 60 * 60 * 1000) {
            increment = 5 * 60 * 1000;
        } else if (duration > 30 * 60 * 1000) {
            increment = 60 * 1000;
        } else if (duration > 15 * 60 * 1000) {
            increment = 30 * 1000;
        } else if (duration > 10 * 60 * 1000) {
            increment = 15 * 1000;
        } else {
            increment = 10 * 1000;
        }
        return Math.max(1, (int) (increment * mSeekBar.getMax() / duration));
    }

    @SuppressLint("SetTextI18n")
    @Override
    protected void setProgress(int duration, int position) {

        if (mIsDragging) {
            return;
        }
        super.setProgress(duration, position);
        if (skipEnd && position > 0 && duration > 0 && mPlayerConfig != null && listener != null) {
            int et = mPlayerConfig.optInt("et", 0);
            if (et > 0 && et * 1000L < duration / 2L && position > duration / 2L
                    && position + (et * 1000L) >= duration) {
                skipEnd = false;
                listener.playNext(true);
            }
        }
        mCurrentTime.setText(stringForTime(position));
        mTotalTime.setText(stringForTime(duration));
        seekTime.setText(formatSeekTime(position) + " | " + formatSeekTime(duration)); //右上角进度条时间显示
        if (duration > 0) {
            mSeekBar.setEnabled(true);
            int pos = (int) (position * 1.0 / duration * mSeekBar.getMax());
            mSeekBar.setProgress(pos);
        } else {
            mSeekBar.setEnabled(false);
        }
        int percent = mControlWrapper.getBufferedPercentage();
        if (percent >= 95) {
            mSeekBar.setSecondaryProgress(mSeekBar.getMax());
        } else {
            mSeekBar.setSecondaryProgress(percent * 10);
        }
    }

    private static String formatSeekTime(int timeMs) {
        int totalSeconds = Math.max(0, timeMs) / 1000;
        int seconds = totalSeconds % 60;
        int minutes = (totalSeconds / 60) % 60;
        int hours = totalSeconds / 3600;
        return hours > 0
                ? String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
                : String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds);
    }

    private boolean simSlideStart = false;
    private int simSeekPosition = 0;
    private long simSlideOffset = 0;
    private long lastSlideTime = 0;

    public void tvSlideStop() {
        if (!simSlideStart)
            return;
        mControlWrapper.seekTo(simSeekPosition);
        if (!mControlWrapper.isPlaying())
            mControlWrapper.start();
        simSlideStart = false;
        simSeekPosition = 0;
        simSlideOffset = 0;
    }
    public void tvSlideStart(int dir) {
        int duration = safeTimeMs(mControlWrapper.getDuration());
        if (duration <= 0)
            return;

        long currentTime = System.currentTimeMillis();
        final int baseSkip = 10000; // 基础跳转10秒
        final float accelerationFactor = 2.0f; // 连续操作时的加速因子
        final long threshold = 800; // 操作间隔阈值500ms

        if (!simSlideStart) {
            simSlideStart = true;
            simSlideOffset = (long) baseSkip * dir;
        } else {
            if (currentTime - lastSlideTime <= threshold) {
                simSlideOffset += (baseSkip * accelerationFactor * dir);
            } else {
                simSlideOffset = (long) baseSkip * dir;
            }
        }
        lastSlideTime = currentTime;
        int currentPosition = safeTimeMs(mControlWrapper.getCurrentPosition());
        int position = (int) (currentPosition + simSlideOffset);
        if (position > duration) position = duration;
        if (position < 0) position = 0;
        updateSeekUI(currentPosition, position, duration);
        simSeekPosition = position;
    }

    @Override
    protected void updateSeekUI(int curr, int seekTo, int duration) {
        super.updateSeekUI(curr, seekTo, duration);
        if (seekTo >= curr) {
            mProgressIcon.setImageResource(R.drawable.exo_icon_fastforward);
        } else {
            mProgressIcon.setImageResource(R.drawable.exo_icon_rewind);
        }
        int deltaSec = (seekTo - curr) / 1000;
        String deltaStr = deltaSec > 0 ? " (+" + deltaSec + "s)"
                : deltaSec < 0 ? " (" + deltaSec + "s)" : " (0s)";
        mProgressText.setText(stringForTime(seekTo) + deltaStr + " / " + stringForTime(duration));
        mHandler.sendEmptyMessage(1000);
        mHandler.removeMessages(1001);
        if (!mIsDragging) {
            mHandler.sendEmptyMessageDelayed(1001, 1000);
        }
    }

    @Override
    protected void onDoubleTapResumed() {
        if (previewMode || mProgressRoot == null || mProgressIcon == null || mProgressText == null) return;
        mProgressIcon.setImageResource(R.drawable.exo_icon_play);
        mProgressText.setText("继续播放");
        mHandler.sendEmptyMessage(1000);
        mHandler.removeMessages(1001);
        mHandler.sendEmptyMessageDelayed(1001, 400);
    }

    private void hideBufferingHud() {
        mIsBufferingState = false;
        mBufferingStartMs = 0L;
        if (mBufferingHud != null) mBufferingHud.setVisibility(GONE);
        if (mPlayLoadNetSpeed != null) mPlayLoadNetSpeed.setVisibility(GONE);
        if (mStallSwitchLineBtn != null) mStallSwitchLineBtn.setVisibility(GONE);
    }

    private boolean fragmentTipVisible;

    @Override
    protected boolean shouldShowLoadingSpinner() {
        return !previewMode && !fragmentTipVisible;
    }

    public void setFragmentTipVisible(boolean visible) {
        fragmentTipVisible = visible;
        if (visible) {
            setLoadingVisible(false);
            if (mBufferingHud != null) mBufferingHud.setVisibility(GONE);
            if (mPlayLoadNetSpeed != null) mPlayLoadNetSpeed.setVisibility(GONE);
            if (mStallSwitchLineBtn != null) mStallSwitchLineBtn.setVisibility(GONE);
        } else if (mIsBufferingState && !previewMode) {
            setLoadingVisible(true);
            showBufferingHud();
        }
    }

    private void showBufferingHud() {
        if (!mIsBufferingState) {
            mIsBufferingState = true;
            mBufferingStartMs = SystemClock.elapsedRealtime();
            if (mStallSwitchLineBtn != null) mStallSwitchLineBtn.setVisibility(GONE);
        }
        if (previewMode || fragmentTipVisible) {
            if (mBufferingHud != null) mBufferingHud.setVisibility(GONE);
            if (mPlayLoadNetSpeed != null) mPlayLoadNetSpeed.setVisibility(GONE);
            if (mStallSwitchLineBtn != null) mStallSwitchLineBtn.setVisibility(GONE);
            return;
        }
        long speed = mControlWrapper == null ? 0L : mControlWrapper.getTcpSpeed();
        String speedText = PlayerHelper.getDisplaySpeedBytes(speed, true);
        if (mBufferingHud != null) mBufferingHud.setVisibility(VISIBLE);
        if (mPlayLoadNetSpeed != null) {
            mPlayLoadNetSpeed.setText("缓冲中 · " + speedText);
            mPlayLoadNetSpeed.setVisibility(VISIBLE);
        }
    }

    @Override
    protected void onPlayStateChanged(int playState) {
        super.onPlayStateChanged(playState);
        videoPlayState = playState;
        updatePlayToggleButton();
        if (playState == VideoView.STATE_PLAYING
                || playState == VideoView.STATE_PREPARED
                || playState == VideoView.STATE_BUFFERED) {
            startFpsTicker();
        } else {
            stopFpsTicker();
        }
        switch (playState) {
            case VideoView.STATE_IDLE:
                hideBufferingHud();
                mIsDragging = false;
                mSeekBarKeyTracking = false;
                isLock = false;
                if (mLockView != null) {
                    mLockView.setImageResource(R.drawable.icon_unlock);
                    mLockView.setVisibility(INVISIBLE);
                }
                break;
            case VideoView.STATE_PLAYING:
                hideBufferingHud();
                initLandscapePortraitBtnInfo();
                startProgress();
                break;
            case VideoView.STATE_PAUSED:
                hideBufferingHud();
                if (previewMode) {
                    hideAllOverlaysForPreview();
                    break;
                }
                mTopRoot1.setVisibility(GONE);
                mPlayLoadNetSpeedRightTop.setVisibility(GONE);
                if (mStatsChip != null) mStatsChip.setVisibility(GONE);
                if (mStatsDetailRow != null) mStatsDetailRow.setVisibility(GONE);
                if (mSysUsageRightTop != null) mSysUsageRightTop.setVisibility(GONE);
                if (isBottomVisible()) {
                    hideBottom();
                }
                mPausedOverlayShownAtMs = SystemClock.uptimeMillis();
                showPauseRoot();
                mPlayTitle.setVisibility(VISIBLE);
                break;
            case VideoView.STATE_ERROR:
                hideBufferingHud();
                mIsDragging = false;
                mSeekBarKeyTracking = false;
                listener.errReplay();
                break;
            case VideoView.STATE_PREPARED:
                hideBufferingHud();
                hideLiveAboutBtn();
                listener.prepared();
                break;
            case VideoView.STATE_BUFFERED:
                hideBufferingHud();
                break;
            case VideoView.STATE_PREPARING:
            case VideoView.STATE_BUFFERING:
                showBufferingHud();
                break;
            case VideoView.STATE_PLAYBACK_COMPLETED:
                hideBufferingHud();
                mIsDragging = false;
                mSeekBarKeyTracking = false;
                isLock = false;
                if (mLockView != null) {
                    mLockView.setImageResource(R.drawable.icon_unlock);
                    mLockView.setVisibility(INVISIBLE);
                }
                listener.playNext(true);
                break;
        }
    }

    boolean isBottomVisible() {
        return mBottomRoot.getVisibility() == VISIBLE;
    }

    private boolean isDanmakuInjected(View view) {
        if (view instanceof TextView) {
            CharSequence cs = ((TextView) view).getText();
            if (cs != null && cs.toString().contains("弹幕")) return true;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (isDanmakuInjected(vg.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private void removeDanmakuChild(View parent, View child) {
        child.setVisibility(GONE);
        child.setFocusable(false);
        child.setClickable(false);
        if (parent instanceof android.view.ViewGroup) {
            parent.post(() -> {
                try {
                    ((android.view.ViewGroup) parent).removeView(child);
                } catch (Throwable ignored) {
                }
            });
        }
    }

    private void purgeDanmakuViews(android.view.ViewGroup group) {
        if (group == null) return;
        for (int i = group.getChildCount() - 1; i >= 0; i--) {
            View child = group.getChildAt(i);
            if (isDanmakuInjected(child)) {
                removeDanmakuChild(group, child);
            } else if (child instanceof android.view.ViewGroup) {
                purgeDanmakuViews((android.view.ViewGroup) child);
            }
        }
    }

    private void applyShowBottom() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        purgeDanmakuViews(mPlayBtnGroup);
        updatePlayToggleButton();
        updateCarEnhanceButtons();
        hidePauseRoot();
        mPlayTitle.setVisibility(GONE);
        mBottomRoot.setVisibility(VISIBLE);
        mTopRoot1.setVisibility(VISIBLE);
        mTopRoot2.setVisibility(VISIBLE);
        mPlayLoadNetSpeedRightTop.setVisibility(VISIBLE);
        if (mStatsChip != null) mStatsChip.setVisibility(VISIBLE);
        applyStatsExpandedVisibility();
        if (Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE) == GONE) {
            mPlayPauseTime.setVisibility(VISIBLE);
        } else {
            net_play_speed.setVisibility(GONE);
        }
        boolean isPortrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        backBtn.setVisibility(isPortrait ? GONE : VISIBLE);
        showLockView();
    }

    private void applyHideBottom() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        mMoreExpanded = false;
        updateMorePanelVisibility();
        mBottomRoot.setVisibility(GONE);
        mTopRoot1.setVisibility(GONE);
        mPlayLoadNetSpeedRightTop.setVisibility(GONE);
        if (mStatsChip != null) mStatsChip.setVisibility(GONE);
        if (mStatsDetailRow != null) mStatsDetailRow.setVisibility(GONE);
        if (mSysUsageRightTop != null) mSysUsageRightTop.setVisibility(GONE);
        if (videoPlayState == VideoView.STATE_PAUSED) {
            showPauseRoot();
            mPlayTitle.setVisibility(VISIBLE);
        } else {
            hidePauseRoot();
            mPlayTitle.setVisibility(GONE);
        }
        if (Hawk.get(HawkConfig.SCREEN_DISPLAY, GONE) == GONE) {
            mPlayPauseTime.setVisibility(GONE);
        } else {
            net_play_speed.setVisibility(VISIBLE);
        }
        backBtn.setVisibility(INVISIBLE);
        if (!isLock) {
            mHandler.removeCallbacks(lockRunnable);
            if (mLockView != null) {
                mLockView.setVisibility(INVISIBLE);
            }
        }
    }

    void showBottom() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyShowBottom();
        } else {
            mHandler.sendEmptyMessage(1002);
        }
        mNextBtn.requestFocus();
    }

    void showUpBottom() {
        if (previewMode) {
            hideAllOverlaysForPreview();
            return;
        }
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyShowBottom();
        } else {
            mHandler.sendEmptyMessage(1002);
        }
        mPlayerTimeStartBtn.requestFocus();
    }

    void hideBottom() {
        mHandler.removeMessages(1002);
        mHandler.removeMessages(1003);
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyHideBottom();
        } else {
            mHandler.sendEmptyMessage(1003);
        }
    }

    @Override
    public boolean onKeyEvent(KeyEvent event) {
        if (isLock) {
            if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                showLockView();
            }
            return true;
        }
        myHandle.removeCallbacks(myRunnable);
        if (super.onKeyEvent(event)) {
            return true;
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && keyCode == KeyEvent.KEYCODE_MENU) {
            listener.showEpisodeDialog();
            hideBottom();
            return true;
        }
        if (isBottomVisible()) {
            mHandler.removeMessages(1002);
            mHandler.removeMessages(1003);
            myHandle.postDelayed(myRunnable, myHandleSeconds);
            return super.dispatchKeyEvent(event);
        }
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0
                && videoPlayState == VideoView.STATE_ERROR
                && (keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)) {
            showBottom();
            myHandle.postDelayed(myRunnable, myHandleSeconds);
            return true;
        }
        boolean isInPlayback = isInPlaybackState();
        if (action == KeyEvent.ACTION_DOWN) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (isInPlayback) {
                    tvSlideStart(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                if (isInPlayback) {
                    if (event.getRepeatCount() == 0) togglePlay();
                    return true;
                }
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (!isBottomVisible()) {
                    showBottom();
                    myHandle.postDelayed(myRunnable, myHandleSeconds);
                    return true;
                }
            }
        } else if (action == KeyEvent.ACTION_UP) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (isInPlayback) {
                    tvSlideStop();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }


    /**
     * 为播放菜单按钮补充遥控器确认键的长按处理。
     * 部分电视盒子不会把确认键长按分发为 View.OnLongClickListener。
     */
    private void setOnTvLongClickListener(final View view, final OnLongClickListener listener) {
        view.setOnLongClickListener(listener);
        view.setOnKeyListener(new OnKeyListener() {
            private boolean longPressTriggered;
            private final Runnable longPressRunnable = new Runnable() {
                @Override
                public void run() {
                    if (view.hasFocus() && view.isShown()) {
                        longPressTriggered = true;
                        view.performLongClick();
                    }
                }
            };

            private boolean isConfirmKey(int keyCode) {
                return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                        || keyCode == KeyEvent.KEYCODE_ENTER
                        || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                        || keyCode == KeyEvent.KEYCODE_BUTTON_A;
            }

            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (!isConfirmKey(keyCode)) {
                    return false;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0) {
                        longPressTriggered = false;
                        view.removeCallbacks(longPressRunnable);
                        view.postDelayed(longPressRunnable, ViewConfiguration.getLongPressTimeout());
                    }
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    view.removeCallbacks(longPressRunnable);
                    if (!longPressTriggered) {
                        view.performClick();
                    }
                    return true;
                }
                return true;
            }
        });
    }



    private boolean setMinPlayTimeChange(String typeEt,boolean increase){
        myHandle.removeCallbacks(myRunnable);
        myHandle.postDelayed(myRunnable, myHandleSeconds);
        try {
            int currentValue = mPlayerConfig.optInt(typeEt, 0);
            if(currentValue!=0){
                int newValue = increase ? currentValue + 1 : currentValue - 1;
                if(newValue < 0) {
                    newValue = 0;
                }
                mPlayerConfig.put(typeEt,newValue);
                updatePlayerCfgView();
                listener.updatePlayerCfg();
                return true;
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
        return false;
    }
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isBottomVisible()) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP ) {
                if(mPlayerTimeStartBtn.hasFocus()){
                    if(setMinPlayTimeChange("st",true)){
                        return true;
                    }
                }
                View focusedView = mPlayBtnGroup.findFocus();
                if (focusedView instanceof TextView) {
                    return true;
                }
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN ) {
                if(mPlayerTimeStartBtn.hasFocus()){
                    if(setMinPlayTimeChange("st",false))return true;
                }
            }
            return super.onKeyDown(keyCode, event);
        }
        // 长按 3 倍速已移除：控制条隐藏时按上键不再触发倍速。
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isLock) {
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (!isBottomVisible()) {
                showUpBottom();
                myHandle.postDelayed(myRunnable, myHandleSeconds);
                return true;
            }
            return super.onKeyUp(keyCode, event);
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent e) {
        // 详情页小窗：单击直接放大，永不弹控制条（小窗里控制条会遮挡画面）。
        if (previewMode) {
            if (previewTapListener != null) {
                previewTapListener.onPreviewTap();
            }
            return true;
        }
        if (isLock) {
            showLockView();
            return true;
        }
        myHandle.removeCallbacks(myRunnable);
        if (!isBottomVisible()) {
            showBottom();
            // 闲置计时关闭
            myHandle.postDelayed(myRunnable, myHandleSeconds);
        } else {
            hideBottom();
        }
        return true;
    }
    
    private class LockRunnable implements Runnable {
        @Override
        public void run() {
            mLockView.setVisibility(INVISIBLE);
        }
    }
    
    @Override
    public boolean onBackPressed() {
        if (isClickBackBtn) {
            isClickBackBtn = false;
            if (isBottomVisible()) {
                hideBottom();
            }
            return false;
        }
        if (super.onBackPressed()) {
            return true;
        }
        if (isBottomVisible()) {
            hideBottom();
            return true;
        }
        return false;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (mHandler != null) {
            mHandler.removeCallbacks(myRunnable2);
            mHandler.post(myRunnable2);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopFpsTicker();
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        if (myHandle != null && myRunnable != null) {
            myHandle.removeCallbacks(myRunnable);
        }
        if (mHandler != null) {
            mHandler.removeCallbacks(myRunnable2);
            mHandler.removeCallbacks(lockRunnable);
            mHandler.removeCallbacks(portraitEpisodeTitleRunnable);
        }
        super.onDetachedFromWindow();
    }


    public String encodeUrl(String url) {
        try {
            return URLEncoder.encode(url, "UTF-8");
        } catch (Exception e) {
            return url;
        }
    }

    public boolean switchPlayer(){
        try {
            int playerType= mPlayerConfig.getInt("pl");
            int p_type = (playerType == 1) ? playerType + 1 : (playerType == 2) ? playerType - 1 : playerType;
            if (p_type != playerType) {
                LOG.i("echo-switchPlayer: " + playerType + " -> " + p_type);
                mPlayerConfig.put("pl", p_type);
                updatePlayerCfgView();
                listener.updatePlayerCfg();
            }else {
                LOG.i("echo-switchPlayer: skip unsupported playerType=" + playerType);
                return true;
            }
        }catch (Exception e){
            LOG.i("echo-switchPlayer error: " + e.getMessage());
            return true;
        }
        return false;
    }

    public void playM3u8(final String url, final HashMap<String, String> headers) {
        if(url.contains("url=")){
            listener.startPlayUrl(url, headers);
            return;
        }
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        final HttpHeaders okGoHeaders = new HttpHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                okGoHeaders.put(entry.getKey(), entry.getValue());
            }
        }
        OkGo.<String>get(url)
                .tag("m3u8-1")
                .headers(okGoHeaders)
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(Response<String> response) {
                        if (!isAttachedToWindow() || listener == null) return;
                        String content = response != null ? response.body() : null;
                        if (content == null || !content.startsWith("#EXTM3U")) {
                            listener.startPlayUrl(url, headers);
                            return;
                        }
                        String forwardUrl = extractForwardUrl(url, content);
                        if (forwardUrl.isEmpty()) {
                            LOG.i("echo-m3u81-to-play");
                            processM3u8Content(url, content, headers);
                        } else {
                            fetchAndProcessForwardUrl(forwardUrl, headers, okGoHeaders, url);
                        }
                    }

                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return response != null && response.body() != null ? response.body().string() : "";
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        if (!isAttachedToWindow() || listener == null) return;
                        LOG.e("echo-m3u8请求错误1: " + (response != null ? response.getException() : null));
                        listener.startPlayUrl(url, headers);
                    }
                });
    }

    private String extractForwardUrl(String baseUrl, String content) {
        String[] lines = content.split("\\r?\\n",50);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                // 只需要找接下来的几行
                for (int j = i + 1; j < lines.length; j++) {
                    String targetLine = lines[j].trim();
                    if (targetLine.isEmpty()) continue;
                    if (isValidM3u8Line(targetLine)) {
                        return resolveForwardUrl(baseUrl, targetLine);
                    }
                }
            }
        }
        return "";
    }

    private boolean isValidM3u8Line(String line) {
        return !line.startsWith("#") && (line.endsWith(".m3u8") || line.contains(".m3u8?"));
    }

    private void processM3u8Content(String url, String content, HashMap<String, String> headers) {
        String basePath = getBasePath(url);
        RemoteServer.m3u8Content = M3u8.purify(basePath, content);
        if (RemoteServer.m3u8Content == null || M3u8.currentAdCount==0) {
            LOG.i("echo-m3u8内容解析：未检测到广告");
            listener.startPlayUrl(url, headers);
        } else {
            String proxyUrl = ControlManager.get().getAddress(true) + "proxyM3u8";
            listener.onM3u8ProxyUrl(proxyUrl, url);
            listener.startPlayUrl(proxyUrl, headers);
            Toast.makeText(getContext(), "已移除视频广告 "+M3u8.currentAdCount+" 条", Toast.LENGTH_SHORT).show();
        }
    }

    private void fetchAndProcessForwardUrl(final String forwardUrl, final HashMap<String, String> headers,
                                           HttpHeaders okGoHeaders, final String fallbackUrl) {
        OkGo.<String>get(forwardUrl)
                .tag("m3u8-2")
                .headers(okGoHeaders)
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(Response<String> response) {
                        if (!isAttachedToWindow() || listener == null) return;
                        String content = response != null ? response.body() : null;
                        if (TextUtils.isEmpty(content)) {
                            listener.startPlayUrl(fallbackUrl, headers);
                            return;
                        }
                        LOG.i("echo-m3u82-to-play");
                        processM3u8Content(forwardUrl, content, headers);
                    }
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return response != null && response.body() != null ? response.body().string() : "";
                    }
                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        if (!isAttachedToWindow() || listener == null) return;
                        LOG.e("echo-重定向 m3u8 请求错误: " + (response != null ? response.getException() : null));
                        listener.startPlayUrl(fallbackUrl, headers);
                    }
                });
    }

    private String getBasePath(String url) {
        int ilast = url.lastIndexOf('/');
        return url.substring(0, ilast + 1);
    }

    private String resolveForwardUrl(String baseUrl, String line) {
        try {
            // 使用 URL 构造器自动解析相对路径
            URL base = new URL(baseUrl);
            URL resolved = new URL(base, line);
            return resolved.toString();
        } catch (MalformedURLException e) {
            // 出现异常时可以记录日志，并返回原始 line
            LOG.e("echo-resolveForwardUrl异常: " + e.getMessage());
            return line;
        }
    }

    public String firstUrlByArray(String url)
    {
        try {
            JSONArray urlArray = new JSONArray(url);
            for (int i = 0; i < urlArray.length(); i++) {
                String item = urlArray.getString(i);
                if (item.contains("http")) {
                    url = item;
                    break; // 找到第一个立即终止循环
                }
            }
        } catch (JSONException e) {
        }
        return url;
    }

    public void evaluateScript(SourceBean sourceBean,String url, WebView web_view, XWalkView xWalk_view){
        String clickSelector = sourceBean.getClickSelector().trim();
        clickSelector=clickSelector.isEmpty()?VideoParseRuler.getHostScript(url):clickSelector;
        if (!clickSelector.isEmpty()) {
            String selector;
            if (clickSelector.contains(";") && !clickSelector.endsWith(";")) {
                String[] parts = clickSelector.split(";", 2);
                if (!url.contains(parts[0])) {
                    return;
                }
                selector = parts[1].trim();
            } else {
                selector = clickSelector.trim();
            }
            // 构造点击的 JS 代码
            String js = selector;
//            if(!selector.contains("click()"))js+=".click();";
            LOG.i("echo-javascript:" + js);
            if(web_view!=null){
                //4.4以上才支持这种写法
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                    web_view.evaluateJavascript(js, null);
                } else {
                    web_view.loadUrl("javascript:" + js);
                }
            }
            if(xWalk_view!=null){
                //4.0+开始全部支持这种写法
                xWalk_view.evaluateJavascript(js, null);
            }
        }
    }

    public void stopOther()
    {
        Thunder.stop(false);//停止磁力下载
        Jianpian.finish();//停止p2p下载
        App.getInstance().setDashData(null);
    }

    private static class CircleThumbDrawable extends Drawable {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int normalSize;
        private final int activeSize;
        private final float strokeWidth;
        private boolean active;

        CircleThumbDrawable(Context context) {
            normalSize = AutoSizeUtils.mm2px(context, 16);
            activeSize = AutoSizeUtils.mm2px(context, 22);
            strokeWidth = AutoSizeUtils.mm2px(context, 3);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(Color.WHITE);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(strokeWidth);
            strokePaint.setColor(Color.parseColor("#0CADE2"));
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            float cx = bounds.exactCenterX();
            float cy = bounds.exactCenterY();
            int size = active ? activeSize : normalSize;
            float radius = Math.max(0, size / 2f - strokeWidth / 2f);
            canvas.drawCircle(cx, cy, radius, fillPaint);
            canvas.drawCircle(cx, cy, radius, strokePaint);
        }

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] stateSet) {
            boolean newActive = false;
            if (stateSet != null) {
                for (int state : stateSet) {
                    if (state == android.R.attr.state_pressed
                            || state == android.R.attr.state_focused
                            || state == android.R.attr.state_selected) {
                        newActive = true;
                        break;
                    }
                }
            }
            if (active == newActive) {
                return false;
            }
            active = newActive;
            invalidateSelf();
            return true;
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            strokePaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            strokePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return activeSize;
        }

        @Override
        public int getIntrinsicHeight() {
            return activeSize;
        }
    }
}
