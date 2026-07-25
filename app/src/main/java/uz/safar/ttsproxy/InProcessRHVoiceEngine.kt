package uz.safar.ttsproxy

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.TextToSpeech
import android.util.Log
import com.github.olga_yakovleva.rhvoice.SynthesisParameters
import com.github.olga_yakovleva.rhvoice.TTSClient
import com.github.olga_yakovleva.rhvoice.TTSEngine
import com.github.olga_yakovleva.rhvoice.VoiceInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Talks to RHVoice's JNI synthesis engine directly, in this app's own process,
 * instead of binding to a separately-installed RHVoice app over Android's
 * cross-process TextToSpeech/AIDL protocol.
 *
 * This is a NEW, not-yet-wired-in alternative to the engine binding in
 * [PhoneGroupingTtsService]. Do not switch the service over to this class
 * until `:rhvoice-core` actually compiles in CI - see rhvoice-core.gradle.kts
 * for the current known gaps in that build.
 *
 * STILL OPEN / UNVERIFIED, because I could not browse the full RHVoice source
 * tree or compile it:
 *   - Exact TTSEngine constructor signature. RHVoiceService.java calls it as
 *     `TTSEngine("", configDir.getAbsolutePath(), paths, PackageClient.getPath(this), CoreLogger.instance)`
 *     where `paths` is a List<String> of voice-data directories and
 *     `CoreLogger.instance` implements some logger interface. That logger
 *     class and the exact 5th-argument type are guessed below - fix from the
 *     compiler error.
 *   - VOICE DATA: upstream resolves `paths` via its own DataManager/Repository,
 *     which downloads language packs into the *separately installed* RHVoice
 *     app's storage. Going in-process means WE now own that responsibility -
 *     either point [voiceDataPaths] at that same on-disk location (fragile:
 *     scoped storage on API 30+ may block cross-app access without extra
 *     permissions), or bundle/download the voice data ourselves. This is
 *     unresolved - decide it before relying on this class.
 */
class InProcessRHVoiceEngine(
    private val configDirPath: String,
    private val voiceDataPaths: List<String>,
    private val packageClientPath: String,
) {
    companion object {
        private const val TAG = "InProcessRHVoice"
        private const val SAMPLE_RATE = 24000 // matches RHVoiceService.Player.setSampleRate(24000)
    }

    private var engine: TTSEngine? = null

    @Synchronized
    fun ensureInitialized(): Boolean {
        if (engine != null) return true
        return try {
            // NOTE: constructor arg types/order are copied from RHVoiceService.java's
            // call site, not from the class declaration itself - verify against
            // external/RHVoice/src/android/RHVoice-core/src/main/java/.../TTSEngine.java
            // once the submodule is actually checked out.
            engine = TTSEngine("", configDirPath, voiceDataPaths, packageClientPath, null)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to construct in-process TTSEngine", e)
            engine = null
            false
        }
    }

    fun getVoices(): List<VoiceInfo> = engine?.voices ?: emptyList()

    fun configure(nativeKey: String, nativeValue: String) {
        engine?.configure(nativeKey, nativeValue)
    }

    fun shutdown() {
        engine?.shutdown()
        engine = null
    }

    /**
     * Synthesizes [text] and streams PCM audio straight into [callback] as
     * RHVoice produces it - no temp file, no waiting for the whole utterance,
     * no cross-process hop. Mirrors RHVoiceService.Player, adapted to write
     * into our own service's SynthesisCallback instead of RHVoice's.
     */
    fun speak(text: String, voiceProfile: String, rate: Double, pitch: Double, callback: SynthesisCallback): Boolean {
        val eng = engine ?: return false
        val params = SynthesisParameters().apply {
            setVoiceProfile(voiceProfile)
            setRate(rate)
            setPitch(pitch)
        }
        val client = CallbackForwardingClient(callback)
        return try {
            eng.speak(text, params, client)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "In-process synthesis failed", e)
            false
        }
    }

    /** Forwards RHVoice's native PCM callbacks directly into an Android SynthesisCallback. */
    private class CallbackForwardingClient(private val callback: SynthesisCallback) : TTSClient {
        private var sampleRate = 0
        private var framesServed = 0
        @Volatile private var cancelled = false

        override fun setSampleRate(sr: Int): Boolean {
            if (sampleRate != 0) return true
            sampleRate = sr
            callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
            return true
        }

        override fun playSpeech(samples: ShortArray): Boolean {
            if (cancelled) return false
            val buffer = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            buffer.asShortBuffer().put(samples)
            val bytes = buffer.array()
            val maxChunk = callback.maxBufferSize
            var offset = 0
            while (offset < bytes.size) {
                if (cancelled) return false
                val count = minOf(maxChunk, bytes.size - offset)
                if (callback.audioAvailable(bytes, offset, count) != TextToSpeech.SUCCESS) {
                    return false
                }
                offset += count
                framesServed += count / 2
            }
            return true
        }

        override fun rangeStart(start: Int, end: Int): Boolean {
            // Word-boundary callback (API 26+). Safe to skip if not needed.
            return !cancelled
        }

        fun cancel() {
            cancelled = true
        }
    }
}
