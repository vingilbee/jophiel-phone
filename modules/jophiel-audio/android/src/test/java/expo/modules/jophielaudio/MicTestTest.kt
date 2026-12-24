package expo.modules.jophielaudio

import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicTestTest {
  @Test fun unprocessedOnlyWhereThePhoneHasIt() {
    val plain = MicTest.steps(unprocessed = false)
    assertEquals(listOf("headphones_now", "headphones_effects_off", "headphones_recognition", "phone_now"), plain.map { it.key })
    assertEquals(plain.size + 1, MicTest.steps(unprocessed = true).size)
    // Only the two "as now" recordings use the effects and the silent track, as a call does.
    assertEquals(listOf("headphones_now", "phone_now"), plain.filter { it.effects }.map { it.key })
    assertEquals(listOf("headphones_now", "phone_now"), plain.filter { it.silence }.map { it.key })
  }

  @Test fun eachStepKnowsItsMic() {
    val steps = MicTest.steps(unprocessed = false)
    assertTrue(MicTest.rightMic(steps.first(), TYPE_BLUETOOTH_SCO))
    assertFalse(MicTest.rightMic(steps.first(), TYPE_BUILTIN_MIC))
    assertFalse(MicTest.rightMic(steps.first(), null))
    assertTrue(MicTest.rightMic(steps.last(), TYPE_BUILTIN_MIC))
    assertFalse(MicTest.rightMic(steps.last(), TYPE_BLUETOOTH_SCO))
  }

  @Test fun sentencesComeOneAfterTheOther() {
    val script = MicTest.plainScript(2_000, 3_500, 5)
    assertEquals(listOf(-1, 0, 1, 2, 3, 4), script.map { it.cue })
    assertEquals(312_000, script.sumOf { MicTest.samples(it.ms) })
  }

  @Test fun asACallSheTalksBeforeEachSentence() {
    val script = MicTest.callScript(quietMs = 2_000, sentenceMs = 3_500, sentences = 2, herMs = 6_000, waitMs = 12_000)
    val her = MicTest.CUE_HER
    assertEquals(listOf(-1, her, 0, her, 1, -1, 1), script.map { it.cue })
    assertEquals(12_000, script[5].ms)
  }

  @Test fun asACallTheFirstRecordingIsWithoutTheSilentTrack() {
    val steps = MicTest.callSteps()
    assertEquals(listOf("headphones_no_silence", "headphones_now", "phone_now"), steps.map { it.key })
    assertEquals(listOf(false, true, true), steps.map { it.silence })
    // The control differs in nothing else.
    assertEquals(listOf(steps[0].phoneMic, steps[0].source, steps[0].effects), listOf(steps[1].phoneMic, steps[1].source, steps[1].effects))
  }

  @Test fun aWavFile() {
    val wav = MicTest.wav(shortArrayOf(1, -2))
    assertEquals(48, wav.size)
    assertEquals("RIFF", String(wav, 0, 4))
    assertEquals("data", String(wav, 36, 4))
    assertArrayEquals(byteArrayOf(1, 0, -2, -1), wav.copyOfRange(44, 48))
  }
}
