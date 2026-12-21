package com.github.tvbox.osc.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Pair;

import com.github.tvbox.osc.util.AudioTrackMemory;
import com.github.tvbox.osc.util.LOG;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.ExoPlaybackException;
import com.google.android.exoplayer2.audio.AudioProcessor;
import com.google.android.exoplayer2.audio.AudioSink;
import com.google.android.exoplayer2.audio.DefaultAudioSink;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.Renderer;
import com.google.android.exoplayer2.RendererCapabilities;
import com.google.android.exoplayer2.RendererConfiguration;
import com.google.android.exoplayer2.RenderersFactory;
import com.google.android.exoplayer2.Tracks;
import com.google.android.exoplayer2.analytics.PlayerId;
import com.google.android.exoplayer2.decoder.DecoderCounters;
import com.google.android.exoplayer2.source.SampleStream;
import com.google.android.exoplayer2.source.TrackGroup;
import com.google.android.exoplayer2.source.TrackGroupArray;
import com.google.android.exoplayer2.text.Cue;
import com.google.android.exoplayer2.video.ColorInfo;
import com.google.android.exoplayer2.text.CueGroup;
import com.google.android.exoplayer2.text.TextOutput;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.trackselection.MappingTrackSelector;
import com.google.android.exoplayer2.util.MediaClock;
import com.google.android.exoplayer2.util.MimeTypes;

import java.io.IOException;
import java.util.ArrayList;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import xyz.doikki.videoplayer.exo.CarAudioDynamicsEngine.Mode;
import xyz.doikki.videoplayer.exo.ExoMediaPlayer;
import xyz.doikki.videoplayer.exo.HlsReadProgress;

public class ExoPlayer extends ExoMediaPlayer {

    private static final long BUFFERING_TIMEOUT_MS = 10_000;
    private static final long RECOVERY_SUCCESS_PROGRESS_MS = 5_000;
    private static final long MEANINGFUL_BUFFER_ADVANCE_MS = 2_000;
    private static final int MAX_SPEED_DEFERRED_CHECKS = 3;
    private static final long VIDEO_STALL_CHECK_MS = 1_500;
    private static final long VIDEO_STALL_THRESHOLD_MS = 1_500;
    private static final long VIDEO_STALL_LOG_INTERVAL_MS = 3_000;
    private static AudioTrackMemory memory;
    private volatile long internalSubtitleDelayUs;
    private volatile float audioGain = 1f;
    private float audioPlaybackSpeed = 1f;
    private volatile Mode audioProcessingMode = Mode.CAR_DIALOGUE_V8;
    private final ArrayList<xyz.doikki.videoplayer.exo.AudioGainProcessor> audioGainProcessors = new ArrayList<>();
    private final xyz.doikki.videoplayer.exo.VideoSourceFpsEstimator sourceFpsEstimator =
            new xyz.doikki.videoplayer.exo.VideoSourceFpsEstimator();
    private OnCuesListener onCuesListener;
    private boolean defaultSubtitleTrackSelected;
    private boolean defaultSubtitleTrackSelectionClosed;
    private Handler bufferingHandler;
    private boolean vodPlaybackReady;
    private boolean bufferingRecoveryAttempted;
    private long bufferingRecoveryReadyPosition = C.TIME_UNSET;
    private long bufferingPosition;
    private long bufferingBufferedPosition;
    private int bufferingSpeedDeferrals;
    private long bufferingReadBytes;
    private volatile long lastVideoFrameRealtimeMs;
    private volatile long lastVideoFramePtsUs = C.TIME_UNSET;
    private long lastVideoStallLogMs;
    private final Runnable videoStallWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!shouldWatchVideoStall()) return;
            long now = android.os.SystemClock.elapsedRealtime();
            long last = lastVideoFrameRealtimeMs;
            if (last > 0L) {
                long gap = now - last;
                if (gap >= VIDEO_STALL_THRESHOLD_MS && now - lastVideoStallLogMs >= VIDEO_STALL_LOG_INTERVAL_MS) {
                    lastVideoStallLogMs = now;
                    long posMs = mInternalPlayer.getCurrentPosition();
                    long bufAheadMs = Math.max(0L, mInternalPlayer.getBufferedPosition() - posMs);
                    DecoderCounters vc = mInternalPlayer.getVideoDecoderCounters();
                    DecoderCounters ac = mInternalPlayer.getAudioDecoderCounters();
                    LOG.i("echo-exo-diag video_stall gapMs=" + gap
                            + " posMs=" + posMs
                            + " lastVptsMs=" + (lastVideoFramePtsUs == C.TIME_UNSET ? -1L : lastVideoFramePtsUs / 1000L)
                            + " bufAheadMs=" + bufAheadMs
                            + " prefetch=" + (mMediaSourceHelper != null && mMediaSourceHelper.isHlsPrefetchEnabled())
                            + " video(" + formatCounters(vc) + ")"
                            + " audio(" + formatCounters(ac) + ")");
                }
            }
            if (bufferingHandler != null) {
                bufferingHandler.postDelayed(this, VIDEO_STALL_CHECK_MS);
            }
        }
    };

    private HlsReadProgress hlsReadProgress() {
        if (mMediaSource == null) return null;
        com.google.android.exoplayer2.MediaItem.LocalConfiguration local = mMediaSource.getMediaItem().localConfiguration;
        return local != null && local.tag instanceof HlsReadProgress ? (HlsReadProgress) local.tag : null;
    }

    public long getHlsDeliveredBytes() {
        HlsReadProgress reads = hlsReadProgress();
        return reads == null ? -1L : reads.bytes();
    }
    private final Runnable bufferingTimeout = new Runnable() {
        @Override
        public void run() {
            if (!shouldCheckBuffering()) {
                bufferingSpeedDeferrals = 0;
                return;
            }
            long position = mInternalPlayer.getCurrentPosition();
            long bufferedPosition = mInternalPlayer.getBufferedPosition();
            long speedKBps = xyz.doikki.videoplayer.exo.ExoTransferSpeedTracker.get().bytesPerSecond() / 1024L;
            boolean progressed = position != bufferingPosition
                    || bufferedPosition >= bufferingBufferedPosition + MEANINGFUL_BUFFER_ADVANCE_MS;
            if (progressed) {
                bufferingSpeedDeferrals = 0;
                scheduleBufferingCheck();
                return;
            }
            HlsReadProgress reads = hlsReadProgress();
            boolean loadingProgress = reads != null
                    ? reads.shouldWait(bufferingReadBytes, bufferingSpeedDeferrals)
                    : speedKBps >= 32L && bufferingSpeedDeferrals < MAX_SPEED_DEFERRED_CHECKS;
            if (mInternalPlayer.isLoading() && loadingProgress) {
                bufferingSpeedDeferrals++;
                if (reads != null) LOG.i("echo-hls-wait deliveredKB=" + (reads.bytes() - bufferingReadBytes) / 1024
                        + " checks=" + bufferingSpeedDeferrals + " position=" + position);
                scheduleBufferingCheck();
                return;
            }
            bufferingSpeedDeferrals = 0;
            LOG.i("echo-exo-buffering-stalled position=" + position
                    + ", buffered=" + bufferedPosition + ", loading=" + mInternalPlayer.isLoading()
                    + ", speed=" + mInternalPlayer.getPlaybackParameters().speed
                    + ", totalBuffered=" + mInternalPlayer.getTotalBufferedDuration()
                    + ", exoSpeedKBps=" + speedKBps
                    + ", deliveredKB=" + (reads == null ? -1L : (reads.bytes() - bufferingReadBytes) / 1024)
                    + ", recoveryAttempted=" + bufferingRecoveryAttempted
                    + ", recoveryReadyPosition=" + bufferingRecoveryReadyPosition);
            logBufferingDecoders("stalled");
            if (bufferingRecoveryAttempted) {
                mInternalPlayer.stop();
                onPlayerError(new PlaybackException("echo-exo-buffering-stalled-after-recovery", null,
                        PlaybackException.ERROR_CODE_TIMEOUT));
                return;
            }
            bufferingRecoveryAttempted = true;
            // 同一次持续卡死只重载一次；先清掉死连接池与陈旧 Fake-IP/DNS，并重建新的 MediaSource
            //（避免复用已被熔断或关闭的旧 HlsPrefetchEngine），确认恢复播放后后续独立卡顿可再次恢复。
            mMediaSourceHelper.onNetworkFailure(currentPlayPath);
            if (currentPlayPath != null) {
                Map<String, String> headersCopy = currentHeaders != null ? new HashMap<>(currentHeaders) : null;
                if (mMediaSource instanceof com.google.android.exoplayer2.source.hls.HlsMediaSource) {
                    mMediaSource = mMediaSourceHelper.getRecoveryHlsMediaSource(hlsSession, currentPlayPath, headersCopy);
                } else {
                    mMediaSource = mMediaSourceHelper.getMediaSource(hlsSession, currentPlayPath, headersCopy);
                }
            }
            mInternalPlayer.setMediaSource(mMediaSource, position);
            mInternalPlayer.prepare();
            mInternalPlayer.setPlayWhenReady(true);
            bufferingPosition = position;
            bufferingBufferedPosition = position;
            bufferingReadBytes = 0;
            if (bufferingHandler != null) {
                bufferingHandler.removeCallbacks(bufferingTimeout);
                bufferingHandler.postDelayed(bufferingTimeout, BUFFERING_TIMEOUT_MS + 5_000L);
            }
        }
    };

    public ExoPlayer(Context context) {
        super(context);
        // 车机流畅优先预缓冲（r111）：25s-60s / 48 MiB，优先保证播放流畅与卡顿后 4.5s 安全垫，
        // 不再向 HLS 源站连续猛拉 240s/160 MiB 触发限流或拥塞；时间优先于字节阈值。
        setLoadControl(new DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                        25_000,
                        60_000,
                        1_500,
                        4_500)
                .setTargetBufferBytes(48 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(15_000, false)
                .build());
        setRenderersFactory(buildRenderersFactory(context, this));
        memory = AudioTrackMemory.getInstance(context);
        setAudioUsageMedia(readBool(com.github.tvbox.osc.util.HawkConfig.AUDIO_USAGE_MEDIA, true));
        xyz.doikki.videoplayer.exo.ExoMediaSourceHelper.getInstance(context)
                .setHlsPrefetchEnabled(readBool(com.github.tvbox.osc.util.HawkConfig.HLS_PREFETCH_ENABLED, true));
        LOG.i("echo-exo-car-prebuffer-load-control min=25s max=60s cap=48MB rebuf=4.5s back=15s");
    }

    private static boolean readBool(String key, boolean fallback) {
        try {
            Object raw = com.orhanobut.hawk.Hawk.get(key, fallback);
            if (raw instanceof Boolean) return (Boolean) raw;
            String text = String.valueOf(raw);
            if ("true".equalsIgnoreCase(text)) return true;
            if ("false".equalsIgnoreCase(text)) return false;
        } catch (Throwable ignored) {
            // Hawk 未初始化时退回默认值。
        }
        return fallback;
    }

    /** 读取用户音量档位（百分数，默认 100）；Hawk 未初始化或类型异常时退回默认。 */
    private static int readVolumePercent() {
        try {
            Object raw = com.orhanobut.hawk.Hawk.get(
                    com.github.tvbox.osc.util.HawkConfig.VOLUME_GAIN, 100);
            if (raw instanceof Number) return ((Number) raw).intValue();
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (Throwable ignored) {
            return 100;
        }
    }

    /**
     * Car edition: real audio session id of the running EXO engine, or 0 before it exists.
     * Used by the audio-effect chain (Equalizer/BassBoost/Virtualizer/LoudnessEnhancer).
     */
    /**
     * 切窗/后台恢复播放时重建干净的 AudioTrack 并强制重推音量，避免车机 CarAudioService
     * 对跨后台复用的旧 AudioTrack 保留衰减/duck 状态（实车测得同位 seekTo 重建仅 ~19 ms）。
     */
    public String refreshAudioTrackForResume(float targetVolume) {
        if (mInternalPlayer == null) return "player=null";
        setAudioUsageMedia(true);
        long pos = -1L;
        boolean refreshedTrack = false;
        try {
            if (!mInternalPlayer.isCurrentMediaItemLive() && mInternalPlayer.getDuration() > 0) {
                pos = Math.max(0L, mInternalPlayer.getCurrentPosition());
                mInternalPlayer.seekTo(pos);
                refreshedTrack = true;
            }
        } catch (Throwable ignored) {
        }
        float clamped = Math.max(0f, Math.min(1f, targetVolume));
        // Nudge away from cached volume so ExoPlayerImpl.setVolume() cannot no-op when value equals 1.0f.
        if (clamped >= 0.01f) {
            mInternalPlayer.setVolume(Math.max(0f, clamped - 0.002f));
        }
        mInternalPlayer.setVolume(clamped);
        return "pos=" + pos + " seekRefresh=" + refreshedTrack
                + " session=" + getAudioSessionId()
                + " playerVol=" + mInternalPlayer.getVolume();
    }

    public int getAudioSessionId() {
        try {
            return mInternalPlayer == null ? 0 : mInternalPlayer.getAudioSessionId();
        } catch (Throwable error) {
            return 0;
        }
    }

    public synchronized void setAudioProcessing(Mode mode, float gain) {
        audioGain = com.github.tvbox.osc.car.VolumeBoostMath.clampGain(gain);
        if (audioProcessingMode != mode) {
            audioProcessingMode = mode;
            for (xyz.doikki.videoplayer.exo.AudioGainProcessor processor : audioGainProcessors) {
                processor.setMode(mode);
            }
        }
    }

    public float getAudioGain() {
        return audioGain;
    }

    @Override
    public synchronized void onPlaybackParametersChanged(com.google.android.exoplayer2.PlaybackParameters params) {
        audioPlaybackSpeed = params.speed;
        for (xyz.doikki.videoplayer.exo.AudioGainProcessor processor : audioGainProcessors) {
            processor.setPlaybackSpeed(audioPlaybackSpeed);
        }
    }

    private synchronized void registerAudioGainProcessor(
            xyz.doikki.videoplayer.exo.AudioGainProcessor processor) {
        processor.setPlaybackSpeed(audioPlaybackSpeed);
        processor.setMode(audioProcessingMode);
        audioGainProcessors.add(processor);
    }


    private synchronized void clearAudioGainProcessors() {
        audioPlaybackSpeed = 1f;
        audioGainProcessors.clear();
    }

    public synchronized long getAudioGainQueueCount() {
        long count = 0;
        for (xyz.doikki.videoplayer.exo.AudioGainProcessor processor : audioGainProcessors) {
            count += processor.queueCount();
        }
        return count;
    }
    /** A PCM-only capability set: compressed passthrough would bypass the gain processor. */
    static final com.google.android.exoplayer2.audio.AudioCapabilities PCM_ONLY_CAPABILITIES =
            new com.google.android.exoplayer2.audio.AudioCapabilities(
                    new int[]{C.ENCODING_PCM_16BIT}, 8);

    /**
     * Car edition: true when the selected video track is HDR/HLG/Dolby Vision, in which case the
     * GPU colour grading must stay off. Reads the same track selector used elsewhere in this class.
     */
    public boolean isHdrVideo() {
        try {
            if (mInternalPlayer == null) return false;
            Tracks tracks = mInternalPlayer.getCurrentTracks();
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSelected(i)) continue;
                    Format format = group.getTrackFormat(i);
                    if (format == null) continue;
                    String mime = format.sampleMimeType == null ? "" : format.sampleMimeType.toLowerCase();
                    String codecs = format.codecs == null ? "" : format.codecs.toLowerCase();
                    if (mime.contains("dolby-vision")) return true;
                    if (codecs.startsWith("dvhe") || codecs.startsWith("dvh1")
                            || codecs.startsWith("dovi") || codecs.contains("dolby")) return true;
                    if (format.colorInfo != null && ColorInfo.isTransferHdr(format.colorInfo)) return true;
                }
            }
        } catch (Throwable error) {
            // HDR probing must never break playback: unknown is treated as SDR.
        }
        return false;
    }

    @Override
    public void initPlayer() {
        clearAudioGainProcessors();
        // 新引擎实例默认 audioGain=1.0；先用偏好值播种，
        // 保证第一帧缓冲就是用户设定的音量，而不是等 UI 抖动后才补上。
        audioGain = com.github.tvbox.osc.car.VolumeBoostMath.clampGain(readVolumePercent() / 100f);
        audioProcessingMode = com.github.tvbox.osc.car.CarEnhance.audioProcessingMode();
        super.initPlayer();
        sourceFpsEstimator.reset();
        lastVideoFrameRealtimeMs = 0L;
        lastVideoFramePtsUs = C.TIME_UNSET;
        lastVideoStallLogMs = 0L;
        mInternalPlayer.setVideoFrameMetadataListener((presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
            lastVideoFrameRealtimeMs = android.os.SystemClock.elapsedRealtime();
            lastVideoFramePtsUs = presentationTimeUs;
            sourceFpsEstimator.onFramePresentationTimeUs(
                    presentationTimeUs, format != null ? format.frameRate : Format.NO_VALUE);
        });
        bufferingHandler = new Handler(mInternalPlayer.getApplicationLooper());
        mInternalPlayer.addListener(new Player.Listener() {
            @Override
            public void onTracksChanged(Tracks tracks) {
                loadDefaultSubtitleTrackBeforeReady();
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    defaultSubtitleTrackSelectionClosed = true;
                    vodPlaybackReady = !mInternalPlayer.isCurrentMediaItemLive()
                            && mInternalPlayer.isCurrentMediaItemSeekable() && mInternalPlayer.getDuration() > 0;
                    if (bufferingRecoveryAttempted && bufferingRecoveryReadyPosition == C.TIME_UNSET) {
                        bufferingRecoveryReadyPosition = mInternalPlayer.getCurrentPosition();
                    }
                    lastVideoFrameRealtimeMs = android.os.SystemClock.elapsedRealtime();
                } else if (playbackState == Player.STATE_BUFFERING && shouldCheckBuffering()) {
                    logBufferingDecoders("start");
                }
                scheduleBufferingCheck();
                scheduleVideoStallWatchdog();
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                if (playWhenReady) {
                    lastVideoFrameRealtimeMs = android.os.SystemClock.elapsedRealtime();
                }
                scheduleBufferingCheck();
                scheduleVideoStallWatchdog();
            }

            @Override
            public void onPlaybackSuppressionReasonChanged(int playbackSuppressionReason) {
                scheduleBufferingCheck();
                scheduleVideoStallWatchdog();
            }

            @Override
            public void onCues(CueGroup cueGroup) {
                OnCuesListener listener = onCuesListener;
                if (listener != null) {
                    listener.onCues(cueGroup.cues);
                }
            }
        });
        mInternalPlayer.addAnalyticsListener(new com.google.android.exoplayer2.analytics.AnalyticsListener() {
            private long lastOffsetWarnMs = 0L;

            @Override
            public void onVideoDecoderInitialized(EventTime eventTime, String decoderName, long initializedTimestampMs, long initializationDurationMs) {
                LOG.i("echo-exo-diag video_decoder=" + decoderName + " initMs=" + initializationDurationMs);
            }

            @Override
            public void onAudioDecoderInitialized(EventTime eventTime, String decoderName, long initializedTimestampMs, long initializationDurationMs) {
                LOG.i("echo-exo-diag audio_decoder=" + decoderName + " initMs=" + initializationDurationMs);
            }

            @Override
            public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames, long elapsedMs) {
                if (droppedFrames <= 0) return;
                Runtime rt = Runtime.getRuntime();
                long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
                LOG.i("echo-exo-diag video_dropped count=" + droppedFrames + " elapsedMs=" + elapsedMs
                        + " pos=" + eventTime.currentPlaybackPositionMs
                        + " speed=" + (mInternalPlayer == null ? 1f : mInternalPlayer.getPlaybackParameters().speed)
                        + " heapMB=" + usedMb);
            }

            @Override
            public void onVideoFrameProcessingOffset(EventTime eventTime, long totalProcessingOffsetUs, int frameCount) {
                if (frameCount <= 0) return;
                long avgMs = (totalProcessingOffsetUs / frameCount) / 1000L;
                long now = android.os.SystemClock.elapsedRealtime();
                if (Math.abs(avgMs) >= 120L && now - lastOffsetWarnMs >= 5000L) {
                    lastOffsetWarnMs = now;
                    LOG.i("echo-exo-diag av_offset_ms=" + avgMs + " frames=" + frameCount
                            + " pos=" + eventTime.currentPlaybackPositionMs);
                }
            }

            @Override
            public void onAudioUnderrun(EventTime eventTime, int bufferSize, long bufferSizeMs, long elapsedSinceLastFeedMs) {
                LOG.i("echo-exo-diag audio_underrun bufBytes=" + bufferSize + " bufMs=" + bufferSizeMs
                        + " gapMs=" + elapsedSinceLastFeedMs + " pos=" + eventTime.currentPlaybackPositionMs);
            }

            @Override
            public void onLoadError(EventTime eventTime,
                                    com.google.android.exoplayer2.source.LoadEventInfo loadEventInfo,
                                    com.google.android.exoplayer2.source.MediaLoadData mediaLoadData,
                                    IOException error, boolean wasCanceled) {
                String uri = loadEventInfo != null && loadEventInfo.uri != null ? loadEventInfo.uri.toString() : "";
                LOG.i("echo-exo-diag load_error type=" + (mediaLoadData != null ? mediaLoadData.dataType : -1)
                        + " canceled=" + wasCanceled + " err=" + formatCauseChain(error)
                        + " uri=" + uri);
            }

            @Override
            public void onPlayerError(EventTime eventTime, PlaybackException error) {
                LOG.i("echo-exo-diag player_error code=" + error.getErrorCodeName()
                        + " pos=" + eventTime.currentPlaybackPositionMs
                        + " chain=" + formatCauseChain(error));
            }
        });
        LOG.i("echo-exo-cues-listener-ready");
    }

    private static String formatCauseChain(Throwable error) {
        if (error == null) return "null";
        StringBuilder sb = new StringBuilder();
        Throwable cur = error;
        for (int depth = 0; cur != null && depth < 4; depth++, cur = cur.getCause()) {
            if (depth > 0) sb.append(" -> ");
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.isEmpty()) {
                msg = msg.replace('\n', ' ').replace('\r', ' ');
                if (msg.length() > 80) msg = msg.substring(0, 80) + "...";
                sb.append('(').append(msg).append(')');
            }
        }
        return sb.toString();
    }

    @Override
    public synchronized void setDataSource(String path, Map<String, String> headers) {
        resetBufferingRecovery();
        sourceFpsEstimator.reset();
        xyz.doikki.videoplayer.exo.ExoTransferSpeedTracker.get().reset();
        defaultSubtitleTrackSelected = false;
        defaultSubtitleTrackSelectionClosed = false;
        for (xyz.doikki.videoplayer.exo.AudioGainProcessor processor : audioGainProcessors) processor.beginSource();
        super.setDataSource(path, headers);
    }

    public Mode getAudioProcessingMode() {
        return audioProcessingMode;
    }
    public synchronized float getAppliedPcmGain() {
        return audioGainProcessors.isEmpty() ? 1f
                : audioGainProcessors.get(audioGainProcessors.size() - 1).appliedGain();
    }

    private boolean shouldCheckBuffering() {
        return mInternalPlayer != null && mMediaSource != null && vodPlaybackReady
                && mInternalPlayer.getPlaybackState() == Player.STATE_BUFFERING
                && mInternalPlayer.getPlayWhenReady()
                && mInternalPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                && !mInternalPlayer.isCurrentMediaItemLive();
    }

    private void scheduleBufferingCheck() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(bufferingTimeout);
        if (!shouldCheckBuffering()) {
            bufferingSpeedDeferrals = 0;
            return;
        }
        HlsReadProgress reads = hlsReadProgress();
        bufferingReadBytes = reads == null ? 0L : reads.bytes();
        bufferingPosition = mInternalPlayer.getCurrentPosition();
        // READY 可能只短暂出现，必须在 READY 之后实际推进进度，才重置恢复次数。
        if (bufferingRecoveryAttempted && bufferingRecoveryReadyPosition != C.TIME_UNSET
                && bufferingPosition - bufferingRecoveryReadyPosition >= RECOVERY_SUCCESS_PROGRESS_MS) {
            LOG.i("echo-exo-buffering-recovery-succeeded readyPosition=" + bufferingRecoveryReadyPosition
                    + ", position=" + bufferingPosition);
            bufferingRecoveryAttempted = false;
            bufferingRecoveryReadyPosition = C.TIME_UNSET;
        }
        bufferingBufferedPosition = mInternalPlayer.getBufferedPosition();
        bufferingHandler.postDelayed(bufferingTimeout, BUFFERING_TIMEOUT_MS);
    }

    private boolean shouldWatchVideoStall() {
        return mInternalPlayer != null
                && mInternalPlayer.getPlaybackState() == Player.STATE_READY
                && mInternalPlayer.getPlayWhenReady()
                && mInternalPlayer.getPlaybackSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                && mInternalPlayer.getVideoFormat() != null;
    }

    private void scheduleVideoStallWatchdog() {
        if (bufferingHandler == null) return;
        bufferingHandler.removeCallbacks(videoStallWatchdog);
        if (shouldWatchVideoStall()) {
            bufferingHandler.postDelayed(videoStallWatchdog, VIDEO_STALL_CHECK_MS);
        }
    }

    private void resetBufferingRecovery() {
        if (bufferingHandler != null) {
            bufferingHandler.removeCallbacks(bufferingTimeout);
            bufferingHandler.removeCallbacks(videoStallWatchdog);
        }
        vodPlaybackReady = false;
        bufferingRecoveryAttempted = false;
        bufferingRecoveryReadyPosition = C.TIME_UNSET;
        bufferingSpeedDeferrals = 0;
        lastVideoFrameRealtimeMs = 0L;
        lastVideoFramePtsUs = C.TIME_UNSET;
        lastVideoStallLogMs = 0L;
    }

    private static String formatCounters(DecoderCounters counters) {
        if (counters == null) return "none";
        counters.ensureUpdated();
        return "queued=" + counters.queuedInputBufferCount
                + ", rendered=" + counters.renderedOutputBufferCount
                + ", skipped=" + counters.skippedOutputBufferCount
                + ", dropped=" + counters.droppedBufferCount
                + ", skipIn=" + counters.skippedInputBufferCount
                + ", dropKf=" + counters.droppedToKeyframeCount;
    }

    private void logBufferingDecoders(String stage) {
        long bufferedAheadMs = mInternalPlayer == null ? -1L
                : Math.max(0L, mInternalPlayer.getBufferedPosition() - mInternalPlayer.getCurrentPosition());
        long speedKBps = xyz.doikki.videoplayer.exo.ExoTransferSpeedTracker.get().bytesPerSecond() / 1024L;
        LOG.i("echo-exo-buffering-net stage=" + stage + ", bufferedAheadMs=" + bufferedAheadMs
                + ", exoSpeedKBps=" + speedKBps
                + ", loading=" + (mInternalPlayer != null && mInternalPlayer.isLoading()));
        logBufferingDecoder(stage, "audio", mInternalPlayer.getAudioFormat(), mInternalPlayer.getAudioDecoderCounters());
        logBufferingDecoder(stage, "video", mInternalPlayer.getVideoFormat(), mInternalPlayer.getVideoDecoderCounters());
    }

    private void logBufferingDecoder(String stage, String type, Format format, DecoderCounters counters) {
        LOG.i("echo-exo-buffering-decoder stage=" + stage + ", type=" + type
                + ", format=" + format + ", counters=" + formatCounters(counters));
    }

    @Override
    public void seekTo(long time) {
        bufferingRecoveryAttempted = false;
        bufferingRecoveryReadyPosition = C.TIME_UNSET;
        bufferingSpeedDeferrals = 0;
        super.seekTo(time);
        scheduleBufferingCheck();
    }

    @Override
    public void reset() {
        resetBufferingRecovery();
        sourceFpsEstimator.reset();
        super.reset();
    }

    @Override
    public void release() {
        resetBufferingRecovery();
        sourceFpsEstimator.reset();
        clearAudioGainProcessors();
        onCuesListener = null;
        super.release();
        bufferingHandler = null;
    }

    private RenderersFactory buildRenderersFactory(Context context, ExoPlayer owner) {
        DefaultRenderersFactory factory = new SubtitleOffsetRenderersFactory(context,
                new SubtitleDelayProvider() {
            @Override
            public long getDelayUs() {
                return internalSubtitleDelayUs;
            }
        }, owner)
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        try {
            Method method = DefaultRenderersFactory.class.getMethod("forceDisableMediaCodecAsynchronousQueueing");
            method.invoke(factory);
            LOG.i("echo-exo-disable-async-codec-queue");
        } catch (Throwable th) {
            LOG.i("echo-exo-disable-async-codec-queue-skip:" + th.getClass().getSimpleName());
        }
        android.util.Log.i("CarAudio", "renderers_factory=" + factory.getClass().getName()
                + " decoderFallback=true extMode=PREFER");
        return factory;
    }

    public TrackInfo getTrackInfo() {
        TrackInfo data = new TrackInfo();
        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        if (mappedInfo == null) return data;

        for (int rendererIndex = 0; rendererIndex < mappedInfo.getRendererCount(); rendererIndex++) {
            int type = mappedInfo.getRendererType(rendererIndex);
            if (type != C.TRACK_TYPE_AUDIO && type != C.TRACK_TYPE_VIDEO && type != C.TRACK_TYPE_TEXT) continue;

            TrackGroupArray groups = mappedInfo.getTrackGroups(rendererIndex);
            for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
                TrackGroup group = groups.get(groupIndex);
                for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                    Format fmt = group.getFormat(trackIndex);
                    if (type == C.TRACK_TYPE_TEXT && isUndeclaredClosedCaptionTrack(fmt)) continue;
                    String language = getLanguage(fmt);
                    String detail = type == C.TRACK_TYPE_VIDEO ? getVideoName(fmt) : getName(fmt);
                    TrackInfoBean bean = new TrackInfoBean();
                    bean.language = language;
                    bean.name = buildDisplayName(type == C.TRACK_TYPE_AUDIO ? "\u97f3\u8f68" : type == C.TRACK_TYPE_VIDEO ? "\u89c6\u8f68" : "\u5b57\u5e55",
                            type == C.TRACK_TYPE_AUDIO ? data.getAudio().size() + 1 : type == C.TRACK_TYPE_VIDEO ? data.getVideo().size() + 1 : data.getSubtitle().size() + 1,
                            language, detail);
                    bean.renderId = rendererIndex;
                    bean.trackGroupId = groupIndex;
                    bean.trackId = trackIndex;
                    bean.groupIndex = groupIndex;
                    bean.index = trackIndex;
                    bean.selected = isCurrentTrackSelected(fmt, type);
                    bean.bitmapSubtitle = type == C.TRACK_TYPE_TEXT && isBitmapSubtitle(fmt);

                    if (type == C.TRACK_TYPE_AUDIO) {
                        data.addAudio(bean);
                    } else if (type == C.TRACK_TYPE_VIDEO) {
                        data.addVideo(bean);
                    } else {
                        data.addSubtitle(bean);
                    }
                }
            }
        }
        return data;
    }

    public float getVideoFrameRate() {
        float measured = sourceFpsEstimator.getFrameRate();
        if (measured > 0f && !Float.isNaN(measured)) {
            return measured;
        }
        try {
            if (trackSelector == null) return 0f;
            MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
            if (mappedInfo == null) return 0f;
            float fallback = 0f;
            for (int rendererIndex = 0; rendererIndex < mappedInfo.getRendererCount(); rendererIndex++) {
                if (mappedInfo.getRendererType(rendererIndex) != C.TRACK_TYPE_VIDEO) continue;
                TrackGroupArray groups = mappedInfo.getTrackGroups(rendererIndex);
                for (int groupIndex = 0; groupIndex < groups.length; groupIndex++) {
                    TrackGroup group = groups.get(groupIndex);
                    for (int trackIndex = 0; trackIndex < group.length; trackIndex++) {
                        Format format = group.getFormat(trackIndex);
                        if (format == null || format.frameRate <= 0f || Float.isNaN(format.frameRate)) continue;
                        if (isCurrentTrackSelected(format, C.TRACK_TYPE_VIDEO)) {
                            sourceFpsEstimator.onDeclaredFrameRate(format.frameRate);
                            return sourceFpsEstimator.getFrameRate();
                        }
                        fallback = Math.max(fallback, format.frameRate);
                    }
                }
            }
            if (fallback > 0f) {
                return fallback;
            }
            return 0f;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    public void setTrack(int groupIndex, int trackIndex, String playKey) {
        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        setTrack(findAudioRendererIndex(mappedInfo), groupIndex, trackIndex, playKey);
    }

    public void setTrack(TrackInfoBean track, String playKey) {
        if (track == null) return;
        setTrack(track.renderId, track.trackGroupId, track.trackId, playKey);
    }

    private void setTrack(int rendererIndex, int groupIndex, int trackIndex, String playKey) {
        try {
            MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
            if (mappedInfo == null) {
                LOG.i("echo-setTrack: MappedTrackInfo is null");
                return;
            }
            if (rendererIndex == C.INDEX_UNSET || rendererIndex < 0 || rendererIndex >= mappedInfo.getRendererCount()) {
                LOG.i("echo-setTrack: No renderer found");
                return;
            }

            TrackGroupArray groups = mappedInfo.getTrackGroups(rendererIndex);
            if (!isTrackIndexValid(groups, groupIndex, trackIndex)) {
                LOG.i("echo-setTrack: Invalid track index - group:" + groupIndex + ", track:" + trackIndex);
                return;
            }
            DefaultTrackSelector.SelectionOverride override =
                    new DefaultTrackSelector.SelectionOverride(groupIndex, trackIndex);
            DefaultTrackSelector.Parameters.Builder builder = trackSelector.buildUponParameters();
            builder.setRendererDisabled(rendererIndex, false);
            builder.clearSelectionOverrides(rendererIndex);
            builder.setSelectionOverride(rendererIndex, groups, override);
            trackSelector.setParameters(builder.build());

            if (mappedInfo.getRendererType(rendererIndex) == C.TRACK_TYPE_AUDIO && !playKey.isEmpty()) {
                memory.save(playKey, groupIndex, trackIndex);
            }
        } catch (Exception e) {
            LOG.i("echo-setTrack error: " + e.getMessage());
        }
    }

    public void loadDefaultTrack(String playKey) {
        Pair<Integer, Integer> pair = memory.exoLoad(playKey);
        if (pair == null) return;

        MappingTrackSelector.MappedTrackInfo mappedInfo = trackSelector.getCurrentMappedTrackInfo();
        if (mappedInfo == null) return;

        int audioRendererIndex = findAudioRendererIndex(mappedInfo);
        if (audioRendererIndex == C.INDEX_UNSET) return;

        setTrack(audioRendererIndex, pair.first, pair.second, "");
    }

    public void loadDefaultSubtitleTrack() {
        if (defaultSubtitleTrackSelected) return;
        TrackInfo trackInfo = getTrackInfo();
        List<TrackInfoBean> subtitles = trackInfo.getSubtitle();
        if (subtitles.isEmpty()) return;

        defaultSubtitleTrackSelected = true;
        TrackInfoBean target = subtitles.get(0);
        for (TrackInfoBean subtitle : subtitles) {
            if ("国语".equals(subtitle.language)) {
                target = subtitle;
                break;
            }
        }
        setTrack(target, "");
    }

    private void loadDefaultSubtitleTrackBeforeReady() {
        if (defaultSubtitleTrackSelectionClosed) return;
        loadDefaultSubtitleTrack();
    }

    public void setOnCuesListener(OnCuesListener listener) {
        onCuesListener = listener;
    }

    public void setInternalSubtitleDelay(int milliseconds) {
        internalSubtitleDelayUs = milliseconds * 1000L;
    }

    private int findAudioRendererIndex(MappingTrackSelector.MappedTrackInfo mappedInfo) {
        if (mappedInfo == null) return C.INDEX_UNSET;
        for (int i = 0; i < mappedInfo.getRendererCount(); i++) {
            if (mappedInfo.getRendererType(i) == C.TRACK_TYPE_AUDIO) {
                return i;
            }
        }
        return C.INDEX_UNSET;
    }

    private boolean isTrackIndexValid(TrackGroupArray groups, int groupIndex, int trackIndex) {
        if (groupIndex < 0 || groupIndex >= groups.length) return false;
        TrackGroup group = groups.get(groupIndex);
        return trackIndex >= 0 && trackIndex < group.length;
    }

    private boolean isBitmapSubtitle(Format format) {
        if (format == null || format.sampleMimeType == null) return false;
        String mimeType = format.sampleMimeType.toLowerCase();
        return mimeType.contains("pgs") || mimeType.contains("dvb") || mimeType.contains("vobsub");
    }

    private boolean isUndeclaredClosedCaptionTrack(Format format) {
        if (format == null || format.accessibilityChannel != Format.NO_VALUE) return false;
        return MimeTypes.APPLICATION_CEA608.equals(format.sampleMimeType)
                || MimeTypes.APPLICATION_CEA708.equals(format.sampleMimeType);
    }

    private boolean isCurrentTrackSelected(Format format, int trackType) {
        if (mInternalPlayer == null) return false;
        Tracks tracks = mInternalPlayer.getCurrentTracks();
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType || !group.isSelected()) continue;
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i) && isSameFormat(format, group.getTrackFormat(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isSameFormat(Format a, Format b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.id != null && b.id != null && a.id.equals(b.id)) return true;
        return a.equals(b);
    }

    private static final Map<String, String> LANG_MAP = new HashMap<>();

    static {
        LANG_MAP.put("zh", "\u56fd\u8bed");
        LANG_MAP.put("zh-cn", "\u56fd\u8bed");
        LANG_MAP.put("cmn", "\u56fd\u8bed");
        LANG_MAP.put("chi", "\u56fd\u8bed");
        LANG_MAP.put("zho", "\u56fd\u8bed");
        LANG_MAP.put("chs", "\u56fd\u8bed");
        LANG_MAP.put("yue", "\u7ca4\u8bed");
        LANG_MAP.put("zh-hk", "\u7ca4\u8bed");
        LANG_MAP.put("zh-yue", "\u7ca4\u8bed");
        LANG_MAP.put("en", "\u82f1\u8bed");
        LANG_MAP.put("en-us", "\u82f1\u8bed");
        LANG_MAP.put("eng", "\u82f1\u8bed");
        LANG_MAP.put("ja", "\u65e5\u8bed");
        LANG_MAP.put("jpn", "\u65e5\u8bed");
        LANG_MAP.put("ko", "\u97e9\u8bed");
        LANG_MAP.put("kor", "\u97e9\u8bed");
        LANG_MAP.put("th", "\u6cf0\u8bed");
        LANG_MAP.put("tha", "\u6cf0\u8bed");
    }

    private String getLanguage(Format fmt) {
        String language = matchLanguage(fmt.language);
        if (!language.isEmpty()) {
            return language;
        }
        return matchLanguage((fmt.label == null ? "" : fmt.label) + " "
                + (fmt.id == null ? "" : fmt.id) + " "
                + (fmt.codecs == null ? "" : fmt.codecs));
    }

    private String matchLanguage(String text) {
        if (text == null) return "";
        String value = text.toLowerCase();
        String mapped = LANG_MAP.get(value);
        if (mapped != null) return mapped;
        if (value.contains("yue") || value.contains("cantonese") || value.contains("\u7ca4") || value.contains("\u5e7f\u4e1c")) {
            return "\u7ca4\u8bed";
        }
        if (value.contains("zh") || value.contains("chi") || value.contains("zho") || value.contains("chs")
                || value.contains("cht") || value.contains("cmn") || value.contains("\u4e2d")
                || value.contains("\u56fd\u8bed") || value.contains("\u666e\u901a\u8bdd")) {
            return "\u56fd\u8bed";
        }
        if (value.contains("en") || value.contains("eng") || value.contains("english") || value.contains("\u82f1")) {
            return "\u82f1\u8bed";
        }
        if (value.contains("ja") || value.contains("jpn") || value.contains("japanese") || value.contains("\u65e5")) {
            return "\u65e5\u8bed";
        }
        if (value.contains("ko") || value.contains("kor") || value.contains("korean") || value.contains("\u97e9")) {
            return "\u97e9\u8bed";
        }
        if (value.contains("tha") || value.contains("thai") || value.contains("th")) {
            return "\u6cf0\u8bed";
        }
        return "";
    }

    private String getName(Format fmt) {
        String channelLabel;
        if (fmt.channelCount <= 0) {
            channelLabel = "";
        } else if (fmt.channelCount == 1) {
            channelLabel = "\u5355\u58f0\u9053";
        } else if (fmt.channelCount == 2) {
            channelLabel = "\u7acb\u4f53\u58f0";
        } else {
            channelLabel = fmt.channelCount + " \u58f0\u9053";
        }

        String codec = "";
        if (fmt.codecs != null && !fmt.codecs.isEmpty()) {
            codec = fmt.codecs.toUpperCase();
        }
        if (fmt.sampleMimeType != null && fmt.sampleMimeType.contains("/")) {
            String mime = fmt.sampleMimeType.substring(fmt.sampleMimeType.indexOf('/') + 1);
            if (codec.isEmpty()) {
                codec = mime.toUpperCase();
            }
        }
        StringBuilder builder = new StringBuilder();
        appendPart(builder, fmt.label);
        appendPart(builder, codec);
        appendPart(builder, channelLabel);
        return builder.toString();
    }

    private String getVideoName(Format fmt) {
        StringBuilder builder = new StringBuilder();
        appendPart(builder, fmt.label);
        if (fmt.width > 0 && fmt.height > 0) {
            appendPart(builder, fmt.width + "x" + fmt.height);
        }
        if (fmt.codecs != null && !fmt.codecs.isEmpty()) {
            appendPart(builder, fmt.codecs.toUpperCase());
        } else if (fmt.sampleMimeType != null && fmt.sampleMimeType.contains("/")) {
            appendPart(builder, fmt.sampleMimeType.substring(fmt.sampleMimeType.indexOf('/') + 1).toUpperCase());
        }
        return builder.toString();
    }

    private String buildDisplayName(String prefix, int number, String language, String detail) {
        StringBuilder builder = new StringBuilder(prefix).append(number);
        if (language != null && !language.isEmpty()) {
            builder.append(" - ").append(language);
        }
        if (detail != null && !detail.isEmpty()) {
            builder.append(" ").append(detail);
        }
        return builder.toString();
    }

    private void appendPart(StringBuilder builder, String value) {
        if (value == null) return;
        String part = value.trim();
        if (part.isEmpty() || "und".equalsIgnoreCase(part) || "\u672a\u77e5".equals(part)) return;
        if (builder.length() > 0) {
            builder.append(" / ");
        }
        builder.append(part);
    }

    public interface OnCuesListener {
        void onCues(List<Cue> cues);
    }

    private interface SubtitleDelayProvider {
        long getDelayUs();
    }

    private static final class SubtitleOffsetRenderersFactory extends DefaultRenderersFactory {
        private final SubtitleDelayProvider subtitleDelayProvider;
        private final ExoPlayer owner;

        SubtitleOffsetRenderersFactory(Context context, SubtitleDelayProvider subtitleDelayProvider,
                                       ExoPlayer owner) {
            super(context);
            this.subtitleDelayProvider = subtitleDelayProvider;
            this.owner = owner;
        }

        @Override
        protected void buildTextRenderers(Context context, TextOutput output, Looper outputLooper,
                                          int extensionRendererMode, ArrayList<Renderer> out) {
            int firstRendererIndex = out.size();
            super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out);
            for (int i = firstRendererIndex; i < out.size(); i++) {
                Renderer renderer = out.get(i);
                out.set(i, new SubtitleOffsetRenderer(renderer, subtitleDelayProvider));
            }
        }

        /**
         * 在音频链路里插入 PCM 增益处理器：ExoPlayer 的 setVolume 只能 0..1，
         * >100% 只能靠这里放大，且不依赖车机是否带系统音效。
         *
         * 注意：offload（直通解码）会绕过 AudioProcessor，所以这里强制关闭 offload，
         * 否则增益在可直通格式上会被静默跳过。ExoPlayer 2.19.1 对应 API 是
         * setOffloadMode(int)，没有 setEnableOffload(boolean)。
         */
        @Override
        protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                                           boolean enableAudioTrackPlaybackParams, boolean enableOffload) {
            xyz.doikki.videoplayer.exo.AudioGainProcessor processor =
                    xyz.doikki.videoplayer.exo.AudioGainProcessor.create(owner::getAudioGain);
            owner.registerAudioGainProcessor(processor);
            AudioProcessor[] processors = new AudioProcessor[]{processor};
            DefaultAudioSink sink = new DefaultAudioSink.Builder(context)
                    .setAudioCapabilities(PCM_ONLY_CAPABILITIES)
                    .setAudioProcessors(processors)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setOffloadMode(DefaultAudioSink.OFFLOAD_MODE_DISABLED)
                    .build();
            android.util.Log.i("CarAudio", "sink_built floatOut=" + enableFloatOutput
                    + " atParams=" + enableAudioTrackPlaybackParams
                    + " offloadArg=" + enableOffload + " processors=" + processors.length
                    + " gain=" + processor.getGain() + " clockGuard=true");
            return new xyz.doikki.videoplayer.exo.GuardedAudioSink(
                    sink, msg -> LOG.i("echo-exo-diag " + msg));
        }
    }

    /**
     * 直接委托实现字幕偏移，替代动态 Proxy + 100 Hz args.clone()/反射调用；
     * delayUs == 0 时零额外开销直传 positionUs。
     */
    private static final class SubtitleOffsetRenderer implements Renderer {
        private final Renderer delegate;
        private final SubtitleDelayProvider subtitleDelayProvider;

        SubtitleOffsetRenderer(Renderer delegate, SubtitleDelayProvider subtitleDelayProvider) {
            this.delegate = delegate;
            this.subtitleDelayProvider = subtitleDelayProvider;
        }

        @Override public String getName() { return delegate.getName(); }
        @Override public int getTrackType() { return delegate.getTrackType(); }
        @Override public RendererCapabilities getCapabilities() { return delegate.getCapabilities(); }
        @Override public void init(int index, PlayerId playerId) { delegate.init(index, playerId); }
        @Override public MediaClock getMediaClock() { return delegate.getMediaClock(); }
        @Override public int getState() { return delegate.getState(); }

        @Override
        public void enable(RendererConfiguration configuration, Format[] formats, SampleStream stream,
                           long positionUs, boolean joining, boolean mayRenderStartOfStream,
                           long startPositionUs, long offsetUs) throws ExoPlaybackException {
            delegate.enable(configuration, formats, stream, positionUs, joining,
                    mayRenderStartOfStream, startPositionUs, offsetUs);
        }

        @Override public void start() throws ExoPlaybackException { delegate.start(); }

        @Override
        public void replaceStream(Format[] formats, SampleStream stream, long startPositionUs, long offsetUs)
                throws ExoPlaybackException {
            delegate.replaceStream(formats, stream, startPositionUs, offsetUs);
        }

        @Override public SampleStream getStream() { return delegate.getStream(); }
        @Override public boolean hasReadStreamToEnd() { return delegate.hasReadStreamToEnd(); }
        @Override public long getReadingPositionUs() { return delegate.getReadingPositionUs(); }
        @Override public void setCurrentStreamFinal() { delegate.setCurrentStreamFinal(); }
        @Override public boolean isCurrentStreamFinal() { return delegate.isCurrentStreamFinal(); }
        @Override public void maybeThrowStreamError() throws IOException { delegate.maybeThrowStreamError(); }
        @Override public void resetPosition(long positionUs) throws ExoPlaybackException { delegate.resetPosition(positionUs); }

        @Override
        public void setPlaybackSpeed(float currentPlaybackSpeed, float targetPlaybackSpeed) throws ExoPlaybackException {
            delegate.setPlaybackSpeed(currentPlaybackSpeed, targetPlaybackSpeed);
        }

        @Override
        public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
            long delayUs = subtitleDelayProvider.getDelayUs();
            long adjustedUs = delayUs == 0L ? positionUs : Math.max(0L, positionUs - delayUs);
            delegate.render(adjustedUs, elapsedRealtimeUs);
        }

        @Override public boolean isReady() { return delegate.isReady(); }
        @Override public boolean isEnded() { return delegate.isEnded(); }
        @Override public void stop() { delegate.stop(); }
        @Override public void disable() { delegate.disable(); }
        @Override public void reset() { delegate.reset(); }
        @Override public void release() { delegate.release(); }

        @Override
        public void handleMessage(int messageType, Object message) throws ExoPlaybackException {
            delegate.handleMessage(messageType, message);
        }
    }
}
