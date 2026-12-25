package app.clearview.ai

import android.content.Context
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * A bundled TFLite network. Runs on the phone's GPU when that works and on the CPU otherwise.
 *
 * All inference happens on one private thread: the GPU delegate is tied to the thread that created it, and
 * must stay away from the video pipeline's own OpenGL context.
 */
class TfModel(private val context: Context, private val asset: String, tryGpu: Boolean) : Closeable {
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "ai-inference") }
    private var delegate: GpuDelegate? = null
    private lateinit var interpreter: Interpreter

    @Volatile var onGpu = false
        private set

    val inputs: List<ByteBuffer>
    val output: ByteBuffer

    init {
        try {
            onThread { open(tryGpu && !GpuGuard.isBlocked(context)) }
            inputs = List(interpreter.inputTensorCount) { direct(interpreter.getInputTensor(it).numBytes()) }
            output = direct(interpreter.getOutputTensor(0).numBytes())
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /** Reads [inputs] and fills [output]. */
    fun run() = onThread { invoke() }

    /**
     * Like [run], but first confirms that the GPU produces a plausible image: some drivers accept a network and
     * then return garbage. Only for networks whose output resembles their input.
     */
    fun runChecked() = onThread {
        invoke()
        if (onGpu) {
            val difference = abs(mean(inputs[0]) - mean(output))
            if (!(difference < 0.12f)) { // written this way round to catch NaN too
                Log.w(TAG, "GPU result for $asset is wrong (off by $difference), using the CPU")
                GpuGuard.block(context)
                closeInterpreter()
                open(false)
                invoke()
            }
        }
    }

    private fun invoke() {
        inputs.forEach { it.rewind() }
        output.rewind()
        interpreter.runForMultipleInputsOutputs(inputs.toTypedArray<Any>(), mapOf<Int, Any>(0 to output))
        inputs.forEach { it.rewind() }
        output.rewind()
    }

    private fun open(gpu: Boolean) {
        val model = map()
        if (gpu) {
            try {
                GpuGuard.enter(context)
                delegate = GpuDelegate(GpuDelegate.Options().apply {
                    setPrecisionLossAllowed(true)
                    setInferencePreference(GpuDelegate.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
                })
                interpreter = Interpreter(model, Interpreter.Options().addDelegate(delegate))
                onGpu = true
                return
            } catch (e: Throwable) { // includes UnsatisfiedLinkError on devices with no usable driver
                Log.w(TAG, "GPU unavailable for $asset, using the CPU", e)
                delegate?.close()
                delegate = null
            } finally {
                GpuGuard.leave(context)
            }
        }
        onGpu = false
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(threads).setUseXNNPACK(true))
    }

    private fun map(): MappedByteBuffer = context.assets.openFd("models/$asset.tflite").use { fd ->
        FileInputStream(fd.fileDescriptor).use {
            it.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    private fun mean(b: ByteBuffer): Float {
        val f = b.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        var sum = 0.0
        var n = 0
        while (n * 7 < f.limit()) { sum += f.get(n * 7); n++ }
        return (sum / n).toFloat()
    }

    private fun direct(bytes: Int) = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    private fun <T> onThread(block: () -> T): T = try {
        thread.submit(Callable { block() }).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun closeInterpreter() {
        if (::interpreter.isInitialized) interpreter.close()
        delegate?.close()
        delegate = null
    }

    override fun close() {
        thread.execute { closeInterpreter() }
        thread.shutdown()
    }

    private companion object { const val TAG = "TfModel" }
}

/**
 * Remembers GPU trouble. A faulty driver can kill the whole process while compiling a network, which no
 * try/catch survives; the marker left behind makes the next launch use the CPU instead of crashing again.
 */
object GpuGuard {
    private const val STARTING = "gpu_starting"
    private const val BLOCKED = "gpu_blocked"
    private var checked = false

    private fun prefs(c: Context) = c.getSharedPreferences("gpu", Context.MODE_PRIVATE)

    @Synchronized fun isBlocked(c: Context): Boolean {
        val p = prefs(c)
        if (!checked) {
            checked = true
            if (p.getBoolean(STARTING, false)) p.edit().putBoolean(BLOCKED, true).putBoolean(STARTING, false).commit()
        }
        return p.getBoolean(BLOCKED, false)
    }

    fun enter(c: Context) { prefs(c).edit().putBoolean(STARTING, true).commit() }
    fun leave(c: Context) { prefs(c).edit().putBoolean(STARTING, false).commit() }
    fun block(c: Context) { prefs(c).edit().putBoolean(BLOCKED, true).commit() }
    fun reset(c: Context) { prefs(c).edit().clear().commit() }
}
