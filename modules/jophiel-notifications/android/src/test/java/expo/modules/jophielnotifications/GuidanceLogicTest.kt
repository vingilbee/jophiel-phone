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

  private fun trip(vararg lines: GuideLine, id: String = "t", revision: Int = 1, repeat: Int = 0) =
    GuideTrip(id, revision, lines.toList(), repeat)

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
    clock += GuideFollow.HOLD_MS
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

  // ---- Maps' own words wait until its step has stayed ----

  /** What is given while Maps shows these steps in turn, `every` ms each, with the timer as [Guidance] runs it. */
  private fun GuideFollow.playing(steps: List<Pair<String, Double?>>, every: Long): List<String> {
    val given = mutableListOf<String>()
    fun ask() { while (true) given += (due() ?: break).id }
    for ((step, metres) in steps) {
      moved(step, metres)
      ask()
      val until = clock + every
      while (true) {
        val next = lookIn(clock) ?: break
        if (clock + next >= until) break
        clock += next
        ask()
      }
      clock = until
    }
    return given
  }

  @Test
  fun mapsGoingBackAndForth_saysNothing_untilOneStays() {
    val follow = GuideFollow()
    follow.load(trip(line("a", source = "maps"), line("b", step = right, source = "maps")))
    // A reroute: two steps, 0.5 s each for 20 s, every one "0 m" away.
    val flips = (0 until 40).map { (if (it % 2 == 0) left else right) to 0.0 }
    assertEquals(emptyList<String>(), follow.playing(flips, 500))
    // The last one stays. No new word from Maps: the timer alone gives it, once, on time.
    val stayed = clock - 500
    assertEquals(listOf("b"), follow.playing(listOf(right to 0.0), 1_600))
    assertTrue(clock - stayed <= GuideFollow.HOLD_MS + 100)
    assertEquals(emptyList<String>(), follow.playing(listOf(right to 0.0), 30_000))
  }

  @Test
  fun threeStepsInTurnSayNothingEither() {
    val follow = GuideFollow()
    val words = listOf(left, right, "Example Rd")
    follow.load(trip(*words.map { line(it, step = it, source = "maps") }.toTypedArray()))
    assertEquals(emptyList<String>(), follow.playing((0 until 40).map { words[it % 3] to 0.0 }, 500))
  }

  @Test
  fun aRealShortStepIsSaidOnceItStayed_andANormalTurnIsNotLate() {
    val short = GuideFollow()
    short.load(trip(line("maps", source = "maps")))
    assertEquals(listOf("maps"), short.playing(listOf(left to 8.0), 2_500))
    val normal = at(left, 120.0, trip(line("maps", source = "maps")))
    clock += 60_000
    normal.moved(left, 15.0)
    assertEquals("maps", normal.due()?.id)
    // Maps' notification blinking on one step isn't another step: no second wait.
    val blinked = at(left, 120.0, trip(line("maps", source = "maps")))
    clock += 60_000
    blinked.moved(null, null)
    clock += 500
    blinked.moved(left, 15.0)
    assertEquals("maps", blinked.due()?.id)
  }

  @Test
  fun herOwnLineDoesNotWait() {
    val follow = at(left, 0.0, trip(line("maps", source = "maps"), line("hers")))
    assertEquals("hers", follow.due()?.id)
    assertNull(follow.lookIn(clock))
  }

  // ---- The same words twice in a row ----

  private fun GuideFollow.after(ms: Long, step: String?, metres: Double?, progress: Int? = null): Boolean {
    clock += ms
    return moved(step, metres, progress)
  }

  @Test
  fun closeAndThenFarInTheSameWords_isTheNextTurn_saidToo() {
    val follow = at(left, 50.0, trip(line("a")))
    follow.after(20_000, left, 10.0)
    assertEquals("a", follow.due()?.id)
    assertFalse(follow.after(5_000, left, 80.0))
    assertTrue(follow.after(3_000, left, 76.0))
    assertEquals(1, follow.repeat)
    // The backend's lines are still the last turn's until it has heard.
    follow.load(trip(line("late"), revision = 2))
    follow.after(40_000, left, 10.0)
    assertNull(follow.due())
    follow.load(trip(line("b"), revision = 3, repeat = 1))
    assertEquals("b", follow.due()?.id)
    // And a third.
    follow.after(5_000, left, 90.0)
    follow.after(2_000, left, 88.0)
    assertEquals(2, follow.repeat)
    follow.after(2_000, right, 60.0)
    assertEquals(0, follow.repeat)
  }

  @Test
  fun aFlickerOfTheDistanceIsNoNewTurn() {
    val follow = at(left, 12.0, trip(line("a")))
    assertEquals("a", follow.due()?.id)
    assertFalse(follow.after(1_000, left, 160.0))
    assertFalse(follow.after(1_500, left, 11.0))
    assertFalse(follow.after(60_000, left, 9.0))
    assertEquals(0, follow.repeat)
    assertTrue(follow.wanted("a"))
  }

  @Test
  fun aRoundedDistanceWobblingIsNoNewTurn() {
    val follow = at(left, 122.0, trip(line("a")))
    listOf(137.0, 122.0, 165.0, 60.0, 75.0, 55.0, 61.0).forEach { assertFalse(follow.after(3_000, left, it)) }
    // Walking back the way they came: further by a little at a time.
    listOf(70.0, 85.0, 100.0, 120.0).forEach { assertFalse(follow.after(10_000, left, it)) }
    assertEquals(0, follow.repeat)
  }

  @Test
  fun waitingAtALightCloseToTheTurnIsNoNewTurn() {
    val follow = at(left, 50.0, trip(line("a")), progress = 100)
    follow.after(5_000, left, null, progress = 104)
    follow.after(90_000, left, 50.0, progress = 100)
    follow.after(90_000, left, 55.0, progress = 98)
    follow.after(5_000, left, 55.0, progress = 98)
    assertEquals(0, follow.repeat)
  }

  @Test
  fun mapsCountPastTheTurn_isTheNextOne_evenWithNoDistance() {
    val follow = at(left, 46.0, trip(line("a")), progress = 38)
    follow.after(20_000, left, null, progress = 70)
    assertEquals("a", follow.due()?.id)
    // At the point (84) and a little past it: Maps may only be slow to change its words.
    assertFalse(follow.after(10_000, left, null, progress = 94))
    assertFalse(follow.after(4_000, left, null, progress = 99))
    assertTrue(follow.after(3_000, left, null, progress = 103))
    assertEquals(1, follow.repeat)
    follow.load(trip(line("b"), revision = 2, repeat = 1))
    // Too short for a distance: it's at hand.
    assertEquals("b", follow.due()?.id)
  }

  @Test
  fun aGlitchOfMapsCountIsNoNewTurn() {
    val follow = at(left, 61.0, trip(line("a")), progress = 32)
    assertFalse(follow.after(1_000, left, null, progress = 285))
    assertFalse(follow.after(200, left, null, progress = 40))
    assertFalse(follow.after(5_000, left, null, progress = 50))
    assertEquals(0, follow.repeat)
  }

  @Test
  fun missedTheTurnAndReroutedToOneInTheSameWords() {
    val follow = at(left, 20.0, trip(line("a", metres = 25)))
    assertEquals("a", follow.due()?.id)
    follow.after(3_000, "Rerouting...", null)
    follow.after(2_000, left, 180.0)
    assertEquals(0, follow.repeat)
    assertTrue(follow.after(2_500, left, 178.0))
    assertEquals(1, follow.repeat)
  }

  // ---- "Rerouting..." ----

  @Test
  fun mapsWordsAreOnlyForAStepItGaveADistanceFor() {
    val follow = at("Rerouting...", null, trip(line("maps", step = "Rerouting...", source = "maps")))
    clock += 60_000
    assertNull(follow.due())
    // One it did, and stopped saying it for the last stretch.
    val turn = at(left, 40.0, trip(line("maps", source = "maps")))
    clock += 10_000
    turn.moved(left, null)
    clock += 20_000
    assertEquals("maps", turn.due()?.id)
  }

  // ---- By the route ----

  /** Turns at 0, 100, 120 and 300 m, the destination at 400. */
  private val road = listOf(0.0, 100.0, 120.0, 300.0, 400.0)
  private val route = Route("r", listOf(RouteStep("w", null, listOf(LatLng(0.0, 0.0), LatLng(0.0, 1.0)))))

  private fun on(id: String, step: Int, metres: Int = 20, soon: Boolean = false) =
    GuideLine(id, "words", "her", soon, metres, "words", "{}", routeStep = step)

  private fun byRoute(vararg lines: GuideLine, revision: Int = 1, route: Route = this.route) =
    GuideTrip("t", revision, lines.toList(), route = route, byRoute = true)

  private fun GuideFollow.at(along: Double, coming: Boolean = true, route: String = "r") =
    placed(OnRoute(route, along, road, coming))

  private fun GuideFollow.given(): List<String> = generateSequence { due()?.id }.toList()

  @Test
  fun aLineForAStepGoesByWhereTheyAre_whateverMapsShows() {
    val follow = at("Rerouting...", null, byRoute(on("soon", 1, 60, soon = true), on("now", 1), on("end", 4)))
    assertNull(follow.due())
    follow.at(30.0)
    follow.moved(right, 0.0)
    clock += 10_000
    assertNull(follow.due())
    follow.at(41.0)
    assertEquals(listOf("soon"), follow.given())
    follow.moved(null, null)
    assertTrue(follow.wanted("soon"))
    follow.at(81.0)
    assertEquals(listOf("now"), follow.given())
    assertFalse(follow.wanted("soon"))
    assertEquals(19.0, follow.metresOf("now")!!, 0.0)
    follow.at(95.0)
    follow.started("now", clock)
    assertEquals(5.0, follow.metresOf("now")!!, 0.0)
    follow.at(379.0)
    assertNull(follow.due())
    follow.at(381.0)
    assertEquals(listOf("end"), follow.given())
  }

  @Test
  fun aLineIsNotBeforeTheTurnAheadOfItsOwn_norOnceItIsBehind() {
    val follow = at(left, 50.0, byRoute(on("a", 1), on("b", 2, 60)))
    follow.at(85.0)
    assertEquals(listOf("a"), follow.given())
    follow.at(100.0)
    assertEquals(listOf("b"), follow.given())
    // Two turns some metres apart are one place to GPS: the second may go a little early, never before the first.
    val close = listOf(0.0, 100.0, 106.0)
    val pair = at(left, 50.0, byRoute(on("first", 1, 10), on("second", 2)))
    fun near(along: Double) = pair.placed(OnRoute("r", along, close))
    near(89.0)
    assertNull(pair.due())
    near(90.0)
    assertEquals(listOf("first", "second"), pair.given())
    // Told late: just past the turn it still goes, well past it doesn't, and a heads-up not at all.
    for ((along, said) in listOf(109.0 to listOf("now"), 111.0 to emptyList())) {
      val next = at(left, 50.0, byRoute(on("now", 1), on("soon", 1, soon = true)))
      next.at(along)
      assertEquals(said, next.given())
    }
    // The way out begins where they stand.
    val out = at(left, 50.0, byRoute(on("out", 0)))
    out.at(25.0)
    assertEquals(listOf("out"), out.given())
    out.at(31.0)
    assertFalse(out.wanted("out"))
  }

  @Test
  fun aLineForTheVeryPoint_goesFromAsNearAsGpsCanTell() {
    val follow = at(left, 50.0, byRoute(on("there", 4, 0)))
    follow.at(389.0)
    assertNull(follow.due())
    follow.at(391.0)
    assertEquals(listOf("there"), follow.given())
  }

  @Test
  fun offTheRouteWalkingBackOrWithoutGps_nothingIsSaid() {
    val follow = at(left, 5.0, byRoute(on("now", 1)))
    follow.at(90.0, coming = false)
    assertNull(follow.due())
    follow.placed(null)
    assertNull(follow.due())
    follow.at(90.0, route = "another")
    assertNull(follow.due())
    follow.at(90.0)
    assertEquals(listOf("now"), follow.given())
  }

  @Test
  fun aTurnIsSaidOnce_acrossANewLineForItAndLosingGps() {
    val follow = at(left, 90.0, byRoute(on("a", 1)))
    follow.at(85.0)
    assertEquals(listOf("a"), follow.given())
    follow.load(byRoute(on("b", 1), revision = 2))
    assertNull(follow.due())
    // Without GPS the same line comes as the one for the step Maps shows: given already.
    follow.placed(null)
    follow.load(trip(line("a"), revision = 3))
    follow.moved(left, 10.0)
    assertNull(follow.due())
    // Never said and replaced: the new one takes its place.
    val other = at(left, 90.0, byRoute(on("old", 1)))
    other.at(85.0)
    assertEquals(listOf("old"), other.given())
    other.load(byRoute(on("new", 1), revision = 2))
    assertTrue(other.replaced("old"))
    assertEquals(listOf("new"), other.given())
  }

  @Test
  fun anotherRouteBeginsItsTurnsAnew() {
    val follow = at(left, 90.0, byRoute(on("a", 1)))
    follow.at(85.0)
    assertEquals(listOf("a"), follow.given())
    follow.load(byRoute(on("b", 1), revision = 2, route = route.copy(id = "r2")))
    assertNull(follow.due())
    follow.at(85.0, route = "r2")
    assertEquals(listOf("b"), follow.given())
  }

  @Test
  fun whatIsShownGoesOnceItsTurnIsWellBehind() {
    val follow = at(left, 90.0, byRoute(on("a", 1)))
    follow.at(85.0)
    follow.due()
    follow.at(115.0)
    assertFalse(follow.behind("a"))
    follow.at(121.0)
    assertTrue(follow.behind("a"))
  }

  // ---- GPS too poor ----

  @Test
  fun tooPoorOnlyAfterAWhile_andGoodAgainOnlyAfterAWhile() {
    val trust = RouteTrust(0)
    for (s in 1..20) assertTrue(trust.fix(s * 1000L, 8.0, 1.0))
    assertTrue(trust.fix(22_000, 80.0, 0.9))
    assertTrue(trust.fix(24_000, 8.0, 1.0))
    // None coming, or bad ones.
    assertTrue(trust.look(34_000))
    assertFalse(trust.look(34_001))
    assertFalse(trust.fix(40_000, 8.0, 0.4))
    assertFalse(trust.fix(41_000, 8.0, 1.0))
    assertFalse(trust.fix(44_000, 8.0, 1.0))
    assertTrue(trust.fix(46_000, 8.0, 1.0))
    // From the start: it has as long to come.
    assertTrue(RouteTrust(1_000).look(11_000))
    assertFalse(RouteTrust(1_000).look(11_001))
  }

  // ---- A line due before its audio is made ----

  @Test
  fun onACallADueLineWaitsForItsAudio_andIsThenSaid() {
    val silent = on("out", 0).copy(hasAudio = false)
    val follow = at(left, 50.0, byRoute(silent, on("a", 1)))
    follow.at(0.0)
    assertNull(follow.due(clock, onCall = true))
    assertTrue(follow.awaitingAudio)
    assertEquals(1_000L, follow.lookIn(clock))
    clock += 2_000
    follow.load(byRoute(on("out", 0), on("a", 1), revision = 2))
    assertFalse(follow.awaitingAudio)
    assertEquals("out", follow.due(clock, onCall = true)?.id)
    assertNull(follow.due(clock, onCall = true))
  }

  @Test
  fun audioThatNeverComes_theLineIsHandedOverToBeShown() {
    val follow = at(left, 50.0, byRoute(on("out", 0).copy(hasAudio = false)))
    follow.at(0.0)
    assertNull(follow.due(clock, onCall = true))
    clock += GuideFollow.AUDIO_WAIT_MS - 1
    assertNull(follow.due(clock, onCall = true))
    clock += 1
    assertEquals("out", follow.due(clock, onCall = true)?.id)
  }

  @Test
  fun withNoCallItIsShownAtOnce_andByMapsTheSameHolds() {
    val shown = at(left, 50.0, byRoute(on("out", 0).copy(hasAudio = false)))
    shown.at(0.0)
    assertEquals("out", shown.due(clock)?.id)
    val follow = at(left, 10.0, trip(line("now").copy(hasAudio = false)))
    assertNull(follow.due(clock, onCall = true))
    follow.load(trip(line("now"), revision = 2))
    assertEquals("now", follow.due(clock, onCall = true)?.id)
  }
}
