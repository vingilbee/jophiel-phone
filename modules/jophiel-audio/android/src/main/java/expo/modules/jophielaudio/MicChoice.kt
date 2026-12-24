package expo.modules.jophielaudio

import android.media.AudioDeviceInfo

/**
 * Which mic a call listens with and where her voice then comes out (Settings → Voice → Microphone on calls).
 *
 *  - "auto": Android's own pairing: headphones on, their mic; else the loudspeaker and the phone's mic.
 *  - "headset": the headphones' mic, asked for by name; without one, as auto.
 *  - "phone": her voice in the headphones, the phone's mic listening. Android decides whether it allows that
 *    beside Bluetooth: when the mic really in use turns out to be another one, her voice moves to the
 *    loudspeaker, which always goes with the phone's mic.
 *
 * Only decides (constants of AudioDeviceInfo in, constants out), so it's tested without a phone.
 */
internal class MicChoice {
  var choice = "auto"
    private set

  /** "phone" was asked for and Android kept another mic: the loudspeaker is used instead. */
  var refused = false
    private set

  /** True if it changed. */
  fun choose(next: String): Boolean {
    val known = if (next == "phone" || next == "headset") next else "auto"
    if (known == choice) return false
    choice = known
    refused = false
    return true
  }

  /** The call is over: the next one gets its own try (a Bluetooth link can just have been slow). */
  fun callEnded() {
    refused = false
  }

  /** Which of the available outputs to talk through, best first; null when none is known. */
  fun output(available: List<Int>): Int? {
    // Without headphones there's nothing left to have been refused: the next pair gets its own try.
    if (available.none { it in HEADPHONES }) refused = false
    if (refused) return SPEAKER.takeIf { it in available }
    return (HEADPHONES + SPEAKER).firstOrNull { it in available }
  }

  /** The input to ask for, or null to leave it to Android. */
  fun input(available: List<Int>): Int? = when (choice) {
    "phone" -> AudioDeviceInfo.TYPE_BUILTIN_MIC.takeIf { it in available }
    "headset" -> HEADSET_MICS.firstOrNull { it in available }
    else -> null
  }

  /** The input in use, a moment after asking. True: it isn't the phone's, so route again (once). */
  fun settled(inUse: Int): Boolean {
    if (choice != "phone" || refused || inUse == AudioDeviceInfo.TYPE_BUILTIN_MIC) return false
    refused = true
    return true
  }

  companion object {
    private const val SPEAKER = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    private val HEADPHONES = listOf(
      AudioDeviceInfo.TYPE_WIRED_HEADSET,
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
      AudioDeviceInfo.TYPE_USB_HEADSET,
      AudioDeviceInfo.TYPE_BLE_HEADSET,
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    )
    private val HEADSET_MICS = HEADPHONES - AudioDeviceInfo.TYPE_WIRED_HEADPHONES

    /** An input in plain words, for the app and the server's record. */
    fun name(type: Int): String = when (type) {
      AudioDeviceInfo.TYPE_BUILTIN_MIC -> "phone"
      AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
      AudioDeviceInfo.TYPE_BLE_HEADSET -> "bluetooth_le"
      AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
      AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "usb"
      else -> "type_$type"
    }
  }
}
