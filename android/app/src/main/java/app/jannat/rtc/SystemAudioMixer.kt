package app.jannat.rtc

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.abs

private const val TAG = "SystemAudioMixer"
private const val AUDIBLE_PEAK = 500
private const val DUCKED_MIC_GAIN = 0.35f

/**
 * Mixes other apps' playback into the microphone PCM before WebRTC encodes it, so the
 * existing SEND_ONLY audio transceiver carries both and no renegotiation is needed.
 * [mix] must be called from the audio device module's record callback (see RtcContext).
 * Protected audio is delivered by Android as silence.
 */
object SystemAudioMixer {

    private class Session(val projection: MediaProjection, val audioManager: AudioManager) {
        /** 10 ms frames; capacity bounds added latency to about 80 ms. */
        val frames = ArrayBlockingQueue<ShortArray>(8)

        @Volatile var running = true

        @Volatile var headset = false
        var reader: Thread? = null
    }

    @Volatile private var session: Session? = null

    @RequiresApi(Build.VERSION_CODES.Q)
    fun start(projection: MediaProjection, audioManager: AudioManager) {
        if (session?.projection === projection) return
        stop()
        session = Session(projection, audioManager)
    }

    fun stop() {
        session?.running = false
        session = null
    }

    fun mix(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int, bytesRead: Int) {
        val s = session ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (audioFormat != AudioFormat.ENCODING_PCM_16BIT || bytesRead < 2) return
        val samples = minOf(bytesRead, buffer.capacity()) / 2
        // Started lazily because only the record callback knows the real PCM format.
        if (s.reader == null) {
            s.reader = thread(name = "JannatSystemAudio") { capture(s, sampleRate, channelCount, samples) }
        }
        val frame = s.frames.poll() ?: return
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        // Without headphones the mic also hears the speaker; duck it to limit the doubled sound.
        val micGain = if (!s.headset && frame.any { abs(it.toInt()) > AUDIBLE_PEAK }) DUCKED_MIC_GAIN else 1f
        for (i in 0 until minOf(samples, frame.size)) {
            val sum = (pcm.getShort(i * 2) * micGain).toInt() + frame[i]
            pcm.putShort(i * 2, sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
        }
    }

    @SuppressLint("MissingPermission") // the mic only runs once RECORD_AUDIO is granted
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun capture(s: Session, sampleRate: Int, channelCount: Int, frameSamples: Int) {
        var record: AudioRecord? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val config = AudioPlaybackCaptureConfiguration.Builder(s.projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
            val mask = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(mask)
                .build()
            val minBytes = AudioRecord.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBytes, frameSamples * 2 * 4))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            record = r
            r.startRecording()
            Log.i(TAG, "playback capture started: $sampleRate Hz, $channelCount ch")

            var chunk = ShortArray(frameSamples)
            var filled = 0
            var count = 0
            while (s.running) {
                val n = r.read(chunk, filled, frameSamples - filled, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) {
                    Log.w(TAG, "playback read failed: $n")
                    break
                }
                filled += n
                if (filled < frameSamples) {
                    Thread.sleep(5)
                    continue
                }
                if (count++ % 100 == 0) s.headset = headsetConnected(s.audioManager)
                while (!s.frames.offer(chunk)) s.frames.poll()
                chunk = ShortArray(frameSamples)
                filled = 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "playback capture unavailable: ${e.message}")
        } finally {
            runCatching { record?.stop() }
            record?.release()
        }
    }

    private fun headsetConnected(audioManager: AudioManager): Boolean =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
}
