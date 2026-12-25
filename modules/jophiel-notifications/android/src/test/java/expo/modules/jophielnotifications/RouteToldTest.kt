package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** What the backend is told of a walk on a route. */
internal class RouteToldTest : SimulatedWalks() {
  private class Told(val truth: Moment, val where: Whereabouts)

  private fun told(
    course: Course, walk: List<Moment>, error: Double, seed: Long, drop: (Int) -> Boolean = { false },
    jump: (Int) -> Boolean = { false },
  ): List<Told> = seen(course, walk, error, seed, drop, jump).mapNotNull { (now, seen) -> seen.where?.let { Told(now, it) } }

  private fun shareTold(of: List<Told>, right: (Whereabouts) -> Boolean) = of.count { right(it.where) }.toDouble() / of.size

  @Test
  fun standingStillTheWayTheyLastWalkedStays() {
    for (a in asked) {
      val with = ArrayList<Told>()
      val against = ArrayList<Told>()
      val late = ArrayList<Double>()
      for (course in real().filter { it.length > 400 }) for (seed in seeds) {
        val up = walk(0.0, 200.0, 200.0, wait = 120)
        val stood = up.indexOfFirst { it.along > 198 }
        told(course, up, a.error, seed).filter { it.truth.s > stood }.let { with += it
          it.firstOrNull { t -> t.where.stillSince != null }?.let { t -> late += (t.where.stillSince!! / 1000.0 - stood) } }
        val down = walk(0.0, 250.0, 100.0, 100.0, wait = 0).let { w -> w + (1..120).map { Moment(w.size - 1 + it, w.last().along) } }
        val end = down.indexOfLast { it.along > 101.5 }
        against += told(course, down, a.error, seed).filter { it.truth.s > end }
      }
      println("last walked, standing, %.0f m: with %.1f%% (against %.1f%%); back %.1f%% (with %.1f%%); seen standing after %.0f / %.0f s".format(
        a.error, 100 * shareTold(with) { it.walked == Going.WITH }, 100 * shareTold(with) { it.walked == Going.AGAINST },
        100 * shareTold(against) { it.walked == Going.AGAINST }, 100 * shareTold(against) { it.walked == Going.WITH },
        if (late.isEmpty()) -1.0 else late.at(0.5), if (late.isEmpty()) -1.0 else late.at(0.9)))
      assertTrue(shareTold(with) { it.walked == Going.WITH } >= 0.95)
      assertTrue(shareTold(against) { it.walked == Going.AGAINST } >= 0.95)
      assertTrue(late.all { it > 0 })
    }
  }

  @Test
  fun notMovedYetNoWayIsTold_andTheTurnsAreMeasured() {
    for (a in asked) {
      val still = real().flatMap { course -> seeds.flatMap { told(course, walk(0.0, 0.0, wait = 90), a.error, it) } }
      println("not moved, %.0f m: a way told %.1f%%".format(a.error, 100 * shareTold(still) { it.walked != null }))
      assertTrue(shareTold(still) { it.walked != null } <= 0.05)
      for (course in real()) {
        val walked = seeds.flatMap { told(course, walk(0.0, course.length), a.error, it) }
          .filter { it.where.step == course.step(it.truth.along) }
        assertTrue(walked.map { abs(it.where.toTurnM - course.toTurn(it.truth.along)) }.at(0.5) <= a.half + 1)
        assertTrue(walked.map { abs(it.where.sinceTurnM - (it.truth.along - course.begins[it.where.step])) }.at(0.5) <= a.half + 1)
        assertTrue(shareTold(walked) { !it.onRoute } <= 0.01)
      }
    }
  }

  @Test
  fun offTheRouteIsTold_withoutAWay_andAJumpIsnt() {
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300)
    val walk = walk(0.0, 150.0).let { up -> up + (1..90).map { Moment(up.size - 1 + it, up.last().along, 0.0 to 1.3 * it) } }
    for (a in asked) {
      val far = seeds.flatMap { told(course, walk, a.error, it) }.filter { it.truth.aside.second > maxOf(45.0, 3.5 * a.error) }
      assertTrue(shareTold(far) { !it.onRoute } >= 0.9)
      assertTrue(far.filter { !it.where.onRoute }.all { it.where.going == null && it.where.walked == null && it.where.stillSince == null })
      val jumped = seeds.flatMap { told(course, walk(0.0, course.length), a.error, it, jump = { s -> s % 60 in 40..43 }) }
      assertTrue(shareTold(jumped) { !it.onRoute } <= 0.01)
    }
  }

  @Test
  fun longWithoutAPositionTheWayTheyWalkedIsForgotten() {
    val sense = RouteSense(listOf(0.0, 100.0, 200.0))
    fun place(going: Going?) = Place(0, 40.0, 60.0, 2.0, going, 1.0)
    assertEquals(Going.WITH, sense.fix(0, 0, place(Going.WITH), 5.0).walked)
    val still = sense.fix(10_000, 0, place(Going.STOPPED), 5.0)
    assertEquals(listOf<Any?>(Going.STOPPED, Going.WITH, 10_000L), listOf(still.going, still.walked, still.stillSince))
    assertEquals(10_000L, sense.fix(60_000, 0, place(Going.STOPPED), 5.0).stillSince)
    assertNull(sense.fix(400_000, 0, place(null), 5.0).walked)
  }

  @Test
  fun theBackendIsToldAtOnceWhenSomethingChanges_elseNowAndThen() {
    fun said(step: Int = 1, going: Going? = Going.WITH, on: Boolean = true, good: Boolean = true) = WhereTold.Said(
      "r", step, good, if (good) Whereabouts(0, step, 40.0, 10.0, on, 2.0, going, Going.WITH, null, 5.0) else null)
    val told = WhereTold()
    fun next(now: WhereTold.Said, s: Int, onCall: Boolean = true) = told.next(now, s * 1000L, onCall)
    assertEquals(WhereTold.Tell.READ, next(said(), 0))
    assertEquals(WhereTold.Tell.NO, next(said(), 2))
    assertEquals(WhereTold.Tell.PLACE, next(said(), 5))
    assertEquals(WhereTold.Tell.PLACE, next(said(going = Going.STOPPED), 6))
    assertEquals(WhereTold.Tell.PLACE, next(said(going = Going.STOPPED, on = false), 7))
    assertEquals(WhereTold.Tell.NO, next(said(going = Going.STOPPED, on = false), 20, onCall = false))
    assertEquals(WhereTold.Tell.PLACE, next(said(going = Going.STOPPED, on = false), 22, onCall = false))
    // Another step, or GPS too poor: her lines may go by something else. Too poor is told once.
    assertEquals(WhereTold.Tell.READ, next(said(step = 2), 23))
    assertEquals(WhereTold.Tell.READ, next(said(step = 2, good = false), 24))
    assertEquals(WhereTold.Tell.NO, next(said(step = 2, good = false), 90))
    assertEquals(WhereTold.Tell.READ, next(said(step = 2), 91))
    // They've left the route, and come back to it: at once.
    assertEquals(WhereTold.Tell.PLACE, next(said(step = 2).copy(left = Left.OFF), 92))
    assertEquals(WhereTold.Tell.NO, next(said(step = 2).copy(left = Left.OFF), 93))
    assertEquals(WhereTold.Tell.PLACE, next(said(step = 2), 94))
  }
}
