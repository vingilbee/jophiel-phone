package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidanceLogicTest {
  private val left = "Turn left onto Example St"
  private val right = "Turn right"

  private fun line(id: String, step: String = left, soon: Boolean = false, metres: Int = 15, source: String = "her") =
    GuideLine(id, step, source, soon, metres, "words", "{}")

  private fun trip(vararg lines: GuideLine, id: String = "t", revision: Int = 1) = GuideTrip(id, revision, lines.toList())

  private var clock = 0L

  private fun GuideFollow.moved(step: String?, metres: Double?, progress: Int? = null) =
    moved(step?.let { Navigation(it, metres?.let { m -> "${m.toInt()} m" }, null, progress, 900) }, clock)

  private fun GuideFollow.due() = due(clock)

  private fun at(step: String?, metres: Double?, trip: GuideTrip?, progress: Int? = null) = GuideFollow().also {
    it.load(trip)
    it.moved(step, metres, progress)
  }

  @Test
  fun eachLineAtItsDistanceOnce() {
    val follow = at(left, 200.0, trip(line("soon", soon = true, metres = 80), line("now")))
    assertNull(follow.due())
    follow.moved(left, 80.0)
    assertEquals("soon", follow.due()?.id)
    assertNull(follow.due())
    follow.moved(left, 40.0)
    assertNull(follow.due())
    follow.moved(left, 12.0)
    assertEquals("now", follow.due()?.id)
    follow.moved(left, 5.0)
    assertNull(follow.due())
  }

  @Test
  fun aDistanceThatJumpedPastStillCounts_andTheTurnOvertakesTheHeadsUp() {
    val follow = at(left, 300.0, trip(line("soon", soon = true, metres = 80), line("now")))
    follow.moved(left, 10.0)
    assertEquals("now", follow.due()?.id)
    assertNull(follow.due())
  }

  @Test
  fun aWaitingHeadsUpIsOverOnceTheTurnIsDue() {
    val follow = at(left, 60.0, trip(line("soon", soon = true, metres = 80), line("now")))
    follow.due()
    assertTrue(follow.wanted("soon"))
    follow.moved(left, 10.0)
    follow.due()
    assertFalse(follow.wanted("soon"))
    assertTrue(follow.wanted("now"))
  }

  @Test
  fun theWrongStepIsNeverSaid() {
    val follow = at(right, 10.0, trip(line("now")))
    assertNull(follow.due())
    follow.moved(null, null)
    clock += 60_000
    assertNull(follow.due())
  }

  @Test
  fun aLineForALaterStepIsReadyAsSoonAsMapsShowsIt() {
    val follow = at(left, 10.0, trip(line("a"), line("b", step = "turn  RIGHT", metres = 30)))
    assertEquals("a", follow.due()?.id)
    follow.moved(right, 25.0)
    assertEquals("b", follow.due()?.id)
    assertFalse(follow.wanted("a"))
  }

  @Test
  fun herLateLineDoesNotRepeatWhatMapsAlreadySaid() {
    val follow = at(left, 14.0, trip(line("maps", source = "maps")))
    assertEquals("maps", follow.due()?.id)
    follow.load(trip(line("hers"), revision = 2))
    assertNull(follow.due())
    // The step's notification going and coming back (a reroute check) is still the same step.
    follow.moved(null, null)
    follow.moved(left, 12.0)
    assertNull(follow.due())
  }

  @Test
  fun aReplacedLineGivesItsPlaceToTheNewOne() {
    val follow = at(left, 60.0, trip(line("old", soon = true, metres = 80)))
    follow.due()
    assertFalse(follow.replaced("old"))
    follow.load(trip(line("new", soon = true, metres = 80), revision = 2))
    assertFalse(follow.wanted("old"))
    assertTrue(follow.replaced("old"))
    assertEquals("new", follow.due()?.id)
  }

  @Test
  fun anOlderAnswerIsIgnored_andStoppingEndsEverything() {
    val follow = at(left, 60.0, trip(line("new"), revision = 5))
    follow.load(trip(line("old"), revision = 4))
    assertEquals(listOf("new"), follow.waiting.map { it.id })
    follow.moved(left, 10.0)
    follow.due()
    follow.load(null)
    assertFalse(follow.wanted("new"))
    assertFalse(follow.guiding)
  }

  @Test
  fun theDistanceKeptIsWhereItStarted() {
    val follow = at(left, 78.0, trip(line("soon", soon = true, metres = 80)))
    follow.due()
    follow.moved(left, 50.0)
    assertEquals(78.0, follow.metresOf("soon")!!, 0.0)
    follow.started("soon", clock)
    assertEquals(50.0, follow.metresOf("soon")!!, 0.0)
  }

  @Test
  fun whenMapsStopsGivingTheDistance_itsOwnCountOfMetresTimesTheTurn() {
    val follow = at(left, 61.0, trip(line("now")), progress = 200)
    clock += 1_000
    follow.moved(left, 61.0, progress = 204)
    // Standing at a light: time passes, nothing is said.
    clock += 90_000
    follow.moved(left, null, progress = 215)
    assertNull(follow.due())
    follow.moved(left, null, progress = 245)
    assertNull(follow.due())
    follow.moved(left, null, progress = 246)
    assertEquals("now", follow.due()?.id)
    assertEquals(15.0, follow.metresOf("now")!!, 0.0)
  }

  @Test
  fun withoutThatCount_walkingPaceTimesIt() {
    val follow = at(left, 50.0, trip(line("now")))
    follow.moved(left, null)
    assertTrue(follow.untold)
    clock += 20_000
    assertNull(follow.due())
    clock += 5_000
    assertEquals("now", follow.due()?.id)
    assertFalse(follow.untold)
  }

  @Test
  fun aStepWithNoDistanceIsAtHand_onceItStays() {
    val follow = at("Rerouting...", null, trip(line("maps", step = "Rerouting..."), line("now")))
    assertNull(follow.due())
    clock += 1_000
    follow.moved(left, null)
    assertNull(follow.due())
    clock += GuideFollow.HELD_MS
    assertEquals("now", follow.due()?.id)
    assertNull(follow.metresOf("now"))
  }

  @Test
  fun aFlickerToAnotherStepAndBackSaysNothingTwice() {
    val follow = at(left, 10.0, trip(line("a")))
    assertEquals("a", follow.due()?.id)
    clock += 1_000
    follow.moved(right, 160.0)
    clock += 2_000
    follow.moved(left, 9.0)
    assertTrue(follow.wanted("a"))
    follow.load(trip(line("again"), revision = 2))
    assertNull(follow.due())
    // Really left, and later back on the same words: a new turn.
    follow.moved(right, 160.0)
    clock += 60_000
    follow.moved(left, 9.0)
    assertEquals("again", follow.due()?.id)
  }
}
