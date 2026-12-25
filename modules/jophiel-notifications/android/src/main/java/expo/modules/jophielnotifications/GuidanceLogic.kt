package expo.modules.jophielnotifications

/** One line for a trip, as the backend serves it (`GET /api/phone/guidance`). `raw`: its JSON, for JS. */
internal data class GuideLine(
  val id: String,
  /** The step it's for, in Maps' words. */
  val stepText: String,
  /** "her", or "maps" (Maps' own instruction, standing in until hers is ready). */
  val source: String,
  /** A heads-up; otherwise the turn itself. */
  val soon: Boolean,
  val distanceM: Int,
  val text: String,
  val raw: String,
  /** Written for a step still to come: it's for the first one in those words. */
  val ahead: Boolean = false,
  /** It's for this step of the trip's route (one past the last: the destination), timed by [OnRoute] and not by Maps. */
  val routeStep: Int? = null,
  /** Its audio is made. Just written it isn't yet: it follows within seconds, and the backend says so. */
  val hasAudio: Boolean = true,
)

/**
 * `stepRepeat`: which of the steps in a row in the same words its lines are for ([GuideFollow.repeat]).
 * `route`: Google's route for it, on foot, to follow by GPS ([RouteTracker]). `byRoute`: her lines are for its steps, and
 * nothing Maps shows makes one due.
 */
internal data class GuideTrip(
  val id: String, val revision: Int, val lines: List<GuideLine>, val stepRepeat: Int = 0, val route: Route? = null,
  val byRoute: Boolean = false,
)

/** Where this phone's GPS has them on a route, for the lines on it. */
internal data class OnRoute(
  val routeId: String,
  val alongM: Double,
  /** Where each step's turn is, in metres along; last, the destination. */
  val turnsAt: List<Double>,
  /** They're on it and not walking back: a turn that's near is one they come to. */
  val coming: Boolean = true,
)

/**
 * Live guidance, the decision: which line is due now, from what Maps shows on this phone and the
 * lines last read from the backend. The step is this phone's, so a line written ahead for the next
 * step is ready the moment Maps shows it, before the backend knows. A line is given at most once,
 * and one heads-up and one turn line at most while Maps stays on a step. Pure; times are ms.
 *
 * Two steps in a row can read the same ("Turn left", then "Turn left"). Only the distance tells: the
 * point is suddenly further than the one they were close to, or Maps' count of the trip's metres is
 * past it. That has to hold for [HOLD_MS], as Maps flickers for a second or two.
 *
 * While it reroutes Maps can go back and forth between steps twice a second, each "0 m" away. Its own
 * words are given only for a step on show for [HOLD_MS] without a break; hers keep their timing. "Rerouting..." is a
 * step to Maps too, and the one it never gives a distance for: its words are only given for a step that had one.
 *
 * On a trip that goes by Google's route a line is for one of its steps ([GuideLine.routeStep]) and is due by where the
 * phone's own GPS has them ([placed]): within its metres of the turn, past the turn before it, and not once it's
 * behind them. The way out's is due at once, whichever way they go. Maps' steps say nothing about those.
 *
 * On a call a due line without audio waits up to [AUDIO_WAIT_MS] for it: handed over sooner it could only be shown.
 */
internal class GuideFollow {
  private class Given(val line: GuideLine, val at: Turn, var metres: Double?)

  /** One turn, of Maps' or the route's: which of its two lines were given. */
  private open class Turn {
    var soonSaid = false
    var nowSaid = false
  }

  /** One step, while Maps stays on it. `repeat`: how many in the same words came right before it. */
  private class Step(val text: String, val since: Long, val repeat: Int = 0) : Turn() {
    /** Since when Maps shows it without another in between: `since` is kept when it flickers back. */
    var onShowSince = since
    /** The last distance Maps gave for it, when it first showed it, and how far along the trip that was. */
    var known: Double? = null
    var knownAt = 0L
    var knownProgress: Int? = null
    var knownLength: Int? = null
    /** Since when what Maps shows is about a point after this one. */
    var pastSince: Long? = null
  }

  companion object {
    /** Another step shown for less than this and then the same one again: Maps flickered, nothing changed. */
    const val FLICKER_MS = 5_000L
    /** A step Maps never gives a distance for is at hand; "Rerouting..." and the like are gone sooner than this. */
    const val HELD_MS = 3_000L
    /** The next step in the same words has to show for this long; so has any step before Maps' own words are said. */
    const val HOLD_MS = 2_000L
    /** As near as this, the step may be behind them at the next update. */
    private const val NEAR_M = 60.0
    /** The point moved this much further: more than Maps' rounding, which was seen to wobble by 15 m. */
    private const val FURTHER_M = 25.0
    /** With no distance from Maps, how often time alone is looked at. */
    private const val LOOK_MS = 1_000L
    /** Past the point by this much, by Maps' count, with the same words still there. */
    private const val PAST_M = 15.0
    private const val WALKING_M_PER_S = 1.4
    /** GPS places them to some metres: a line meant for nearer than this ("you've arrived", at 0) goes from here. */
    const val NEAREST_M = 10.0
    /** Past a turn of the route by this much, GPS alone may say so: its turn line still goes. A heads-up doesn't. */
    const val LATE_M = 10.0
    /** The same for the way out, which begins where they stand: it holds for the first steps along it. */
    const val WAY_OUT_M = 30.0
    /** Two turns closer than this are one place to GPS: the second's line may go this much before the first turn. */
    private const val CLOSE_M = 15.0
    private const val EARLY_M = 10.0
    /** Made within seconds of the words; walking, this is some 10 m, so a turn's line is still in time after it. */
    const val AUDIO_WAIT_MS = 8_000L
    /** Past a turn by this much, what's shown about it is taken away. */
    private const val GONE_M = 20.0
  }

  private var trip: GuideTrip? = null
  private var metres: Double? = null
  private var progress: Int? = null
  private var current: Step? = null
  private var before: Pair<Step, Long>? = null
  private var shown = false
  private val given = HashMap<String, Given>()
  private var place: OnRoute? = null
  /** The route's turns that had a line, by step. */
  private val turns = HashMap<Int, Turn>()
  /** Since when a line has been due without its audio. */
  private val silentSince = HashMap<String, Long>()

  /** Maps' step now, null when it shows no trip. */
  val step: String? get() = if (shown) current?.text else null

  /** Steps in a row in Maps' present words before this one: what tells the backend it's another. */
  val repeat: Int get() = if (shown) current?.repeat ?: 0 else 0

  val guiding: Boolean get() = trip != null

  /** Her lines go by the route: what Maps shows makes none of them due. */
  val byRoute: Boolean get() = trip?.byRoute == true

  /** Lines that may still be said. */
  val waiting: List<GuideLine> get() = trip?.lines.orEmpty().filter { it.id !in given }

  /** Maps has stopped giving a distance: time alone can make a line due, so look again soon. */
  val untold: Boolean get() = guiding && shown && metres == null && waiting.any { it.routeStep == null }

  /**
   * In how long [due] should be asked again though Maps says nothing new (null: no need): its distance
   * is gone, its words are due as soon as the step has stayed, or a due line waits for its audio.
   */
  fun lookIn(at: Long): Long? {
    if (awaitingAudio) return LOOK_MS
    val here = current.takeIf { guiding && shown } ?: return null
    val left = left(at)
    val held = at - here.onShowSince >= HOLD_MS
    if (!held && !here.nowSaid && here.known != null && left != null &&
      waiting.any { it.source == "maps" && isFor(it, here) && left <= it.distanceM }) {
      return (here.onShowSince + HOLD_MS - at).coerceAtMost(LOOK_MS)
    }
    return if (untold) LOOK_MS else null
  }

  /** What Maps shows now. True when that's another step than before (or no trip any more). */
  fun moved(now: Navigation?, at: Long): Boolean {
    val was = current.takeIf { shown }
    shown = now != null
    metres = MapsTrip.metres(now?.distanceText)
    progress = now?.progress
    // Its notification going and coming back on one step isn't a new step.
    if (now != null && same(now.nextStep) != current?.text) {
      val text = same(now.nextStep)
      val back = before?.takeIf { it.first.text == text && at - it.second < FLICKER_MS }?.first
      before = current?.let { it to at }
      current = (back ?: Step(text, at)).also { it.onShowSince = at }
    }
    if (now != null) current?.let { here ->
      if (!past(here, now)) {
        here.pastSince = null
        know(here, now, at)
        return@let
      }
      val since = here.pastSince ?: at.also { here.pastSince = it }
      if (at - since >= HOLD_MS) current = Step(here.text, since, here.repeat + 1).also { know(it, now, at) }
    }
    return current.takeIf { shown } !== was
  }

  private fun know(here: Step, now: Navigation, at: Long) {
    val told = metres ?: return
    if (told == here.known) return
    here.known = told
    here.knownAt = at
    here.knownProgress = now.progress
    here.knownLength = now.length
  }

  /** What Maps shows now, in the words of `here`, is about a point after it. */
  private fun past(here: Step, now: Navigation): Boolean {
    val known = here.known ?: return false
    val told = metres
    val from = here.knownProgress
    val along = now.progress
    if (from == null || along == null || now.length != here.knownLength) {
      return told != null && known <= NEAR_M && told - known >= FURTHER_M
    }
    val point = from + known
    return if (told == null) along - point >= PAST_M
      else point - along <= NEAR_M && along + told - point >= FURTHER_M
  }

  /**
   * How far the step's point is. Maps stops saying it for the last stretch (some 50 m on foot), just
   * where the turn line goes: from there it's the last distance less what was walked since, by Maps'
   * own count of the trip's metres where it gives one, else at walking pace.
   */
  private fun left(at: Long): Double? {
    val here = current?.takeIf { shown } ?: return null
    metres?.let { return it }
    val known = here.known ?: return if (at - here.since >= HELD_MS) 0.0 else null
    val from = here.knownProgress
    val now = progress
    val walked = if (from != null && now != null && now >= from) (now - from).toDouble()
      else WALKING_M_PER_S * (at - here.knownAt) / 1000
    return (known - walked).coerceAtLeast(0.0)
  }

  /** The same, for the record: only what comes from a distance Maps gave. */
  private fun measured(at: Long): Double? = if (metres == null && current?.known == null) null else left(at)

  /** What the backend holds now (null: she isn't guiding). An answer older than the last one is ignored. */
  fun load(next: GuideTrip?) {
    val old = trip
    if (next != null && old?.id == next.id && next.revision < old.revision) return
    if (next != null && old?.id != next.id) {
      current?.soonSaid = false
      current?.nowSaid = false
    }
    if (old?.id != next?.id || old?.route?.id != next?.route?.id) turns.clear()
    trip = next
    silentSince.keys.retainAll(next?.lines.orEmpty().filter { !it.hasAudio }.map { it.id }.toSet())
  }

  // ---- The route's own steps ----

  /** Where they are on the route now, null while the phone can't tell. */
  fun placed(next: OnRoute?) {
    place = next
  }

  /** Metres to a step's turn, below 0 when it's behind them; null when that isn't known. */
  private fun toTurn(step: Int): Double? {
    val here = place?.takeIf { it.routeId == trip?.route?.id } ?: return null
    return here.turnsAt.getOrNull(step)?.minus(here.alongM)
  }

  private fun stillAhead(line: GuideLine): Boolean {
    val step = line.routeStep ?: return false
    val left = toTurn(step) ?: return false
    return left >= if (step == 0) -WAY_OUT_M else if (line.soon) 0.0 else -LATE_M
  }

  private fun dueOnRoute(at: Long, onCall: Boolean): GuideLine? {
    val here = place ?: return null
    val ready = waiting.filter { line ->
      val step = line.routeStep ?: return@filter false
      // The way out is for where they are as the route comes, most of all when they're walking the other way.
      if (step == 0) return@filter stillAhead(line)
      val left = toTurn(step) ?: return@filter false
      here.coming && left <= maxOf(line.distanceM.toDouble(), NEAREST_M) && stillAhead(line) && beforeIsDone(step, here)
    }.sortedBy { it.routeStep }
    val line = ready.firstOrNull { !it.soon && !turn(it).nowSaid }
      ?: ready.firstOrNull { it.soon && !turn(it).soonSaid && !turn(it).nowSaid }
      ?: return null
    if (onCall && awaits(line, at)) return null
    give(line, turn(line), toTurn(line.routeStep!!))
    return line
  }

  private fun turn(line: GuideLine): Turn = turns.getOrPut(line.routeStep!!) { Turn() }

  /** The turn before this one is made; or it's as good as in the same place, and its own line isn't still to come. */
  private fun beforeIsDone(step: Int, here: OnRoute): Boolean {
    if (step == 0) return true
    val before = here.turnsAt[step - 1]
    if (here.alongM >= before) return true
    return here.turnsAt[step] - before < CLOSE_M && here.alongM >= before - EARLY_M &&
      waiting.none { it.routeStep == step - 1 && !it.soon && !turn(it).nowSaid }
  }

  private fun give(line: GuideLine, at: Turn, metres: Double?) {
    if (line.soon) at.soonSaid = true else at.nowSaid = true
    given[line.id] = Given(line, at, metres)
  }

  /** What was shown for this line is about a turn well behind them. */
  fun behind(id: String): Boolean = given[id]?.line?.routeStep?.let { toTurn(it) }?.let { it < -GONE_M } == true

  // ---- What's due ----

  /**
   * The line whose moment has come, given once. A distance that jumped past the line's own still
   * counts: late, but the turn is still ahead. When the turn itself is due, the heads-up is over.
   * `onCall`: it's to be said, not shown.
   */
  fun due(at: Long, onCall: Boolean = false): GuideLine? = dueOnRoute(at, onCall) ?: dueByMaps(at, onCall)

  /** A line that's due waits for its audio: the trip is worth reading again soon. */
  val awaitingAudio: Boolean get() = waiting.any { it.id in silentSince }

  private fun awaits(line: GuideLine, at: Long) =
    !line.hasAudio && at - silentSince.getOrPut(line.id) { at } < AUDIO_WAIT_MS

  private fun dueByMaps(at: Long, onCall: Boolean): GuideLine? {
    val here = current ?: return null
    val left = left(at) ?: return null
    val mapsToo = at - here.onShowSince >= HOLD_MS && here.known != null
    val ready = waiting.filter { isFor(it, here) && left <= it.distanceM && (mapsToo || it.source != "maps") }
      .sortedBy { if (it.source == "her") 0 else 1 }
    val line = ready.firstOrNull { !it.soon && !here.nowSaid }
      ?: ready.firstOrNull { it.soon && !here.soonSaid && !here.nowSaid }
      ?: return null
    if (onCall && awaits(line, at)) return null
    give(line, here, measured(at))
    return line
  }

  /** The backend may not have heard yet that this is another step in the same words: then its lines are the last one's. */
  private fun isFor(line: GuideLine, here: Step) =
    line.routeStep == null && same(line.stepText) == here.text && here.repeat == (if (line.ahead) 0 else trip?.stepRepeat ?: 0)

  private fun stillHere(g: Given) =
    (if (g.line.routeStep != null) stillAhead(g.line) else shown && g.at === current) && !(g.line.soon && g.at.nowSaid)

  private fun held(id: String) = trip?.lines?.any { it.id == id } == true

  /** A given line that hasn't played yet: is it still for now? */
  fun wanted(id: String): Boolean = given[id]?.let { stillHere(it) && held(id) } == true

  /** She replaced a line that was given but never said: the new one takes its place. */
  fun replaced(id: String): Boolean {
    val g = given[id] ?: return false
    if (!guiding || !stillHere(g) || held(id)) return false
    if (g.line.soon) g.at.soonSaid = false else g.at.nowSaid = false
    return true
  }

  /** It starts now: how far from the point that is. */
  fun started(id: String, at: Long) {
    val g = given[id] ?: return
    if (g.line.routeStep != null) g.metres = toTurn(g.line.routeStep) ?: g.metres
    else if (g.at === current) g.metres = measured(at) ?: g.metres
  }

  /** How far from the point a given line was said (or due), as far as that's known. */
  fun metresOf(id: String): Double? = given[id]?.metres?.coerceAtLeast(0.0)

  private fun same(text: String) = text.trim().split(Regex("\\s+")).joinToString(" ").lowercase()
}
