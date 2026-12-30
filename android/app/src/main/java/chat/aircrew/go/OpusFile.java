package chat.aircrew.go;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import androidx.annotation.RequiresApi;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Writes sound as Ogg/Opus, the format of a Telegram voice message (0.7.0). Android 10+. */
final class OpusFile {
    private OpusFile() {}

    @RequiresApi(29)
    static void write(File to, short[] pcm, int rate) throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 1);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 24000);
        f.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 16);      // 2 s at once: 30 times faster than its small default
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        MediaMuxer mux = null;
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            mux = new MediaMuxer(to.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG);
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            int at = 0, track = -1;
            boolean fed = false;
            for (long end = System.nanoTime() + 20_000_000_000L; System.nanoTime() < end; ) {
                if (!fed) {
                    int i = codec.dequeueInputBuffer(5000);
                    if (i >= 0) {
                        ByteBuffer in = codec.getInputBuffer(i);
                        in.clear();
                        int n = Math.min(in.remaining() / 2, pcm.length - at);
                        in.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(pcm, at, n);
                        fed = at + n >= pcm.length;
                        codec.queueInputBuffer(i, 0, n * 2, at * 1_000_000L / rate, fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        at += n;
                    }
                }
                int o = codec.dequeueOutputBuffer(b, fed ? 5000 : 0);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track = mux.addTrack(codec.getOutputFormat()); mux.start(); }
                if (o < 0) continue;
                boolean config = (b.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0, last = (b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (!config && b.size > 0 && track >= 0) mux.writeSampleData(track, codec.getOutputBuffer(o), b);
                codec.releaseOutputBuffer(o, false);
                if (last) { if (track >= 0) mux.stop(); return; }
            }
            throw new IOException("the encoder did not finish");
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw new IOException("no opus file: " + e, e);
        } finally {
            codec.release();
            if (mux != null) mux.release();
        }
    }
}
