// SPDX-License-Identifier: Apache-2.0
package ks.eufydoorbell;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import ks.eufydoorbell.media.MediaStream;

/**
 * The doorbell's microphone on the panel speaker: AAC decoded and played as voice-call audio, which on this panel
 * gets the vendor's echo suppression (media audio does not). A small jitter buffer smooths the doorbell's 64 ms
 * packets: playback starts with START_MILLIS of silence as a cushion, audio is skipped when more than MAX_MILLIS
 * piles up, and a level a burst left above the cushion is drained back slowly (JitterDrain), so the delay stays near
 * START_MILLIS without gaps from ordinary network jitter.
 */
final class AudioRenderer implements MediaStream.AudioSink {
    interface Listener {
        void onAudioError(String message);
    }

    private static final int START_MILLIS = 120;  // the cushion of silence playback starts with
    private static final int MAX_MILLIS = 300;  // more than this waiting: skip audio to catch up
    private static final int CAPACITY_MILLIS = MAX_MILLIS;

    private final Listener listener;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(16);
    private volatile boolean running = true;
    private volatile byte[] config;
    private volatile int sampleRate;
    // The track's own volume: the call volume where Android's cannot be changed, times the push to talk ducking.
    private volatile float gain = 1f, duck = 1f;
    private volatile boolean volumeChanged = true;
    private final Thread thread;

    AudioRenderer(Listener listener) {
        this.listener = listener;
        thread = Safe.thread(this::run, "reolink-audio");
        thread.setDaemon(true);
        thread.start();
    }

    @Override public void onAudioFormat(byte[] config, int sampleRate) {
        this.config = config;
        this.sampleRate = sampleRate;
    }

    @Override public void onAudio(byte[] aacFrame, long micros) {
        if (!running) return;
        if (!queue.offer(aacFrame)) {
            queue.clear();  // behind: skip ahead rather than delay
            queue.offer(aacFrame);
        }
    }

    /** The door's loudness when Android's call volume does not do it, 0 to 1. */
    void setGain(float gain) {
        this.gain = gain;
        volumeChanged = true;
    }

    /** Turns the door down while push to talk is held (Loudness.DUCK), or back up (1). */
    void setDuck(float duck) {
        this.duck = duck;
        volumeChanged = true;
    }

    void release() {
        running = false;
        thread.interrupt();
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Audio priority for the calling thread, as Android's own audio threads have: a short wait for the CPU then does
     * not cut the sound. Not URGENT_AUDIO, which belongs to the audio system itself.
     */
    static void audioPriority() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
        } catch (RuntimeException refused) {
            // Plays at the default priority.
        }
    }

    /** A voice-call track for 16-bit PCM, sized for the jitter buffer and started as soon as the cushion is in. */
    private static AudioTrack newTrack(int rate, int channels) {
        int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
            .setBufferSizeInBytes(Math.max(minimum, rate * 2 * channels * CAPACITY_MILLIS / 1000))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
        // Android 12+ only starts a streaming track once its buffer is full; ours never fills that far on purpose.
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                track.setStartThresholdInFrames(Math.min(rate * START_MILLIS / 1000, track.getBufferSizeInFrames()));
            } catch (RuntimeException refused) {
                // Keeps the default threshold.
            }
        }
        return track;
    }

    private void run() {
        audioPriority();
        MediaCodec codec = null;
        AudioTrack track = null;
        try {
            while (running && sampleRate == 0) Thread.sleep(20);
            if (!running) return;
            int rate = sampleRate;
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            format.setInteger(MediaFormat.KEY_IS_ADTS, 0);
            if (config != null && config.length > 0) format.setByteBuffer("csd-0", ByteBuffer.wrap(config));
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(format, null, null, 0);
            codec.start();
            // The track follows what the decoder puts out, not what the container said: HE-AAC doubles the rate and
            // stereo or parametric stereo doubles the channels, which would otherwise play at the wrong speed.
            int trackRate = 0, channels = 0, frameBytes = 2;
            byte[] cushion = new byte[0];
            JitterDrain drain = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] pcm = new byte[8192];
            long frames = 0, written = 0;  // frames handed to the track
            while (running) {
                if (volumeChanged && track != null) {
                    volumeChanged = false;
                    track.setVolume(gain * duck);
                }
                byte[] frame = queue.poll(20, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    int input = codec.dequeueInputBuffer(10_000);
                    if (input >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(input);
                        buffer.clear();
                        buffer.put(frame);
                        codec.queueInputBuffer(input, 0, frame.length, frames++ * 1024L * 1_000_000L / rate, 0);
                    }
                }
                for (int output = codec.dequeueOutputBuffer(info, 0); output >= 0 || output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED; output = codec.dequeueOutputBuffer(info, 0)) {
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || track == null) {
                        MediaFormat out = codec.getOutputFormat();
                        int r = out.getInteger(MediaFormat.KEY_SAMPLE_RATE), c = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        if (track == null || r != trackRate || c != channels) {
                            if (c < 1 || c > 2) throw new IllegalStateException("the doorbell's audio has " + c + " channels");
                            boolean first = track == null;
                            if (track != null) {
                                try { track.stop(); } catch (RuntimeException ignored) {}
                                track.release();
                                track = null;
                            }
                            trackRate = r;
                            channels = c;
                            frameBytes = 2 * c;
                            track = newTrack(r, c);
                            volumeChanged = false;
                            track.setVolume(gain * duck);  // before any sound: a ducked or turned-down door stays so
                            // Start at once with START_MILLIS of silence as the jitter cushion, so playback never waits on
                            // the network.
                            track.play();
                            cushion = new byte[r * START_MILLIS / 1000 * frameBytes];
                            track.write(cushion, 0, cushion.length);
                            written = cushion.length / frameBytes;
                            drain = new JitterDrain(written);
                            if (first) {
                                // What queued up while the decoder and track were set up is old already: behind the
                                // cushion it would be delay for the whole call. The newest frame carries on.
                                byte[] newest = null;
                                for (byte[] f = queue.poll(); f != null; f = queue.poll()) newest = f;
                                if (newest != null) queue.offer(newest);
                            }
                        }
                        if (output < 0) continue;
                    }
                    ByteBuffer out = codec.getOutputBuffer(output);
                    if (pcm.length < info.size) pcm = new byte[info.size];
                    int size = info.size - info.size % frameBytes;
                    out.position(info.offset);
                    out.get(pcm, 0, size);
                    codec.releaseOutputBuffer(output, false);
                    long buffered = written - (track.getPlaybackHeadPosition() & 0xFFFFFFFFL);
                    if (buffered * 1000 / trackRate > MAX_MILLIS) continue;  // too far behind: skip this piece
                    if (drain.skip(buffered, size / frameBytes, JitterDrain.quiet(pcm, size), System.nanoTime() / 1_000_000)) continue;
                    if (buffered <= 0) {
                        // Ran dry: rebuild the cushion so the next network hiccup does not cut the sound again.
                        track.write(cushion, 0, cushion.length);
                        written += cushion.length / frameBytes;
                    }
                    track.write(pcm, 0, size);
                    written += size / frameBytes;
                }
            }
        } catch (InterruptedException stopped) {
            // Released.
        } catch (Exception error) {
            if (running) listener.onAudioError("audio: " + error);
        } finally {
            if (track != null) {
                try { track.stop(); } catch (RuntimeException ignored) {}
                track.release();
            }
            if (codec != null) {
                try { codec.stop(); } catch (RuntimeException ignored) {}
                codec.release();
            }
        }
    }
}
