package py.amigo.coach.audio

import android.content.Context
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

enum class MicMode(val ruName: String) { AUTO("Авто"), PHONE("Телефон"), HEADSET("Гарнитура") }

/**
 * Audio focus and the choice of microphone.
 *
 * With the phone in a pocket its own microphone hears mostly cloth, so when a Bluetooth headset is
 * connected we switch it to "call" mode (SCO): its microphone becomes the input and speech plays
 * through the call channel. Sound quality is that of a phone call, which is fine for speech.
 */
class AudioRouter(context: Context) {
    private val app = context.applicationContext
    private val am = context.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null
    private var listener: ((Int) -> Unit)? = null

    var headsetMic = false
        private set

    val playbackAttributes: AudioAttributes
        get() = AudioAttributes.Builder()
            .setUsage(if (headsetMic) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    val recordSource: Int
        get() = if (headsetMic) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION

    fun headsetAvailable(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) scoDevice() != null
        else am.isBluetoothScoAvailableOffCall &&
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    } catch (e: RuntimeException) {
        false
    }

    private fun scoDevice(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else null

    fun acquire(mode: MicMode, onFocusChange: (Int) -> Unit) {
        listener = onFocusChange
        headsetMic = mode != MicMode.PHONE && headsetAvailable() && enableHeadsetMic()
        requestFocus()
    }

    fun requestFocus(): Boolean {
        focus?.let { am.abandonAudioFocusRequest(it) }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(playbackAttributes)
            .setOnAudioFocusChangeListener({ change -> listener?.invoke(change) }, Handler(Looper.getMainLooper()))
            .build()
        focus = request
        return am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun enableHeadsetMic(): Boolean = try {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = scoDevice()
            device != null && am.setCommunicationDevice(device)
        } else {
            @Suppress("DEPRECATION") am.startBluetoothSco()
            @Suppress("DEPRECATION") am.isBluetoothScoOn = true
            true
        }.also { ok -> if (!ok) am.mode = AudioManager.MODE_NORMAL }
    } catch (e: RuntimeException) {
        Log.w("Amigo", "headset microphone is not available", e)
        try { am.mode = AudioManager.MODE_NORMAL } catch (_: RuntimeException) {}
        false
    }

    /**
     * The call channel to a headset opens a second or two after it was asked for; until then sound
     * goes to the phone's earpiece. Returns false if it has not opened in time: use the phone then.
     */
    suspend fun awaitHeadset(timeoutMs: Long = 4_000): Boolean {
        if (!headsetMic) return false
        val up = withTimeoutOrNull(timeoutMs) {
            while (!headsetConnected()) delay(100)
            true
        } ?: false
        if (up) delay(300)
        return up
    }

    /** False once the headset has been switched off or has walked out of range. */
    fun headsetConnected(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val type = am.communicationDevice?.type
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } else {
            // A sticky broadcast: asking for it returns the current state without registering anything.
            val state = app.registerReceiver(null, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
                ?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_DISCONNECTED)
            state == AudioManager.SCO_AUDIO_STATE_CONNECTED
        }
    } catch (e: RuntimeException) {
        false
    }

    fun release() {
        listener = null
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = null
        if (headsetMic) try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
            else {
                @Suppress("DEPRECATION") am.isBluetoothScoOn = false
                @Suppress("DEPRECATION") am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (e: RuntimeException) {
            Log.w("Amigo", "could not restore audio routing", e)
        }
        headsetMic = false
    }
}
