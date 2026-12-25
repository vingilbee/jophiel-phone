package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When they've left the route ([RouteLeft]), and above all when they haven't, on simulated walks. */
internal class RouteLeftTest : SimulatedWalks() {
  private fun lefts(seen: List<Pair<Moment, Seen>>) = seen.filter { it.second.left != null }

  @Test
  fun onTheirWayTheyNeverLeaveIt() {
    for (a in asked) {
      var walks = 0
      var false_ = 0
      for (course in real()) for (seed in seeds) {
        val half = course.length / 2
        for (seen in listOf(
          seen(course, walk(0.0, course.length), a.error, seed),
          seen(course, walk(0.0, course.length), a.error, seed + 100, jump = { it % 60 in 40..43 }),
          seen(course, walk(0.0, course.length), a.error, seed + 200, drop = { it in 100..160 }),
          // Stood for two minutes, and a few steps back to look at something.
          seen(course, walk(0.0, half, half, wait = 120).let { w -> w + walk(half, course.length).map { Moment(it.s + w.size, it.along) } }, a.error, seed + 300),
          seen(course, walk(0.0, half, half - 8, course.length), a.error, seed + 400),
          // Not set off yet.
          seen(course, walk(0.0, 0.0, wait = 150), a.error, seed + 500),
        )) {
          walks++
          if (lefts(seen).isNotEmpty()) false_++
        }
      }
      println("on their way, %.0f m: left in %d of %d walks".format(a.error, false_, walks))
      assertTrue("${a.error}: $false_ of $walks", false_ <= if (a.error <= 10) walks / 200 else walks / 25)
    }
  }

  @Test
  fun pastTheDestinationNothingIsLeft() {
    val course = made("there", 0 to 0, 0 to 150, 100 to 150)
    // On through the door, and on.
    val walk = walk(0.0, course.length).let { up -> up + (1..90).map { Moment(up.size - 1 + it, up.last().along, 1.3 * it to 0.0) } }
    for (a in asked) for (seed in seeds) assertTrue(lefts(seen(course, walk, a.error, seed)).isEmpty())
  }

  @Test
  fun poorGpsLeavesNothing() {
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300)
    val walk = walk(0.0, 150.0).let { up -> up + (1..90).map { Moment(up.size - 1 + it, up.last().along, 0.0 to 1.3 * it) } }
    for (seed in seeds) assertTrue(lefts(seen(course, walk, 40.0, seed)).isEmpty())
  }

  // ---- The rules, one by one ----

  @Test
  fun aNewRouteIsntLeftBeforeItCouldBeHeard_andArrivedLeavesNothing() {
    fun place(along: Double, off: Double, going: Going?) = Place(0, along, 10.0, off, going, 1.0)
    val fresh = RouteLeft(100_000, 300.0)
    // Positions from before it say which way, not that it's left.
    assertNull(fresh.fix(90_000, place(50.0, 60.0, Going.AGAINST), 5.0, true))
    for (s in 100..138 step 2) assertNull(fresh.fix(s * 1000L, place(150.0 - s, 2.0, Going.AGAINST), 5.0, true))
    assertEquals(Left.AGAINST, (140..150 step 2).map { fresh.fix(it * 1000L, place(150.0 - it, 2.0, Going.AGAINST), 5.0, true) }.last())
    // It stays until they're back on it.
    assertEquals(Left.AGAINST, fresh.fix(152_000, place(10.0, 2.0, Going.AGAINST), 5.0, true))
    assertNull(fresh.fix(154_000, place(12.0, 2.0, Going.WITH), 5.0, true))
    // Nor when GPS is too poor to say.
    assertNull(fresh.fix(200_000, place(12.0, 90.0, null), 5.0, false))

    val there = RouteLeft(0, 300.0)
    there.fix(60_000, place(285.0, 3.0, Going.WITH), 5.0, true)
    for (s in 62..120 step 2) assertNull(there.fix(s * 1000L, place(299.0, s - 60.0, null), 5.0, true))
  }

  @Test
  fun begunAwayFromItsLine_goingFurtherAwayLeavesIt() {
    // Read in the middle of a square: the line begins 45 m away.
    val left = RouteLeft(0, 300.0)
    fun fix(s: Int, off: Double) = left.fix(s * 1000L, Place(0, 0.0, 50.0, off, null, 1.0), 5.0, true)
    for (s in 0..60 step 2) assertNull(fix(s, 45.0))
    assertEquals(Left.OFF, (62..100 step 2).map { fix(it, 45.0 + (it - 60)) }.last())
  }

  @Test
  fun farFromTheRouteWithGoodGps_itsKnownAndLeft_notTakenForPoorGps() {
    // As on a real walk (2026-12-25): the route begins 75 m from where they are, and they go the other way.
    val course = made("elsewhere", 0 to 0, 0 to 150, 200 to 150)
    val walk = (0..240).map { Moment(it, 0.0, -75 - 1.2 * it to 0.0) }
    for (a in asked.filter { it.error <= 10 }) for (seed in seeds) {
      val seen = seen(course, walk, a.error, seed)
      assertTrue("${a.error}: GPS good all along", seen.all { it.second.on != null })
      assertTrue("${a.error}: told as off it", seen.filter { it.first.s > 10 }.all { it.second.where?.onRoute == false })
      assertTrue("${a.error}: no turn is one they come to", seen.none { it.second.on!!.coming })
      val first = lefts(seen).first()
      assertEquals(Left.OFF, first.second.left)
      assertTrue("${a.error}: after ${first.first.s} s", first.first.s in 40..80)
    }
  }

  @Test
  fun wellBesideTheLine_gpsStaysGood_andTheStepRight() {
    // Across a square, or on the far side of a wide street: 20 m beside it all the way.
    val course = made("square", 0 to 0, 0 to 200, 200 to 200)
    val walk = walk(0.0, 190.0).map { Moment(it.s, it.along, -20.0 to 0.0) }
    for (seed in seeds) {
      val seen = seen(course, walk, 5.0, seed)
      assertTrue(seen.count { it.second.on != null } >= 0.98 * seen.size)
      assertTrue(seen.count { it.second.place.step == 0 } >= 0.9 * seen.size)
      assertTrue(lefts(seen).isEmpty())
    }
  }

  @Test
  fun backAtTheLine_noTurnBeforeItsKnownWhichPartOfItThatIs() {
    val course = made("elsewhere", 0 to 0, 0 to 150, 200 to 150)
    val away = (0..120).map { Moment(it, 0.0, 200 - 1.3 * it to 60.0) }
    for (seed in seeds) for ((_, now) in seen(course, away, 5.0, seed)) {
      if (now.on?.coming == true) assertTrue(now.place.sure >= RouteTrust.LEAST_SURE)
    }
  }
}
