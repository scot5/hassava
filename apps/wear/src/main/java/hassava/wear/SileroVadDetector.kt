package hassava.wear

import android.content.Context
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Silero VAD v6 (TFLite) behind [VadDetector] (issue #37), mirrored from
 * [hassava.app.SileroVadDetector] in the phone app (see [VadDetector] for
 * why the mirror exists). The model takes 512-sample blocks (32 ms at
 * 16 kHz) plus a 320-float state (LSTM h and c, 128 each, and the previous
 * block's last 64 samples); it returns the speech probability and the
 * updated state. Incoming chunks are buffered into 512-sample blocks; a
 * chunk's probability is the maximum over its complete blocks, so a short
 * speech burst inside a 100 ms chunk is not missed.
 *
 * Model: `silero_vad_16k.tflite` from anira-project/silero-vad (Silero VAD
 * v6.2.3, MIT licence), bundled as an app asset. Tensor order follows the
 * ONNX export: input 0 is audio [1,1,512], input 1 is state [1,320];
 * output 0 is probability [1,1,1], output 1 is the updated state [1,320].
 *
 * Whether on-device speech detection works well on the watch is spec 00
 * row B5, still open and tracked in issue #50.
 */
class SileroVadDetector(context: Context) : VadDetector {

    private val interpreter: Interpreter
    private var state = FloatArray(STATE_SIZE)
    private val blockBuffer = ShortArray(BLOCK_SIZE)
    private var buffered = 0

    // Reused direct buffers for the interpreter calls.
    private val audioIn = ByteBuffer.allocateDirect(BLOCK_SIZE * FLOAT_BYTES)
        .order(ByteOrder.nativeOrder())
    private val stateIn = ByteBuffer.allocateDirect(STATE_SIZE * FLOAT_BYTES)
        .order(ByteOrder.nativeOrder())
    private val probabilityOut = ByteBuffer.allocateDirect(FLOAT_BYTES)
        .order(ByteOrder.nativeOrder())
    private val stateOut = ByteBuffer.allocateDirect(STATE_SIZE * FLOAT_BYTES)
        .order(ByteOrder.nativeOrder())

    init {
        val model = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        val modelBuffer = ByteBuffer.allocateDirect(model.size)
            .order(ByteOrder.nativeOrder())
        modelBuffer.put(model)
        modelBuffer.rewind()
        interpreter = Interpreter(modelBuffer)
    }

    override fun process(samples: ShortArray): Float {
        var maxProbability = 0f
        var offset = 0
        while (offset < samples.size) {
            val copy = minOf(BLOCK_SIZE - buffered, samples.size - offset)
            for (i in 0 until copy) {
                blockBuffer[buffered + i] = samples[offset + i]
            }
            buffered += copy
            offset += copy
            if (buffered == BLOCK_SIZE) {
                val probability = runBlock()
                if (probability > maxProbability) maxProbability = probability
                buffered = 0
            }
        }
        return maxProbability
    }

    /** Runs one 512-sample block through the model; updates [state]. */
    private fun runBlock(): Float {
        audioIn.rewind()
        for (i in 0 until BLOCK_SIZE) {
            // 16-bit PCM to float32 in [-1.0, 1.0].
            audioIn.putFloat(blockBuffer[i].toFloat() / 32768f)
        }
        audioIn.rewind()

        stateIn.rewind()
        for (i in 0 until STATE_SIZE) {
            stateIn.putFloat(state[i])
        }
        stateIn.rewind()

        probabilityOut.rewind()
        stateOut.rewind()

        val inputs = arrayOf<Any>(audioIn, stateIn)
        val outputs = hashMapOf<Int, Any>(
            0 to probabilityOut,
            1 to stateOut,
        )
        interpreter.runForMultipleInputsOutputs(inputs, outputs)

        probabilityOut.rewind()
        val probability = probabilityOut.float

        stateOut.rewind()
        for (i in 0 until STATE_SIZE) {
            state[i] = stateOut.float
        }

        return probability
    }

    override fun reset() {
        state = FloatArray(STATE_SIZE)
        buffered = 0
    }

    override fun close() {
        interpreter.close()
    }

    private companion object {
        const val MODEL_ASSET = "silero_vad_16k.tflite"
        const val BLOCK_SIZE = 512
        const val STATE_SIZE = 320
        const val FLOAT_BYTES = 4
    }
}
