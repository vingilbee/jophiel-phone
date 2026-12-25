package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** The whole of a wrong way, simulated: it's known, another route is read from there ([RouteWalk]), and followed. */
internal class RouteAgainTest : SimulatedWalks() {
  /** `steps` in this course's metres, as a course of its own. */
  private fun Course.sub(name: String, steps: List<List<Pair<Double, Double>>>) =
    Course(name, Route(name, steps.map { step -> RouteStep("words", "TURN", step.map { (x, y) -> point(x, y) }) }))

  /** What Google gives from a place on it: back along the way there, then the rest. `from`: where they stand. */
  private fun Course.onFrom(along: Double, from: Pair<Double, Double>): Course {
    val turns = (begins + length).filter { it > along + 1 }
    fun stretch(a: Double, b: Double) = generateSequence(a) { (it + 5).takeIf { next -> next < b } }.map { at(it) }.toList() + at(b)
    val starts = listOf(along) + turns.dropLast(1)
    return sub("again", starts.zip(turns) { a, b -> stretch(a, b) }.mapIndexed { i, one -> if (i == 0) listOf(from) + one else one })
  }

  private class Again(
    /** Seconds from going wrong to knowing it, and to hearing the new way out. */
    val known: Int, val heard: Int,
    /** The new route's turn lines in the order given, and how far before their turn they were then. */
    val order: List<Int>, val ahead: List<Double>, val turns: Int,
    /** How often that one was left. */
    val leftAgain: Int,
    /** Which way she reads they go 4 s after it came: right, wrong or not known. */
    val soon: List<Boolean?>, val why: Left,
  )

  /**
   * Walked to `wrongAt`, then on by `wrong` (metres in the course's own). When that's known: 4 s for another route from
   * where they are, 10 more for her lines; they turn round 7 s after its way out is given, and follow it to the end.
   */
  private fun again(
    course: Course, wrongAt: Double, error: Double, seed: Long, replay: Boolean = true,
    rest: Double = wrongAt, wrong: (Double) -> Pair<Double, Double>, back: (Double) -> Double = { rest },
  ): Again? {
    val gps = Gps(error, seed)
    val fixes = ArrayDeque<Fix>()
    var walk = RouteWalk(course.route, 0)
    val guide = GuideFollow().also { it.load(GuideTrip("t", 1, linesFor(course.route), route = course.route, byRoute = true)) }
    var s = 0
    var here = course.at(0.0)
    var next: Course? = null
    var readAt = 0
    var linesAt = 0
    var turnAt = Int.MAX_VALUE
    var on = 0.0 // along the new route, once they follow it
    val began = (wrongAt / 1.3).toInt()
    var known = -1
    var heard = -1
    var why: Left? = null
    val order = ArrayList<Int>()
    val ahead = ArrayList<Double>()
    val soon = ArrayList<Boolean?>()
    var leftAgain = 0
    var joined = false
    while (s < 3000) {
      s++
      val route = next
      here = when {
        s <= began -> course.at(1.3 * s)
        s < turnAt || route == null -> wrong(1.3 * (s - began))
        !joined -> { // back to where the new route begins
          val start = route.at(0.0).let { (x, y) -> route.point(x, y) }.let { p -> course.metres(p) }
          val far = hypot(start.first - here.first, start.second - here.second)
          if (far <= 1.3) { joined = true; start } else here.first + (start.first - here.first) * 1.3 / far to here.second + (start.second - here.second) * 1.3 / far
        }
        else -> { on += 1.3; if (on >= route.length) break; route.at(on).let { (x, y) -> course.metres(route.point(x, y)) } }
      }
      if (route == null && s - began > 300) return null
      if (known >= 0 && s == readAt) {
        val gone = 1.3 * (s - 2 - began)
        next = course.onFrom(back(gone), wrong(gone))
        walk = RouteWalk(next.route, s * 1000L, if (replay) fixes.toList() else emptyList())
        linesAt = s + 10
        guide.load(GuideTrip("t", 2, emptyList(), route = next.route, byRoute = true))
        guide.placed(walk.seen?.on)
      }
      if (next != null && s == linesAt) guide.load(GuideTrip("t", 3, linesFor(next.route), route = next.route, byRoute = true))
      val fix = gps.fix(s, course, here.first, here.second) ?: continue
      fixes.addLast(fix)
      while (fix.at - fixes.first().at > RouteWalk.RECENT_MS) fixes.removeFirst()
      val seen = walk.fix(fix)!!
      guide.placed(seen.on)
      if (next == null && known < 0 && seen.left != null) {
        assertTrue("known before it was wrong", s > began)
        known = s - began
        why = seen.left
        readAt = s + 4
      }
      if (next != null) {
        if (seen.left != null) leftAgain++
        if (s - readAt in 3..5) soon += seen.where?.walked?.let { it == Going.AGAINST }
        for (line in generateSequence { guide.due(s * 1000L) }) {
          if (line.soon) continue
          val step = line.routeStep!!
          if (step == 0) { heard = s - began; turnAt = s + 7 }
          order += step
          if (step > 0) ahead += (next.begins.getOrNull(step) ?: next.length) - on
        }
      }
    }
    return Again(known, heard, order, ahead, next!!.route.steps.size + 1, leftAgain, soon, why!!)
  }

  private fun told(what: String, error: Double, all: List<Again?>) {
    val some = all.filterNotNull()
    fun List<Int>.mid(share: Double) = sorted()[((size - 1) * share).toInt()]
    val soon = some.flatMap { it.soon }
    println("%-13s %2.0f m: known in %d of %d after %d / %d s (%s), new way out heard after %d / %d s; turns missed %d of %d, said %.0f / %.0f / %.0f m before; left again in %d; which way at once: right %.0f%%, wrong %.0f%%".format(
      what, error, some.size, all.size, some.map { it.known }.mid(0.5), some.map { it.known }.mid(0.9),
      some.groupingBy { it.why }.eachCount(), some.map { it.heard }.mid(0.5), some.map { it.heard }.mid(0.9),
      some.sumOf { it.turns - it.order.size }, some.sumOf { it.turns }, some.flatMap { it.ahead }.at(0.05), some.flatMap { it.ahead }.at(0.5), some.flatMap { it.ahead }.at(0.95),
      some.count { it.leftAgain > 0 }, 100.0 * soon.count { it == true } / soon.size, 100.0 * soon.count { it == false } / soon.size))
  }

  private fun holds(what: String, error: Double, all: List<Again?>) {
    told(what, error, all)
    val some = all.filterNotNull()
    assertEquals("$what $error: known", all.size, some.size)
    for (one in some) {
      assertEquals("$what $error: once and in order", one.order.distinct().sorted(), one.order)
      assertEquals("$what $error: the way out first", 0, one.order.firstOrNull())
    }
    assertTrue("$what $error: missed", some.sumOf { it.turns - it.order.size } <= 0.03 * some.sumOf { it.turns })
    assertTrue("$what $error: left again", some.count { it.leftAgain > 0 } <= some.size / 20)
    val soon = some.flatMap { it.soon }
    assertTrue("$what $error: which way at once", soon.count { it == true } >= (if (error <= 10) 0.85 else 0.4) * soon.size)
    assertTrue("$what $error: the wrong way", soon.count { it == false } <= 0.02 * soon.size)
  }

  @Test
  fun straightOnAtAFork_anotherRouteIsReadAndFollowed() {
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300, 350 to 300)
    for (a in asked) holds("fork", a.error, (1L..30L).map { again(course, 150.0, a.error, it, wrong = { m -> 0.0 to 150 + m }) })
  }

  @Test
  fun turnedRoundOnTheRoute_anotherRouteIsReadAndFollowed() {
    for (a in asked) holds("turned round", a.error, real().filter { it.length > 400 }.flatMap { course ->
      seeds.map { again(course, 250.0, a.error, it, wrong = { m -> course.at(250 - m) }, back = { m -> 250 - m }) }
    })
  }

  @Test
  fun offTheWrongWayFromTheStart_anotherRouteIsReadAndFollowed() {
    for (a in asked) holds("wrong start", a.error, real().flatMap { course ->
      seeds.map { again(course, 0.0, a.error, it, wrong = { m -> course.at(-m) }, back = { 0.0 }) }
    })
  }

  @Test
  fun withoutThePositionsJustBefore_whichWayTheyGoIsntKnownAtOnce() {
    // What a new route is begun with them for: [holds] asks for the way at once.
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300, 350 to 300)
    val all = (1L..10L).map { again(course, 150.0, 10.0, it, replay = false, wrong = { m -> 0.0 to 150 + m }) }
    told("without", 10.0, all)
    assertTrue(all.filterNotNull().flatMap { it.soon }.all { it == null })
  }
}
