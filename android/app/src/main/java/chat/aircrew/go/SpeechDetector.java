package chat.aircrew.go;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * "Is this a voice?" for 32 ms of sound (0.7.0). Silero VAD 6.2 (MIT, assets/silero_vad.onnx), which tells speech from
 * street, car and keyboard noise far better than a loudness limit. Runs on the phone; nothing leaves it.
 */
final class SpeechDetector implements AutoCloseable {
    static final int RATE = 16000, FRAME = 512;          // 32 ms, the size the model was made for
    private static final int BEFORE = 64;                // it also wants the last samples of the frame before
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;
    private final float[] in = new float[BEFORE + FRAME];
    private float[][][] state = new float[2][1][128];

    SpeechDetector(Context c) throws IOException, OrtException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream i = c.getAssets().open("silero_vad.onnx")) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = i.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        try (OrtSession.SessionOptions o = new OrtSession.SessionOptions()) {
            o.setIntraOpNumThreads(1);
            o.setInterOpNumThreads(1);
            session = env.createSession(b.toByteArray(), o);
        }
    }

    /** 0 = surely no voice … 1 = surely a voice */
    float voice(short[] frame) throws OrtException {
        System.arraycopy(in, FRAME, in, 0, BEFORE);
        for (int i = 0; i < FRAME; i++) in[BEFORE + i] = frame[i] / 32768f;
        try (OnnxTensor x = OnnxTensor.createTensor(env, FloatBuffer.wrap(in), new long[] { 1, in.length });
             OnnxTensor s = OnnxTensor.createTensor(env, state);
             OnnxTensor r = OnnxTensor.createTensor(env, LongBuffer.wrap(new long[] { RATE }), new long[] { })) {
            Map<String, OnnxTensor> m = new HashMap<>();
            m.put("input", x); m.put("state", s); m.put("sr", r);
            try (OrtSession.Result out = session.run(m)) {
                state = (float[][][]) out.get("stateN").get().getValue();
                return ((float[][]) out.get("output").get().getValue())[0][0];
            }
        }
    }

    @Override public void close() {
        try { session.close(); } catch (OrtException ignored) { /* nothing to save */ }
    }
}
