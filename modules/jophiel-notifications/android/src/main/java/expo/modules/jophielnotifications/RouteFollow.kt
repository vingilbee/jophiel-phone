package expo.modules.jophielnotifications

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class LatLng(val lat: Double, val lng: Double)

/** One step of Google's route: its instruction, done where its line begins, then the line to the next turn. */
internal data class RouteStep(val words: String, val turn: String?, val points: List<LatLng>)

/** The route the backend read for the trip (`GET /api/phone/guidance`). Another `id`: another route. */
internal data class Route(val id: String, val steps: List<RouteStep>) {
  /** It goes somewhere: [RouteFollow] needs two different points. */
  val hasLine: Boolean get() = steps.flatMap { it.points }.distinct().size >= 2
}

/** One position of the phone's. `accuracyM`: Android's, the radius it's inside of about two times in three. */
internal data class Fix(val at: Long, val lat: Double, val lng: Double, val accuracyM: Double)

internal enum class Going { WITH, AGAINST, STOPPED }

/**
 * Where on the route the phone is.
 */
internal data class Place(
  /** The step whose line they're on (0: the way out). Its own turn is behind them, the next step's is ahead. */
  val step: Int,
  /** Metres along the route from its start; below 0 when they went the other way from there. */
  val alongM: Double,
  /** Metres along the route to the next step's turn; on the last step, to the destination. */
  val toTurnM: Double,
  /** How far this fix is from the nearest part of the route. */
  val offM: Double,
  /** Null: not known (they haven't walked since it began, or they aren't on the route). */
  val going: Going?,
  /** How sure the place is, 0..1: the share of what's likely that is within [RouteFollow.NEAR_M] of it. */
  val sure: Double,
)

/**
 * Places the phone on Google's route by its GPS alone (PLAN_GPS_GUIDANCE.md in ../app): fixes in, a [Place] out.
 *
 * The route's line is cut into cells of [CELL_M]. For every cell, and for walking with the route, against it or
 * standing still, it keeps how likely that is. Each fix moves those along by what a walk covers in the time since
 * the last one, then weighs them by how far each cell is from the fix. So the same street twice on a route is told
 * apart by how they got there, a jump doesn't move them, and turning round shows as soon as the fixes bear it out.
 *
 * Before the route's start its line goes on straight back for [BACK_M]: that's where someone goes who sets off the
 * wrong way. Pure; one route per object; times are ms. The numbers are from simulated walks (RouteFollowTest), all here
 * so a real walk's log can correct them.
 */
internal class RouteFollow(route: Route) {
  companion object {
    private const val CELL_M = 2.0
    private const val BACK_M = 100.0
    /** What's this close to the likeliest cell counts as the same place. */
    const val NEAR_M = 25.0
    private const val WALK_M_PER_S = 1.3
    /** How much a walking pace differs, per second walked. */
    private const val WALK_SPREAD = 0.5
    /** They keep walking, or standing, about this long. */
    private const val KEEP_S = 45.0
    /** The route's line and the pavement they're on. */
    private const val LINE_M = 4.0
    private const val LEAST_ACCURACY_M = 3.0
    /** GPS errors last: fixes within this time say much the same thing, and count as one. */
    private const val SAME_ERROR_S = 6.0
    /** Or well beside it (across a square, the far side of a wide street), this often and about this far. */
    private const val BESIDE = 0.05
    private const val BESIDE_M = 15.0
    /** A fix can be wrong by any distance, this often. */
    private const val JUMP = 1e-3
    /** They can be anywhere else on the route after all (a cut corner), this likely per second. */
    private const val ELSEWHERE = 1e-4
    /** The route was read from where they stood: how much likelier its start is than the rest, and how far that reaches. */
    private const val START_TIMES = 20.0
    private const val START_M = 60.0
    /** No fix for longer than this: begin again, from wherever the next one is. */
    const val LOST_S = 180.0
    private const val SURE = 0.8
    private const val UNSURE = 0.4
    private const val EARTH_M = 6_371_008.8
  }

  /** Metres east and north of the route's first point. */
  private class Spot(val x: Double, val y: Double)

  private val origin = route.steps.firstNotNullOf { it.points.firstOrNull() }
  private val eastM = Math.toRadians(1.0) * EARTH_M * cos(Math.toRadians(origin.lat))
  private val northM = Math.toRadians(1.0) * EARTH_M

  /** The line's corners, and how far along each is. */
  private val corners = ArrayList<Spot>()
  private val cornerAt = ArrayList<Double>()
  /** Where each step's line begins, in metres along. */
  private val begins = DoubleArray(route.steps.size)
  private val length: Double

  private val cells: Int
  private val x: DoubleArray
  private val y: DoubleArray
  /** How likely each cell is, by [Going]. */
  private var likely: Array<DoubleArray>
  private var last: Long? = null
  private var going: Going? = null

  init {
    route.steps.forEachIndexed { i, step ->
      begins[i] = cornerAt.lastOrNull() ?: 0.0
      for (point in step.points) {
        val spot = spot(point.lat, point.lng)
        val before = corners.lastOrNull()
        val far = before?.let { hypot(spot.x - it.x, spot.y - it.y) } ?: 0.0
        // One step ends where the next begins.
        if (before != null && far < 0.01) continue
        cornerAt += (cornerAt.lastOrNull() ?: 0.0) + far
        corners += spot
      }
    }
    require(corners.size >= 2) { "a route without a line" }
    length = cornerAt.last()
    cells = ((BACK_M + length) / CELL_M).toInt() + 1
    x = DoubleArray(cells)
    y = DoubleArray(cells)
    var corner = 0
    for (c in 0 until cells) {
      val at = along(c)
      while (corner < corners.size - 2 && cornerAt[corner + 1] < at) corner++
      val a = corners[corner]
      val b = corners[corner + 1]
      // Below 0 this runs on backwards from the first corner.
      val part = (at - cornerAt[corner]) / (cornerAt[corner + 1] - cornerAt[corner])
      x[c] = a.x + (b.x - a.x) * part
      y[c] = a.y + (b.y - a.y) * part
    }
    likely = begin()
  }

  private fun spot(lat: Double, lng: Double) = Spot((lng - origin.lng) * eastM, (lat - origin.lat) * northM)

  private fun along(cell: Int) = cell * CELL_M - BACK_M

  private fun begin(): Array<DoubleArray> {
    val one = DoubleArray(cells) { 1 + START_TIMES * exp(-abs(along(it)) / START_M) }
    val sum = one.sum() * Going.entries.size
    return Array(Going.entries.size) { DoubleArray(cells) { c -> one[c] / sum } }
  }

  /** Where each step's turn is, in metres along; last, the destination. */
  val turnsAt: List<Double> = begins.toList() + length

  /** Metres along the route to a step's turn from there; below 0 when it's behind. */
  fun toTurn(place: Place, step: Int): Double = begins[step] - place.alongM

  /** Null for a fix older than the last one. */
  fun fix(fix: Fix): Place? {
    val before = last
    if (before != null && fix.at <= before) return null
    last = fix.at
    var passed = if (before == null) SAME_ERROR_S else (fix.at - before) / 1000.0
    if (before != null) {
      if (passed > LOST_S) {
        likely = begin()
        going = null
        passed = SAME_ERROR_S
      } else {
        move(passed)
      }
    }
    val here = spot(fix.lat, fix.lng)
    weigh(here, fix.accuracyM, passed)
    return place(here)
  }

  /** What `seconds` can have changed. */
  private fun move(seconds: Double) {
    val change = 1 - exp(-seconds / KEEP_S)
    val mixed = Array(likely.size) { g ->
      DoubleArray(cells) { c ->
        var others = 0.0
        for (o in likely.indices) if (o != g) others += likely[o][c]
        likely[g][c] * (1 - change) + others * change / (likely.size - 1)
      }
    }
    val walked = steps(WALK_M_PER_S * seconds, WALK_SPREAD * seconds + 0.5)
    val elsewhere = min(0.5, ELSEWHERE * seconds)
    val even = elsewhere / (cells * likely.size)
    for (g in likely.indices) {
      val next = DoubleArray(cells) { even }
      val way = when (Going.entries[g]) {
        Going.WITH -> 1
        Going.AGAINST -> -1
        Going.STOPPED -> 0
      }
      for (c in 0 until cells) {
        val mass = mixed[g][c] * (1 - elsewhere)
        if (way == 0) {
          next[c] += mass
          continue
        }
        // Past either end they're still at that end.
        for (k in walked.indices) next[(c + way * k).coerceIn(0, cells - 1)] += mass * walked[k]
      }
      likely[g] = next
    }
  }

  /** How likely it is to have walked 0, 1, 2... cells. */
  private fun steps(mean: Double, spread: Double): DoubleArray {
    val share = DoubleArray(((mean + 3 * spread) / CELL_M).toInt() + 2) { k ->
      below(((k + 0.5) * CELL_M - mean) / spread) - below(((k - 0.5) * CELL_M - mean) / spread)
    }
    val sum = share.sum()
    return DoubleArray(share.size) { share[it] / sum }
  }

  /** The normal distribution's share below z (a close approximation is enough here). */
  private fun below(z: Double) = 0.5 * (1 + (if (z < 0) -1 else 1) * sqrt(1 - exp(-2 * z * z / PI)))

  private fun weigh(here: Spot, accuracyM: Double, passed: Double) {
    // Two times in three inside the radius: per direction that's the radius / 1.5.
    val spread = hypot(max(accuracyM, LEAST_ACCURACY_M) / 1.5, LINE_M)
    val beside = hypot(spread, BESIDE_M)
    val counts = min(1.0, passed / SAME_ERROR_S)
    var sum = 0.0
    val weight = DoubleArray(cells) { c ->
      val far = hypot(x[c] - here.x, y[c] - here.y)
      fun within(m: Double) = exp(-(far / m) * (far / m) / 2)
      Math.pow(JUMP + (1 - JUMP - BESIDE) * within(spread) + BESIDE * within(beside), counts)
    }
    for (one in likely) for (c in 0 until cells) {
      one[c] *= weight[c]
      sum += one[c]
    }
    for (one in likely) for (c in 0 until cells) one[c] /= sum
  }

  private fun place(here: Spot): Place {
    val near = (NEAR_M / CELL_M).toInt()
    // The stretch that holds the most, and the middle of what's in it.
    val upTo = DoubleArray(cells + 1)
    for (c in 0 until cells) upTo[c + 1] = upTo[c] + likely.sumOf { it[c] }
    fun held(c: Int) = upTo[min(cells, c + near + 1)] - upTo[max(0, c - near)]
    val best = (0 until cells).maxBy { held(it) }
    val sure = held(best)
    var middle = 0.0
    for (c in max(0, best - near)..min(cells - 1, best + near)) middle += along(c) * (upTo[c + 1] - upTo[c])
    val at = middle / sure
    val step = begins.indexOfLast { it <= max(0.0, at) }
    val off = (0 until cells).filter { along(it) >= 0 }.minOf { hypot(x[it] - here.x, y[it] - here.y) }
    val end = if (step + 1 < begins.size) begins[step + 1] else length
    return Place(step, at, max(0.0, end - at), off, decide(), sure.coerceAtMost(1.0))
  }

  private fun decide(): Going? {
    val sums = likely.map { it.sum() }
    val most = sums.indices.maxBy { sums[it] }
    if (sums[most] >= SURE) going = Going.entries[most]
    else if (going?.let { sums[it.ordinal] < UNSURE } == true) going = null
    return going
  }
}

/**
 * Whether this phone's GPS is good enough to time her lines on a route. When it isn't for a while, they go by the
 * distance Maps shows until it is again (the backend is told: `Guidance.kt`). Pure; times are ms. The limits are from the
 * simulated walks (RouteFollowTest): at 20 m errors the place is within 18 m nine times in ten, at 30 m within 27.
 */
internal class RouteTrust(begun: Long) {
  companion object {
    const val WORST_ACCURACY_M = 30.0
    const val LEAST_SURE = 0.85
    /** Without a good position for this long it's too poor; with nothing but good ones for that long it's good again. */
    const val POOR_AFTER_MS = 10_000L
    const val GOOD_AFTER_MS = 5_000L
    /** A position this far from the line, and further than its own error explains, isn't on the route. */
    private const val OFF_M = 25.0

    fun onIt(place: Place, accuracyM: Double) = place.offM <= max(OFF_M, 2 * accuracyM)

    /**
     * How sure it is where they are, for [fix]. Away from the line no part of it is likelier than another, so [Place.sure]
     * is low there with the best GPS: that they aren't on it is known all the same (a real walk, 2026-12-25: 16 minutes
     * up to 400 m from the route with errors of 3 to 8 m, taken for poor GPS).
     */
    fun sure(place: Place, accuracyM: Double) = if (onIt(place, accuracyM)) place.sure else 1.0
  }

  /** Good until shown otherwise: the first position is a second or two away. */
  var good = true
    private set
  private var lastGood = begun
  private var goodSince: Long? = null

  fun fix(at: Long, accuracyM: Double, sure: Double): Boolean {
    if (accuracyM <= WORST_ACCURACY_M && sure >= LEAST_SURE) {
      if (at - lastGood > POOR_AFTER_MS) goodSince = null
      lastGood = at
      val since = goodSince ?: at.also { goodSince = it }
      if (at - since >= GOOD_AFTER_MS) good = true
    } else {
      goodSince = null
    }
    return look(at)
  }

  /** Asked between positions too: none coming is as poor as it gets. */
  fun look(at: Long): Boolean {
    if (at - lastGood > POOR_AFTER_MS) good = false
    return good
  }
}

/**
 * What the backend is told of where they are on the route, for her to answer "which way" with
 * (PLAN_GPS_GUIDANCE.md, step 3): distances along the route's line, never a position.
 */
internal data class Whereabouts(
  /** The position it's from (elapsed ms). */
  val at: Long,
  /** The step whose turn they made last (0: the way out), as her lines count it. */
  val step: Int,
  /** Along the route to the next step's turn, or the destination; and from this step's own. */
  val toTurnM: Double,
  val sinceTurnM: Double,
  /** False once they've been further from the line than GPS explains for [RouteSense.OFF_MS]; then nothing below counts. */
  val onRoute: Boolean,
  val offM: Double,
  /** What they do now; null: not known. */
  val going: Going?,
  /** The way they last walked, [Going.WITH] or [Going.AGAINST]: standing still, that's the way they came from. */
  val walked: Going?,
  /** Since when they were seen to stand still. They stopped some seconds before. */
  val stillSince: Long?,
  val accuracyM: Double,
)

/** Keeps what one [Place] alone doesn't say: which way they last walked, and since when they stand or are off the route. Pure. */
internal class RouteSense(private val turnsAt: List<Double>) {
  companion object {
    /** One position that jumped away isn't leaving the route. */
    const val OFF_MS = 5_000L
  }

  private var walked: Going? = null
  private var stillSince: Long? = null
  private var offSince: Long? = null
  private var last: Long? = null

  /** `step`: the one her lines go by, which a step has to be seen twice for ([RouteTracker]). */
  fun fix(at: Long, step: Int, place: Place, accuracyM: Double): Whereabouts {
    if (last.let { it != null && at - it > RouteFollow.LOST_S * 1000 }) {
      // The follower began again, and so does this.
      walked = null
      stillSince = null
      offSince = null
    }
    last = at
    offSince = if (RouteTrust.onIt(place, accuracyM)) null else offSince ?: at
    val on = offSince.let { it == null || at - it < OFF_MS }
    if (!on) walked = null // which way they come back to it isn't known
    else if (place.going == Going.WITH || place.going == Going.AGAINST) walked = place.going
    stillSince = if (on && place.going == Going.STOPPED) stillSince ?: at else null
    return Whereabouts(
      at, step, max(0.0, turnsAt[step + 1] - place.alongM), max(0.0, place.alongM - turnsAt[step]), on, place.offM,
      place.going.takeIf { on }, walked, stillSince, accuracyM,
    )
  }
}

/** They're not on the way to the next turn any more: away from the route's line, or walking back along it. */
internal enum class Left { OFF, AGAINST }

/**
 * When they've left the route, so that another one has to be read from where they are (PLAN_GPS_GUIDANCE.md, step 4):
 * only this says so, never what Maps shows. Pure; one per route; times are ms. The limits are from simulated walks
 * (RouteLeftTest), all here so a real walk's log can correct them.
 */
internal class RouteLeft(private val loaded: Long, length: Double) {
  companion object {
    /** Further from the line than when they were nearest to it, by this and by more than GPS explains, for this long. */
    const val OFF_M = 25.0
    const val OFF_FOR_MS = 8_000L
    /** Walking back for this long after it's known ([RouteFollow] is some 20 to 45 s late with that already). */
    const val AGAINST_FOR_MS = 4_000L
    /** A route just read has its first line written, heard and followed before it can be left. */
    const val FRESH_MS = 40_000L
    /** Which way they're moving now, sooner than [Going] has it: this much nearer or further within this long. */
    const val LATELY_MS = 12_000L
    const val MOVED_M = 7.0
    /** This near its end they've arrived: where they go from there leaves nothing. */
    private const val ARRIVED_M = 25.0
  }

  private class Spot(val at: Long, val alongM: Double, val offM: Double)

  private val arrivedAt = length - minOf(ARRIVED_M, length / 2)
  private var arrived = false
  private val lately = ArrayDeque<Spot>()
  private var nearest = Double.MAX_VALUE
  private var offSince: Long? = null
  private var backSince: Long? = null

  /** Null while they're on their way along it, or that isn't sure. It stays until they're back on it. */
  var left: Left? = null
    private set

  /** `good`: GPS is good enough to say ([RouteTrust]). */
  fun fix(at: Long, place: Place, accuracyM: Double, good: Boolean): Left? {
    while (lately.isNotEmpty() && at - lately.first().at > LATELY_MS) lately.removeFirst()
    val then = lately.firstOrNull()
    lately.addLast(Spot(at, place.alongM, place.offM))
    // Positions from before it was read are of the way before.
    if (at < loaded) return null
    // One that may be 100 m out says nothing about how near they were.
    if (accuracyM <= RouteTrust.WORST_ACCURACY_M) nearest = minOf(nearest, place.offM)
    if (good && place.alongM >= arrivedAt && RouteTrust.onIt(place, accuracyM)) arrived = true
    val off = good && place.offM - nearest > maxOf(OFF_M, 2 * accuracyM)
    val back = good && place.going == Going.AGAINST
    offSince = if (off) offSince ?: at else null
    backSince = if (back) backSince ?: at else null
    // They've turned round by themselves already, whatever [Going] still says.
    val nearing = then != null && (if (off) then.offM - place.offM else place.alongM - then.alongM) > MOVED_M
    left = when {
      arrived || !(off || back) -> null
      left != null -> if (off) Left.OFF else Left.AGAINST
      at - loaded < FRESH_MS || nearing -> null
      offSince.let { it != null && at - it >= OFF_FOR_MS } -> Left.OFF
      !off && backSince.let { it != null && at - it >= AGAINST_FOR_MS } -> Left.AGAINST
      else -> null
    }
    return left
  }
}

/** What one position says of a walk on a route. */
internal data class Seen(
  val place: Place,
  /** The step whose turn they made last: one counts from its second position on. */
  val step: Int?,
  /** For her lines; null when GPS is too poor to time them by. */
  val on: OnRoute?,
  /** For her to read; null then too. */
  val where: Whereabouts?,
  val left: Left?,
)

/**
 * One route being walked: every position in, all that's made of it out. `recent`: the positions just before the route
 * came (another one was followed until then), so which way they go along it is known at once. Pure; times are ms.
 */
internal class RouteWalk(val route: Route, loaded: Long, recent: List<Fix> = emptyList()) {
  companion object {
    /** How many of the last positions a new route is begun with. */
    const val RECENT_MS = 30_000L
  }

  private val follow = RouteFollow(route)
  private val sense = RouteSense(follow.turnsAt)
  private val leaving = RouteLeft(loaded, follow.turnsAt.last())
  private var trust = RouteTrust(loaded)
  private var step: Int? = null
  private var stepSeen: Int? = null

  /** By the last position. */
  var seen: Seen? = null
    private set
  val good: Boolean get() = trust.good

  init {
    recent.forEach(::fix)
  }

  /** GPS begins (again): good until shown otherwise. */
  fun begin(at: Long) {
    trust = RouteTrust(at)
  }

  /** Asked between positions: whether GPS is still good enough. */
  fun look(at: Long): Boolean = trust.look(at)

  /** Null for a position older than the last one. */
  fun fix(fix: Fix): Seen? {
    val place = follow.fix(fix) ?: return null
    val good = trust.fix(fix.at, fix.accuracyM, RouteTrust.sure(place, fix.accuracyM))
    if (place.step == stepSeen) step = place.step
    stepSeen = place.step
    val left = leaving.fix(fix.at, place, fix.accuracyM, good)
    // Just back at the line it isn't known which part of it that is, and a turn said then may be another one's.
    val coming = RouteTrust.onIt(place, fix.accuracyM) && place.sure >= RouteTrust.LEAST_SURE && place.going != Going.AGAINST
    // Kept up while GPS is poor too: the way they last walked is from the positions that say so.
    val where = step?.let { sense.fix(fix.at, it, place, fix.accuracyM) }
    return Seen(
      place, step, if (good) OnRoute(route.id, place.alongM, follow.turnsAt, coming) else null, where.takeIf { good }, left,
    ).also { seen = it }
  }
}

/** When the backend is told: at once when something about it is another, else every so often, so what she reads is fresh. Pure. */
internal class WhereTold {
  companion object {
    /** They can ask at any moment on a call. */
    const val ON_CALL_MS = 5_000L
    const val ELSE_MS = 15_000L
  }

  /** `where` null: this phone can't place them, or not surely yet. */
  data class Said(val route: String, val step: Int, val byGps: Boolean, val where: Whereabouts?, val left: Left? = null)

  /** READ: what her lines go by may have changed, so the trip is read again after telling. */
  enum class Tell { NO, PLACE, READ }

  private var last: Said? = null
  private var lastAt = 0L

  fun next(now: Said, at: Long, onCall: Boolean): Tell {
    val was = last
    val tell = when {
      was == null || was.route != now.route || was.step != now.step || was.byGps != now.byGps -> Tell.READ
      was.left != now.left -> Tell.PLACE
      now.where == null -> Tell.NO
      was.where == null || was.where.onRoute != now.where.onRoute || was.where.going != now.where.going -> Tell.PLACE
      at - lastAt >= (if (onCall) ON_CALL_MS else ELSE_MS) -> Tell.PLACE
      else -> Tell.NO
    }
    if (tell != Tell.NO) {
      last = now
      lastAt = at
    }
    return tell
  }

  fun reset() {
    last = null
  }
}
