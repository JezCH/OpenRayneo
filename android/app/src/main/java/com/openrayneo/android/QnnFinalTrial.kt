// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import org.json.JSONObject
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Local opt-in trial. Called only on the existing SenseVoice owner. The QNN
 * JNI path can terminate its process on a backend or tensor error, so never
 * enter it in the PCM/UI process. No audio is written to files or network. */
internal class QnnFinalTrial(private val context: Context) {
    companion object {
        const val MAX_SAMPLES = 160_000
        private const val TIMEOUT_MS = 2_000L
        internal const val DECODE = 1
        internal const val RESULT = 2
        internal const val PREPARE = 3
        internal const val READY = 4
        fun accepts(samples: Int) = samples in 1..MAX_SAMPLES
        fun supportedDevice() = Build.SOC_MODEL.uppercase() in setOf("SM8550", "SM8550-AC")
    }

    private class Request(val id: Int) {
        val done = CountDownLatch(1)
        @Volatile var result: Pair<String, String>? = null
    }
    private val pending = AtomicReference<Request?>()
    @Volatile private var remote: Messenger? = null
    @Volatile private var ready = false
    @Volatile private var disabled = false
    private var bound = false
    private var sequence = 0
    @Volatile var status = "cpu-qnn-unavailable"
        private set

    private val receiver = Messenger(Handler(Looper.getMainLooper()) { message ->
        val request = pending.get()
        if (message.sendingUid != Process.myUid() || disabled) {
            true
        } else if (message.what == READY) {
            if (message.arg2 == 1 && remote != null) {
                ready = true
            } else {
                lost("cpu-qnn-prepare-failed")
            }
            true
        } else if (message.what == RESULT && request != null && message.arg1 == request.id) {
            if (message.arg2 == 1) {
                val text = message.data.getString("text").orEmpty()
                val language = message.data.getString("lang").orEmpty()
                if (text.isNotBlank()) request.result = text to language
            }
            request.done.countDown()
            true
        } else true
    })
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (disabled) return
            val endpoint = Messenger(binder)
            remote = endpoint
            // Binding is not readiness. The service may need to copy/hash the
            // context binary and initialize the DSP before it can decode.
            try {
                endpoint.send(Message.obtain(null, PREPARE).apply { replyTo = receiver })
            } catch (_: Exception) {
                lost("cpu-qnn-prepare-failed")
            }
        }
        override fun onServiceDisconnected(name: ComponentName) = lost()
        override fun onBindingDied(name: ComponentName) = lost()
        override fun onNullBinding(name: ComponentName) = lost()
    }

    private fun lost(reason: String = "cpu-qnn-disconnected") {
        if (!disabled) status = reason
        disabled = true
        ready = false
        remote = null
        pending.get()?.done?.countDown()
    }

    /** Bind without waiting on the existing precision worker. Preparation
     * runs in the separate process and only after the first partial callback. */
    fun warm() {
        if (disabled || bound) return
        try {
            bound = context.bindService(Intent(context, QnnFinalTrialService::class.java),
                connection, Context.BIND_AUTO_CREATE)
            if (!bound) close("cpu-qnn-bind")
        } catch (_: Exception) { close("cpu-qnn-bind") }
        catch (_: LinkageError) { close("cpu-qnn-linkage") }
    }

    fun decode(samples: FloatArray): Pair<String, String>? {
        if (!accepts(samples.size)) { status = "cpu-length"; return null }
        if (disabled) return null
        warm()
        // Cold preparation must never consume the final inference deadline.
        // Keep the session alive while warming; this entire utterance goes to
        // CPU and a later utterance can use HTP after explicit READY.
        if (disabled) return null
        if (!bound || !ready || remote == null) {
            status = "cpu-qnn-warming"
            return null
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + TIMEOUT_MS
        fun await(latch: CountDownLatch): Boolean =
            latch.await((deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
        val request = Request(++sequence)
        try {
            pending.set(request)
            val endpoint = remote
            if (endpoint == null || disabled || !ready) return null
            SharedMemory.create("edith-final", samples.size * Float.SIZE_BYTES).use { memory ->
                val mapped = memory.mapReadWrite()
                try { mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().put(samples) }
                finally { SharedMemory.unmap(mapped) }
                check(memory.setProtect(OsConstants.PROT_READ))
                val message = Message.obtain(null, DECODE, request.id, samples.size)
                message.replyTo = receiver
                message.data = Bundle().apply { putParcelable("pcm", memory) }
                endpoint.send(message)
            }
            if (!await(request.done) || disabled) {
                close("cpu-qnn-timeout-or-death"); return null
            }
            val answer = request.result
            if (answer == null) close("cpu-qnn-result")
            else status = "htp-v73"
            return answer
        } catch (_: Exception) {
            close("cpu-qnn-error"); return null
        } catch (_: LinkageError) {
            close("cpu-qnn-linkage"); return null
        } finally { pending.compareAndSet(request, null) }
    }

    /** No cancellation of a live native call in the main process. Unbind the
     * dedicated process; it is destroyed independently of the CPU round. */
    fun close(reason: String = "cpu-qnn-disconnected") {
        lost(reason)
        if (bound) {
            bound = false
            runCatching { context.unbindService(connection) }
        }
    }
}

/** Non-exported, validation-only service using the SAME packaged Sherpa AAR.
 * Its dedicated process is necessary because upstream SHERPA_ONNX_EXIT
 * terminates the process, including for graphExecute/shape errors. */
class QnnFinalTrialService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var endpoint: Messenger
    private var recognizer: OfflineRecognizer? = null
    private var preparationFailed = false

    override fun onCreate() {
        super.onCreate()
        check(BuildConfig.ASR_QNN_FINAL_TRIAL && Application.getProcessName().endsWith(":edith_qnn"))
        thread = HandlerThread("qnn-final").apply { start() }
        endpoint = Messenger(Handler(thread.looper) { message -> handle(message); true })
    }

    override fun onBind(intent: Intent?): IBinder = endpoint.binder

    private fun prepareOnce(): OfflineRecognizer? {
        recognizer?.let { return it }
        if (preparationFailed || !QnnFinalTrial.supportedDevice()) return null
        return try {
            prepare().also { recognizer = it }
        } catch (_: Exception) {
            preparationFailed = true; null
        } catch (_: LinkageError) {
            preparationFailed = true; null
        }
    }

    private fun handle(message: Message) {
        if (message.sendingUid != Process.myUid()) return
        val reply = message.replyTo ?: return
        if (message.what == QnnFinalTrial.PREPARE) {
            val prepared = prepareOnce() != null
            val answer = Message.obtain(null, QnnFinalTrial.READY, 0, if (prepared) 1 else 0)
            runCatching { reply.send(answer) }
            return
        }
        if (message.what != QnnFinalTrial.DECODE) return
        val count = message.arg2
        var result: Pair<String, String>? = null
        try {
            val memory = message.data.getParcelable("pcm", SharedMemory::class.java)
            memory?.use {
                require(QnnFinalTrial.supportedDevice() && QnnFinalTrial.accepts(count) &&
                    it.size == count * Float.SIZE_BYTES)
                val pcm = FloatArray(count)
                val mapped = it.mapReadOnly()
                try { mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(pcm) }
                finally { SharedMemory.unmap(mapped) }
                // A DECODE cannot trigger an unbounded cold initialization.
                val model = checkNotNull(recognizer)
                val stream = model.createStream()
                try {
                    stream.acceptWaveform(pcm, 16000)
                    model.decode(stream)
                    val recognized = model.getResult(stream)
                    result = recognized.text.trim() to recognized.lang.removePrefix("<|").removeSuffix("|>")
                } finally { stream.release() }
            }
        } catch (_: Exception) { result = null }
        catch (_: LinkageError) { result = null }
        val answer = Message.obtain(null, QnnFinalTrial.RESULT, message.arg1, if (result != null) 1 else 0)
        result?.let { (text, lang) -> answer.data = Bundle().apply {
            putString("text", text); putString("lang", lang)
        } }
        runCatching { reply.send(answer) }
    }

    private fun prepare(): OfflineRecognizer {
        val root = File(noBackupFilesDir, "qnn-trial").apply { check(isDirectory || mkdirs()) }
        val manifest = assets.open("qnn-trial/manifest.json").bufferedReader().use { JSONObject(it.readText()) }
        check(manifest.getString("sdk") == "2.40.0.251030" &&
            manifest.getString("soc") == "SM8550" && manifest.getInt("maxSamples") == QnnFinalTrial.MAX_SAMPLES)
        val files = manifest.getJSONObject("files")
        fun materialize(name: String): File {
            val entry = files.getJSONObject(name)
            val expected = ModelFileIntegrity.Expected(entry.getLong("size"), entry.getString("sha256"))
            val target = File(root, name)
            if (!ModelFileIntegrity.matches(target, expected)) {
                val temp = File.createTempFile("qnn-", ".part", root)
                try {
                    assets.open("qnn-trial/$name").use { input -> temp.outputStream().use { input.copyTo(it) } }
                    check(ModelFileIntegrity.matches(temp, expected) && temp.renameTo(target))
                } finally { temp.delete() }
            }
            return target
        }
        val model = materialize("model.bin")
        val tokens = materialize("tokens.txt")
        materialize("libQnnHtpV73Skel.so")
        val libs = File(applicationInfo.nativeLibraryDir)
        val host = listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so", "libQnnHtpV73Stub.so")
        val native = manifest.getJSONObject("native")
        check(host.all { name ->
            val file = File(libs, name)
            file.isFile && ModelFileIntegrity.sha256(file) == native.getString(name)
        })
        Os.setenv("ADSP_LIBRARY_PATH", root.absolutePath + ";/vendor/lib/rfsa/adsp;/vendor/dsp;/system/lib/rfsa/adsp", true)
        return OfflineRecognizer(null, OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig("", "", useInverseTextNormalization = true,
                    qnnConfig = QnnConfig(backendLib = File(libs, "libQnnHtp.so").absolutePath,
                        contextBinary = model.absolutePath,
                        systemLib = File(libs, "libQnnSystem.so").absolutePath)),
                tokens = tokens.absolutePath, numThreads = 1, provider = "qnn")))
    }

    override fun onDestroy() {
        super.onDestroy()
        // A hung graph cannot safely be cancelled in JNI. This process owns
        // no other application component; the OS reclaims its native handles.
        if (Application.getProcessName().endsWith(":edith_qnn")) Process.killProcess(Process.myPid())
    }
}
