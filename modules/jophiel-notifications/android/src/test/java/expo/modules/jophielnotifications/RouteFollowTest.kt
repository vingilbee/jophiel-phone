package expo.modules.jophielnotifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Simulated walks on real Google routes (test/resources/walking_routes.txt) and on made-up ones, with GPS errors that
 * last like real ones do: each fix is off by a slowly drifting error and a little of its own.
 */
class RouteFollowTest {
  /** A made-up or real route in metres, so a walk can be laid along it. */
  private class Course(val name: String, val route: Route) {
    private val from = route.steps.first().points.first()
    private val eastM = Math.toRadians(1.0) * 6_371_008.8 * cos(Math.toRadians(from.lat))
    private val northM = Math.toRadians(1.0) * 6_371_008.8
    val begins = ArrayList<Double>()
    private val line = ArrayList<DoubleArray>()

    init {
      for (step in route.steps) {
        begins += line.lastOrNull()?.get(2) ?: 0.0
        for (p in step.points) {
          val x = (p.lng - from.lng) * eastM
          val y = (p.lat - from.lat) * northM
          val far = line.lastOrNull()?.let { hypot(x - it[0], y - it[1]) } ?: 0.0
          if (line.isEmpty() || far > 0.01) line += doubleArrayOf(x, y, (line.lastOrNull()?.get(2) ?: 0.0) + far)
        }
      }
    }

    val length = line.last()[2]

    /** East and north of the start; before the start the first street goes on straight back. */
    fun at(along: Double): Pair<Double, Double> {
      val i = (1 until line.size - 1).firstOrNull { line[it][2] >= along } ?: (line.size - 1)
      val (a, b) = line[i - 1] to line[i]
      val part = (along - a[2]) / (b[2] - a[2])
      return a[0] + (b[0] - a[0]) * part to a[1] + (b[1] - a[1]) * part
    }

    fun step(along: Double) = begins.indexOfLast { it <= maxOf(0.0, along) }

    fun toTurn(along: Double) = (begins.getOrNull(step(along) + 1) ?: length) - along

    fun point(x: Double, y: Double) = LatLng(from.lat + y / northM, from.lng + x / eastM)
  }

  /** One moment of a walk: where they really are (metres along; `aside`: off the line, east and north). */
  private class Moment(val s: Int, val along: Double, val aside: Pair<Double, Double> = 0.0 to 0.0)

  private class Seen(val truth: Moment, val place: Place)

  private fun real(): List<Course> {
    val out = ArrayList<Course>()
    var name = ""
    var steps = ArrayList<RouteStep>()
    fun close() { if (steps.isNotEmpty()) out += Course(name, Route(name, steps)) }
    javaClass.classLoader!!.getResourceAsStream("walking_routes.txt")!!.bufferedReader().forEachLine { row ->
      if (row.startsWith("#")) return@forEachLine
      if (row.startsWith("route ")) {
        close()
        name = row.removePrefix("route ")
        steps = ArrayList()
      } else {
        val parts = row.split(" ")
        steps += RouteStep("words", parts[0], parts.drop(1).map { p -> p.split(",").let { LatLng(it[0].toDouble(), it[1].toDouble()) } })
      }
    }
    close()
    return out
  }

  /** Corners in metres, one step per stretch. */
  private fun made(name: String, vararg corners: Pair<Int, Int>): Course {
    val m = 1 / (Math.toRadians(1.0) * 6_371_008.8)
    val points = corners.map { (x, y) -> LatLng(50 + y * m, 10 + x * m / cos(Math.toRadians(50.0))) }
    return Course(name, Route(name, points.zipWithNext { a, b -> RouteStep("words", "TURN", listOf(a, b)) }))
  }

  /** Walked at `pace`, second by second, from `from` to each of `to` in turn, standing `wait` seconds in between. */
  private fun walk(from: Double, vararg to: Double, pace: Double = 1.3, wait: Int = 0): List<Moment> {
    val out = arrayListOf(Moment(0, from))
    for (goal in to) {
      var at = out.last().along
      while (abs(goal - at) > pace) {
        at += if (goal > at) pace else -pace
        out += Moment(out.size, at)
      }
      repeat(wait) { out += Moment(out.size, at) }
    }
    return out
  }

  /**
   * `error`: the radius two fixes in three are inside of, which is also what the phone is told. `drop`: seconds
   * without a fix. `jump`: seconds with one 60 m away.
   */
  private fun follow(
    course: Course, walk: List<Moment>, error: Double, seed: Long,
    drop: (Int) -> Boolean = { false }, jump: (Int) -> Boolean = { false },
    seen: RouteFollow = RouteFollow(course.route),
  ): List<Seen> {
    val random = Random(seed)
    val each = error / 1.5
    val lasting = exp(-1 / 20.0)
    var driftX = random.nextGaussian() * each * 0.9
    var driftY = random.nextGaussian() * each * 0.9
    return walk.mapNotNull { now ->
      val fresh = sqrt(1 - lasting * lasting) * each * 0.9
      driftX = driftX * lasting + random.nextGaussian() * fresh
      driftY = driftY * lasting + random.nextGaussian() * fresh
      if (now.s % 2 != 0 || drop(now.s)) return@mapNotNull null
      val (x, y) = course.at(now.along)
      val way = random.nextDouble() * 2 * PI
      val far = if (jump(now.s)) 60.0 else 0.0
      val point = course.point(
        x + now.aside.first + driftX + random.nextGaussian() * each * 0.4 + far * cos(way),
        y + now.aside.second + driftY + random.nextGaussian() * each * 0.4 + far * sin(way),
      )
      Seen(now, seen.fix(Fix(now.s * 1000L, point.lat, point.lng, error))!!)
    }
  }

  private fun List<Double>.at(share: Double) = sorted()[((size - 1) * share).toInt()]

  private fun share(of: List<Seen>, right: (Seen) -> Boolean) = of.count(right).toDouble() / of.size

  private fun wrongBy(seen: List<Seen>) = seen.map { abs(it.place.alongM - it.truth.along) }

  private fun report(what: String, course: Course, error: Double, seen: List<Seen>) {
    val wrong = wrongBy(seen)
    println("%-11s %-10s %2.0f m: along off by %4.1f / %4.1f / %5.1f m; step %3.0f%%; %s; sure %.2f".format(
      what, course.name, error, wrong.at(0.5), wrong.at(0.9), wrong.max(),
      100 * share(seen) { it.place.step == course.step(it.truth.along) },
      (Going.entries + null).joinToString(" ") { g -> "$g %.0f%%".format(100 * share(seen) { it.place.going == g }) },
      seen.map { it.place.sure }.at(0.5),
    ))
  }

  /** What a GPS error asks of the place: metres along, half the time and nine times in ten; the right step. */
  private class Asked(val error: Double, val half: Double, val most: Double, val step: Double, val turnedAfter: Int)

  private val asked = listOf(Asked(5.0, 3.0, 7.0, 0.94, 30), Asked(10.0, 6.0, 13.0, 0.88, 45), Asked(20.0, 10.0, 25.0, 0.78, 75))
  private val seeds = 1L..12L

  private fun check(what: String, course: Course, a: Asked, seen: List<Seen>) {
    report(what, course, a.error, seen)
    val wrong = wrongBy(seen)
    assertTrue("$what ${course.name} ${a.error}: half within ${wrong.at(0.5)}", wrong.at(0.5) <= a.half)
    assertTrue("$what ${course.name} ${a.error}: most within ${wrong.at(0.9)}", wrong.at(0.9) <= a.most)
  }

  @Test
  fun theRouteWalkedIsWithIt_onTheRightStep() {
    for (course in real()) for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) }
      check("walked", course, a, seen)
      assertTrue(share(seen) { it.place.step == course.step(it.truth.along) } >= a.step)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } <= 0.01)
      // A turn is said from this: where they are right after the start and long into the walk alike.
      val near = seen.filter { course.toTurn(it.truth.along) < 30 && it.place.step == course.step(it.truth.along) }
      assertTrue(near.map { abs(it.place.toTurnM - course.toTurn(it.truth.along)) }.at(0.5) <= a.half + 1)
    }
  }

  @Test
  fun turnedRoundShowsAsAgainst() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, 250.0, 100.0)
      val turned = walk.indexOfFirst { it.along > 248 }
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }.filter { it.truth.s > turned + a.turnedAfter }
      check("turned back", course, a, seen)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } >= 0.8)
      assertTrue(share(seen) { it.place.going == Going.WITH } <= 0.03)
    }
  }

  @Test
  fun offTheWrongWayFromTheStart() {
    for (course in real()) for (a in asked.take(2)) {
      val seen = seeds.flatMap { follow(course, walk(0.0, -90.0), a.error, it) }
      check("wrong way", course, a, seen)
      assertTrue(share(seen.filter { it.truth.s > a.turnedAfter }) { it.place.going == Going.AGAINST } >= 0.9)
      assertTrue(share(seen) { it.place.going == Going.WITH } <= 0.02)
      assertTrue(seen.filter { it.truth.along < -80 }.map { it.place.offM }.at(0.5) > 50)
    }
  }

  @Test
  fun standingIsStoppedOrNotKnown_neverWalking() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, 200.0, 200.0, wait = 120)
      val stood = walk.indexOfFirst { it.along > 198 }
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }.filter { it.truth.s > stood + a.turnedAfter }
      check("standing", course, a, seen)
      assertTrue(share(seen) { it.place.going == Going.WITH || it.place.going == Going.AGAINST } <= 0.05)
      if (a.error == 5.0) assertTrue(share(seen) { it.place.going == Going.STOPPED } >= 0.9)
    }
  }

  @Test
  fun notMovedYetIsNeverAWay() {
    for (course in real()) {
      val seen = seeds.flatMap { follow(course, walk(0.0, 0.0, wait = 90), 10.0, it) }
      assertTrue(share(seen) { it.place.going == Going.WITH || it.place.going == Going.AGAINST } <= 0.05)
      assertNull(seen.first().place.going)
    }
  }

  @Test
  fun jumpsAndGapsDontMoveThem() {
    for (course in real().filter { it.length > 400 }) for (a in asked) {
      val walk = walk(0.0, course.length)
      check("jumps", course, a, seeds.flatMap { follow(course, walk, a.error, it, jump = { s -> s % 60 in 40..43 }) }.filter { it.truth.s % 60 !in 40..43 })
      // A minute without GPS: walked on, found again within ten seconds.
      val after = seeds.flatMap { follow(course, walk, a.error, it, drop = { s -> s in 100..160 }) }.filter { it.truth.s > 170 }
      check("gap", course, a, after)
      assertTrue(share(after) { it.place.going == Going.AGAINST } <= 0.01)
    }
  }

  @Test
  fun theSameStreetTwiceIsToldApartByHowTheyGotThere() {
    // Up a street, round a block and back down the same street, past where they began.
    val course = made("twice", 0 to 0, 0 to 300, 80 to 300, 80 to 200, 0 to 200, 0 to -120)
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) }
      check("twice", course, a, seen)
      assertTrue(share(seen) { it.place.step == course.step(it.truth.along) } >= a.step)
      assertTrue(share(seen) { it.place.going == Going.AGAINST } <= 0.03)
    }
    // Straight there and back: turning round where the route does is with it, before that against it.
    val back = made("there, back", 0 to 0, 0 to 250, 0 to 0)
    val with = seeds.flatMap { follow(back, walk(0.0, back.length), 10.0, it) }.filter { it.truth.along > 330 }
    report("on it", back, 10.0, with)
    assertTrue(share(with) { it.place.step == 1 && it.place.going == Going.WITH } >= 0.85)
    val early = seeds.flatMap { follow(back, walk(0.0, 120.0, 20.0), 10.0, it) }.filter { it.truth.s > 92 + 45 }
    report("early", back, 10.0, early)
    assertTrue(share(early) { it.place.step == 0 && it.place.going == Going.AGAINST } >= 0.85)
  }

  @Test
  fun theOtherWayAtAForkIsOffTheRoute() {
    val course = made("fork", 0 to 0, 0 to 150, 200 to 150, 200 to 300)
    // Straight on where the route turns right.
    val walk = walk(0.0, 150.0).let { up -> up + (1..90).map { Moment(up.size - 1 + it, up.last().along, 0.0 to 1.3 * it) } }
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, walk, a.error, it) }
      val gone = seen.filter { it.truth.aside.second > 60 }
      assertTrue(gone.map { abs(it.place.offM - it.truth.aside.second) }.at(0.5) <= a.error)
      println("fork %.0f m: off by %s; %s".format(a.error, listOf(20, 40, 60, 80, 100).joinToString { m -> "$m→%.0f".format(seen.filter { s -> abs(s.truth.aside.second - m) < 2 }.map { it.place.offM }.at(0.5)) },
        (Going.entries + null).joinToString(" ") { g -> "$g %.0f%%".format(100 * share(gone) { it.place.going == g }) }))
    }
  }

  @Test
  fun aCutCornerIsFoundAgain() {
    val course = made("cut", 0 to 0, 0 to 100, 200 to 100, 200 to 0, 400 to 0)
    // Across the block, from the first street to the last one, then on along the route.
    val across = (1..154).map { Moment(it, 0.0, 1.3 * it to 0.0) }
    val on = walk(400.0, 600.0).map { Moment(it.s + 155, it.along) }
    for (a in asked) {
      val seen = seeds.flatMap { follow(course, across + on, a.error, it) }.filter { it.truth.s > 155 + 45 }
      check("cut corner", course, a, seen)
    }
  }

  // ---- Her lines on it ----

  private class Said(val line: GuideLine, val truth: Moment)

  /** The lines given on a walk, a turn line at 20 m and a heads-up at 60 m for every step, as [RouteTracker] times them. */
  private fun said(
    course: Course, walk: List<Moment>, error: Double, seed: Long, drop: (Int) -> Boolean = { false },
    jump: (Int) -> Boolean = { false },
  ): List<Said> {
    val route = RouteFollow(course.route)
    val trust = RouteTrust(0)
    val lines = (0..course.route.steps.size).flatMap { step ->
      listOf(false, true).map { GuideLine("$step $it", "", "her", it, if (it) 60 else 20, "", "", routeStep = step) }
    }
    val guide = GuideFollow().also { it.load(GuideTrip("t", 1, lines, route = course.route, byRoute = true)) }
    return follow(course, walk, error, seed, drop, jump, route).flatMap { seen ->
      val good = trust.fix(seen.truth.s * 1000L, error, seen.place.sure)
      val coming = RouteTrust.onIt(seen.place, error) && seen.place.going != Going.AGAINST
      guide.placed(if (good) OnRoute(course.route.id, seen.place.alongM, route.turnsAt, coming) else null)
      generateSequence { guide.due(seen.truth.s * 1000L) }.map { Said(it, seen.truth) }.toList()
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

  @Test
  fun whatItCallsSureIsRight() {
    val seen = real().flatMap { course -> asked.flatMap { a -> seeds.flatMap { follow(course, walk(0.0, course.length), a.error, it) } } }
    val sure = seen.filter { it.place.sure >= 0.9 }
    println("sure in %.0f%%, wrong by over 50 m in %.2f%% of those, %.2f%% of all".format(100.0 * sure.size / seen.size,
      100 * share(sure) { abs(it.place.alongM - it.truth.along) > 50 }, 100 * share(seen) { abs(it.place.alongM - it.truth.along) > 50 }))
    assertTrue(share(sure) { abs(it.place.alongM - it.truth.along) > 50 } <= 0.002)
  }

  @Test
  fun metresToAnyTurnAhead_andAnOlderFixIsNothing() {
    val course = made("plain", 0 to 0, 0 to 100, 100 to 100, 100 to 200)
    val follow = RouteFollow(course.route)
    fun fix(s: Int, x: Double, y: Double) = course.point(x, y).let { follow.fix(Fix(s * 1000L, it.lat, it.lng, 4.0)) }
    var place = fix(0, 0.0, 0.0)!!
    for (s in 1..40) place = fix(s, 0.0, 1.3 * s)!!
    assertEquals(0, place.step)
    assertEquals(48.0, place.toTurnM, 5.0)
    assertEquals(148.0, follow.toTurn(place, 2), 5.0)
    assertNull(fix(40, 0.0, 0.0))
    assertNull(fix(12, 0.0, 0.0))
    // Hours later, somewhere else on it: found there, and not yet a way.
    val later = fix(9_000, 100.0, 150.0)!!
    assertEquals(2, later.step)
    assertNull(later.going)
  }

  // ---- What the backend is told ----

  private class Told(val truth: Moment, val where: Whereabouts)

  /** As [RouteTracker] keeps it: only while GPS is good, by the step seen twice. */
  private fun told(
    course: Course, walk: List<Moment>, error: Double, seed: Long, drop: (Int) -> Boolean = { false },
    jump: (Int) -> Boolean = { false },
  ): List<Told> {
    val route = RouteFollow(course.route)
    val sense = RouteSense(route.turnsAt)
    val trust = RouteTrust(0)
    var step: Int? = null
    var before: Int? = null
    return follow(course, walk, error, seed, drop, jump, route).mapNotNull { seen ->
      val at = seen.truth.s * 1000L
      val good = trust.fix(at, error, seen.place.sure)
      if (seen.place.step == before) step = before
      before = seen.place.step
      step?.let { sense.fix(at, it, seen.place, error) }?.takeIf { good }?.let { Told(seen.truth, it) }
    }
  }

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
  }

  @Test
  fun aLongRouteIsPlacedFastEnough() {
    val course = made("long", 0 to 0, 0 to 4000, 4000 to 4000, 4000 to 8000)
    val walk = walk(0.0, 260.0)
    val began = System.nanoTime()
    val seen = follow(course, walk, 10.0, 1)
    val each = (System.nanoTime() - began) / 1e6 / seen.size
    println("12 km: %.1f ms a fix".format(each))
    assertTrue(each < 100)
  }
}
