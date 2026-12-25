package expo.modules.jophielnotifications

import org.junit.Assert.assertTrue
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
internal abstract class SimulatedWalks {
  /** A made-up or real route in metres, so a walk can be laid along it. */
  protected class Course(val name: String, val route: Route) {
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

    /** Its own metres of a point, one of another course too. */
    fun metres(at: LatLng) = (at.lng - from.lng) * eastM to (at.lat - from.lat) * northM

    fun point(x: Double, y: Double) = LatLng(from.lat + y / northM, from.lng + x / eastM)
  }

  /** One moment of a walk: where they really are (metres along; `aside`: off the line, east and north). */
  protected class Moment(val s: Int, val along: Double, val aside: Pair<Double, Double> = 0.0 to 0.0)

  protected class Placed(val truth: Moment, val place: Place)

  protected fun real(): List<Course> {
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
  protected fun made(name: String, vararg corners: Pair<Int, Int>): Course {
    val m = 1 / (Math.toRadians(1.0) * 6_371_008.8)
    val points = corners.map { (x, y) -> LatLng(50 + y * m, 10 + x * m / cos(Math.toRadians(50.0))) }
    return Course(name, Route(name, points.zipWithNext { a, b -> RouteStep("words", "TURN", listOf(a, b)) }))
  }

  /** Walked at `pace`, second by second, from `from` to each of `to` in turn, standing `wait` seconds in between. */
  protected fun walk(from: Double, vararg to: Double, pace: Double = 1.3, wait: Int = 0): List<Moment> {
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
   * A phone's GPS on a walk, asked every second. `error`: the radius two fixes in three are inside of, which is also what
   * the phone is told.
   */
  protected class Gps(private val error: Double, seed: Long) {
    private val random = Random(seed)
    private val each = error / 1.5
    private val lasting = exp(-1 / 20.0)
    private var driftX = random.nextGaussian() * each * 0.9
    private var driftY = random.nextGaussian() * each * 0.9

    /** A fix every other second. `x`, `y`: where they are, in the course's metres. */
    fun fix(s: Int, course: Course, x: Double, y: Double, dropped: Boolean = false, jumped: Boolean = false): Fix? {
      val fresh = sqrt(1 - lasting * lasting) * each * 0.9
      driftX = driftX * lasting + random.nextGaussian() * fresh
      driftY = driftY * lasting + random.nextGaussian() * fresh
      if (s % 2 != 0 || dropped) return null
      val way = random.nextDouble() * 2 * PI
      val far = if (jumped) 60.0 else 0.0
      val point = course.point(
        x + driftX + random.nextGaussian() * each * 0.4 + far * cos(way),
        y + driftY + random.nextGaussian() * each * 0.4 + far * sin(way),
      )
      return Fix(s * 1000L, point.lat, point.lng, error)
    }
  }

  /** `drop`: seconds without a fix. `jump`: seconds with one 60 m away. */
  protected fun fixes(
    course: Course, walk: List<Moment>, error: Double, seed: Long,
    drop: (Int) -> Boolean = { false }, jump: (Int) -> Boolean = { false },
  ): List<Pair<Moment, Fix>> {
    val gps = Gps(error, seed)
    return walk.mapNotNull { now ->
      val (x, y) = course.at(now.along)
      gps.fix(now.s, course, x + now.aside.first, y + now.aside.second, drop(now.s), jump(now.s))?.let { now to it }
    }
  }

  protected fun follow(
    course: Course, walk: List<Moment>, error: Double, seed: Long,
    drop: (Int) -> Boolean = { false }, jump: (Int) -> Boolean = { false },
  ): List<Placed> {
    val follow = RouteFollow(course.route)
    return fixes(course, walk, error, seed, drop, jump).map { (now, fix) -> Placed(now, follow.fix(fix)!!) }
  }

  /** All that's made of a walk ([RouteWalk]), as the app has it. */
  protected fun seen(
    course: Course, walk: List<Moment>, error: Double, seed: Long,
    drop: (Int) -> Boolean = { false }, jump: (Int) -> Boolean = { false },
  ): List<Pair<Moment, Seen>> {
    val route = RouteWalk(course.route, 0)
    return fixes(course, walk, error, seed, drop, jump).map { (now, fix) -> now to route.fix(fix)!! }
  }

  /** A turn line at 20 m and a heads-up at 60 m for every step. */
  protected fun linesFor(route: Route) = (0..route.steps.size).flatMap { step ->
    listOf(false, true).map { GuideLine("${route.id} $step $it", "", "her", it, if (it) 60 else 20, "", "", routeStep = step) }
  }

  protected fun List<Double>.at(share: Double) = sorted()[((size - 1) * share).toInt()]

  protected fun share(of: List<Placed>, right: (Placed) -> Boolean) = of.count(right).toDouble() / of.size

  protected fun wrongBy(seen: List<Placed>) = seen.map { abs(it.place.alongM - it.truth.along) }

  protected fun report(what: String, course: Course, error: Double, seen: List<Placed>) {
    val wrong = wrongBy(seen)
    println("%-11s %-10s %2.0f m: along off by %4.1f / %4.1f / %5.1f m; step %3.0f%%; %s; sure %.2f".format(
      what, course.name, error, wrong.at(0.5), wrong.at(0.9), wrong.max(),
      100 * share(seen) { it.place.step == course.step(it.truth.along) },
      (Going.entries + null).joinToString(" ") { g -> "$g %.0f%%".format(100 * share(seen) { it.place.going == g }) },
      seen.map { it.place.sure }.at(0.5),
    ))
  }

  /** What a GPS error asks of the place: metres along, half the time and nine times in ten; the right step. */
  protected class Asked(val error: Double, val half: Double, val most: Double, val step: Double, val turnedAfter: Int)

  protected val asked = listOf(Asked(5.0, 3.0, 7.0, 0.94, 30), Asked(10.0, 6.0, 13.0, 0.88, 45), Asked(20.0, 10.0, 25.0, 0.78, 75))
  protected val seeds = 1L..12L

  protected fun check(what: String, course: Course, a: Asked, seen: List<Placed>) {
    report(what, course, a.error, seen)
    val wrong = wrongBy(seen)
    assertTrue("$what ${course.name} ${a.error}: half within ${wrong.at(0.5)}", wrong.at(0.5) <= a.half)
    assertTrue("$what ${course.name} ${a.error}: most within ${wrong.at(0.9)}", wrong.at(0.9) <= a.most)
  }
}
