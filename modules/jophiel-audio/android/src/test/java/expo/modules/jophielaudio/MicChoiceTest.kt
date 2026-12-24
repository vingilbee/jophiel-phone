package expo.modules.jophielaudio

import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
import android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
import android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
import android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicChoiceTest {
  private val phoneOnly = listOf(TYPE_BUILTIN_EARPIECE, TYPE_BUILTIN_SPEAKER)
  private val withBluetooth = phoneOnly + TYPE_BLUETOOTH_SCO
  private val inputs = listOf(TYPE_BUILTIN_MIC, TYPE_BLUETOOTH_SCO)

  @Test fun automaticIsAsBefore() {
    val mic = MicChoice()
    assertEquals(TYPE_BUILTIN_SPEAKER, mic.output(phoneOnly))
    assertEquals(TYPE_BLUETOOTH_SCO, mic.output(withBluetooth))
    assertEquals(TYPE_WIRED_HEADSET, mic.output(withBluetooth + TYPE_WIRED_HEADSET))
    assertNull(mic.input(inputs))
    assertFalse(mic.settled(TYPE_BLUETOOTH_SCO))
  }

  @Test fun thisPhoneKeepsHerVoiceInTheHeadphones() {
    val mic = MicChoice()
    assertTrue(mic.choose("phone"))
    assertEquals(TYPE_BLUETOOTH_SCO, mic.output(withBluetooth))
    assertEquals(TYPE_BUILTIN_MIC, mic.input(inputs))
    assertFalse(mic.settled(TYPE_BUILTIN_MIC))
    assertFalse(mic.refused)
    assertEquals(TYPE_BLUETOOTH_SCO, mic.output(withBluetooth))
  }

  @Test fun refusedMovesHerVoiceToTheSpeakerOnce() {
    val mic = MicChoice().apply { choose("phone") }
    assertTrue(mic.settled(TYPE_BLUETOOTH_SCO))
    assertTrue(mic.refused)
    assertEquals(TYPE_BUILTIN_SPEAKER, mic.output(withBluetooth))
    // Still another mic: nothing more to try, and no loop.
    assertFalse(mic.settled(TYPE_BLUETOOTH_SCO))
  }

  @Test fun headphonesTakenOffGetANewTry() {
    val mic = MicChoice().apply { choose("phone"); settled(TYPE_BLUETOOTH_SCO) }
    assertEquals(TYPE_BUILTIN_SPEAKER, mic.output(phoneOnly))
    assertFalse(mic.refused)
    assertEquals(TYPE_BLUETOOTH_SCO, mic.output(withBluetooth))
  }

  @Test fun theNextCallGetsANewTry() {
    val mic = MicChoice().apply { choose("phone"); settled(TYPE_BLUETOOTH_SCO); callEnded() }
    assertFalse(mic.refused)
    assertEquals("phone", mic.choice)
    assertEquals(TYPE_BLUETOOTH_SCO, mic.output(withBluetooth))
  }

  @Test fun choosingAgainForgetsTheRefusal() {
    val mic = MicChoice().apply { choose("phone"); settled(TYPE_BLUETOOTH_SCO) }
    assertFalse(mic.choose("phone"))
    assertTrue(mic.refused)
    assertTrue(mic.choose("auto"))
    assertFalse(mic.refused)
  }

  @Test fun headsetAsksForItsMicAndFallsBackToAndroids() {
    val mic = MicChoice().apply { choose("headset") }
    assertEquals(TYPE_BLUETOOTH_SCO, mic.input(inputs))
    assertNull(mic.input(listOf(TYPE_BUILTIN_MIC)))
    // Headphones without a mic aren't one.
    assertNull(mic.input(listOf(TYPE_BUILTIN_MIC, TYPE_WIRED_HEADPHONES)))
    assertFalse(mic.settled(TYPE_BUILTIN_MIC))
  }

  @Test fun anUnknownChoiceIsAutomatic() {
    val mic = MicChoice().apply { choose("phone") }
    assertTrue(mic.choose("something newer"))
    assertEquals("auto", mic.choice)
  }

  @Test fun inputsHaveNamesTheServerAccepts() {
    assertEquals("phone", MicChoice.name(TYPE_BUILTIN_MIC))
    assertEquals("bluetooth", MicChoice.name(TYPE_BLUETOOTH_SCO))
    assertEquals("type_99", MicChoice.name(99))
  }
}
