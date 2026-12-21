package xyz.doikki.videoplayer.exo;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.audio.AudioSink;
import com.google.android.exoplayer2.audio.ForwardingAudioSink;

import java.nio.ByteBuffer;

/**
 * {@link ForwardingAudioSink} that shields ExoPlayer's audio-driven master MediaClock via
 * {@link AudioClockGuard}, without using reflection or modifying ExoPlayer internals.
 */
public final class GuardedAudioSink extends ForwardingAudioSink {

    private final AudioClockGuard guard;

    public GuardedAudioSink(AudioSink delegate, AudioClockGuard.Logger logger) {
        super(delegate);
        this.guard = new AudioClockGuard(logger);
    }

    private static long nowWallUs() {
        return System.nanoTime() / 1000L;
    }

    @Override
    public void configure(Format inputFormat, int specifiedBufferSize, int[] outputChannels)
            throws ConfigurationException {
        guard.onFlush();
        super.configure(inputFormat, specifiedBufferSize, outputChannels);
    }

    @Override
    public void play() {
        guard.onPlay(nowWallUs());
        super.play();
    }

    @Override
    public void pause() {
        guard.onPause(nowWallUs());
        super.pause();
    }

    @Override
    public void handleDiscontinuity() {
        guard.onDiscontinuity();
        super.handleDiscontinuity();
    }

    @Override
    public boolean handleBuffer(ByteBuffer buffer, long presentationTimeUs, int encodedAccessUnitCount)
            throws InitializationException, WriteException {
        boolean hasData = buffer != null && buffer.hasRemaining();
        boolean handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount);
        if (handled && hasData && presentationTimeUs != C.TIME_UNSET) {
            guard.onBufferAccepted(presentationTimeUs, nowWallUs());
        }
        return handled;
    }

    @Override
    public void setPlaybackParameters(PlaybackParameters playbackParameters) {
        if (playbackParameters != null) {
            guard.onPlaybackSpeed(playbackParameters.speed, nowWallUs());
        }
        super.setPlaybackParameters(playbackParameters);
    }

    @Override
    public long getCurrentPositionUs(boolean sourceEnded) {
        long raw = super.getCurrentPositionUs(sourceEnded);
        return guard.filterPositionUs(raw, nowWallUs(), sourceEnded);
    }

    @Override
    public void flush() {
        guard.onFlush();
        super.flush();
    }

    @Override
    public void experimentalFlushWithoutAudioTrackRelease() {
        guard.onFlush();
        super.experimentalFlushWithoutAudioTrackRelease();
    }

    @Override
    public void reset() {
        guard.onReset();
        super.reset();
    }
}
