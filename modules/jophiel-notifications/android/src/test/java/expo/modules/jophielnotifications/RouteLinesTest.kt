package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Her lines on a route, said on simulated walks. */
internal class RouteLinesTest : SimulatedWalks() {
  private class Said(val line: GuideLine, val truth: Moment)

  private fun said(
    course: Course, walk: List<Moment>, error: Double, seed: Long, drop: (Int) -> Boolean = { false },
    jump: (Int) -> Boolean = { false },
  ): List<Said> {
    val guide = GuideFollow().also { it.load(GuideTrip("t", 1, linesFor(course.route), route = course.route, byRoute = true)) }
    return seen(course, walk, error, seed, drop, jump).flatMap { (now, seen) ->
      guide.placed(seen.on)
      generateSequence { guide.due(now.s * 1000L) }.map { Said(it, now) }.toList()
    }
  }

  private fun Course.turnAt(step: Int) = begins.getOrNull(step) ?: length

  @Test
  fun everyTurnIsSaidOnce_inOrder_beforeIt() {
    for (course in real()) for (a in asked) {
      val steps = course.route.steps.size
      var missed = 0
      val ahead = ArrayList<Double>()
      for (seed in seeds) {
        val turns = said(course, walk(0.0, course.length), a.error, seed).filter { !it.line.soon }
        val order = turns.map { it.line.routeStep!! }
        assertEquals("${course.name} ${a.error}: in order", order.sorted(), order)
        assertEquals("${course.name} ${a.error}: once", order.distinct(), order)
        missed += steps + 1 - order.size
        // How far they really were from it, for a turn with 20 m of its own before it.
        for (one in turns) {
          val step = one.line.routeStep!!
          if (step > 0 && course.turnAt(step) - course.turnAt(step - 1) > 25) ahead += course.turnAt(step) - one.truth.along
        }
      }
      val late = ahead.count { it < 0 }.toDouble() / ahead.size
      println("lines %-10s %2.0f m: %d of %d missed; said %3.0f / %3.0f / %3.0f m before (5, 50, 95 of 100), %.1f%% past it".format(
        course.name, a.error, missed, seeds.count() * (steps + 1), ahead.at(0.05), ahead.at(0.5), ahead.at(0.95), 100 * late))
      assertTrue("${course.name} ${a.error}: missed $missed", missed <= 0.03 * seeds.count() * (steps + 1))
      assertTrue(ahead.at(0.5) in 12.0..28.0)
      assertTrue(late <= if (a.error <= 10) 0.02 else 0.12)
    }
  }

  @Test
  fun turnedRoundOrOffTheRoute_noTurnIsSaid() {
    // Up to 250 m and back: once it's known they walk back, nothing.
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, 250.0, 20.0)
      val turned = walk.indexOfFirst { it.along > 248 }
      for (seed in seeds) {
        val back = said(course, walk, a.error, seed).filter { it.truth.s > turned + a.turnedAfter }
        assertTrue("${course.name} ${a.error}: ${back.map { it.line.id }}", back.isEmpty())
      }
    }
    // Straight on at a fork, along a street beside the route's next one.
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300, 0 to 300)
    val walk = walk(0.0, 150.0).let { up -> up + (1..60).map { Moment(up.size - 1 + it, up.last().along, 0.0 to 1.3 * it) } }
    for (a in asked) for (seed in seeds) {
      val after = said(course, walk, a.error, seed).filter { it.truth.aside.second > maxOf(30.0, 2.5 * a.error) }
      assertTrue("fork ${a.error}: ${after.map { it.line.id }}", after.isEmpty())
    }
  }

  @Test
  fun aGapOrAJumpSaysNoTurnTwice() {
    for (course in real().filter { it.length > 400 }) for (seed in seeds) {
      val walk = walk(0.0, course.length)
      for (turns in listOf(
        said(course, walk, 10.0, seed, drop = { it in 100..160 }), said(course, walk, 10.0, seed, jump = { it % 60 in 40..43 }),
      )) {
        val order = turns.filter { !it.line.soon }.map { it.line.routeStep!! }
        assertEquals(order.distinct().sorted(), order)
      }
    }
  }
}
