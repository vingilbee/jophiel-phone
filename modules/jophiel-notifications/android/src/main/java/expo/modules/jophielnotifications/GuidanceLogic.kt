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
)

/**
 * `stepRepeat`: which of the steps in a row in the same words its lines are for ([GuideFollow.repeat]).
 * `route`: Google's route for it, on foot, to follow by GPS ([RouteTracker]).
 */
internal data class GuideTrip(
  val id: String, val revision: Int, val lines: List<GuideLine>, val stepRepeat: Int = 0, val route: Route? = null,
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
 * words are given only for a step on show for [HOLD_MS] without a break; hers keep their timing.
 */
internal class GuideFollow {
  private class Given(val line: GuideLine, val at: Step, var metres: Double?)

  /** One step, while Maps stays on it. `repeat`: how many in the same words came right before it. */
  private class Step(val text: String, val since: Long, val repeat: Int = 0) {
    var soonSaid = false
    var nowSaid = false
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
  }

  private var trip: GuideTrip? = null
  private var metres: Double? = null
  private var progress: Int? = null
  private var current: Step? = null
  private var before: Pair<Step, Long>? = null
  private var shown = false
  private val given = HashMap<String, Given>()

  /** Maps' step now, null when it shows no trip. */
  val step: String? get() = if (shown) current?.text else null

  /** Steps in a row in Maps' present words before this one: what tells the backend it's another. */
  val repeat: Int get() = if (shown) current?.repeat ?: 0 else 0

  val guiding: Boolean get() = trip != null

  /** Lines that may still be said. */
  val waiting: List<GuideLine> get() = trip?.lines.orEmpty().filter { it.id !in given }

  /** Maps has stopped giving a distance: time alone can make a line due, so look again soon. */
  val untold: Boolean get() = guiding && shown && metres == null && waiting.isNotEmpty()

  /**
   * In how long [due] should be asked again though Maps says nothing new (null: no need): its distance
   * is gone, or its words are due as soon as the step has stayed.
   */
  fun lookIn(at: Long): Long? {
    val here = current.takeIf { guiding && shown } ?: return null
    val left = left(at)
    val held = at - here.onShowSince >= HOLD_MS
    if (!held && !here.nowSaid && left != null && waiting.any { it.source == "maps" && isFor(it, here) && left <= it.distanceM }) {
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
    trip = next
  }

  /**
   * The line whose moment has come, given once. A distance that jumped past the line's own still
   * counts: late, but the turn is still ahead. When the turn itself is due, the heads-up is over.
   */
  fun due(at: Long): GuideLine? {
    val here = current ?: return null
    val left = left(at) ?: return null
    val held = at - here.onShowSince >= HOLD_MS
    val ready = waiting.filter { isFor(it, here) && left <= it.distanceM && (held || it.source != "maps") }
      .sortedBy { if (it.source == "her") 0 else 1 }
    val line = ready.firstOrNull { !it.soon && !here.nowSaid }
      ?: ready.firstOrNull { it.soon && !here.soonSaid && !here.nowSaid }
      ?: return null
    if (line.soon) here.soonSaid = true else here.nowSaid = true
    given[line.id] = Given(line, here, measured(at))
    return line
  }

  /** The backend may not have heard yet that this is another step in the same words: then its lines are the last one's. */
  private fun isFor(line: GuideLine, here: Step) =
    same(line.stepText) == here.text && here.repeat == (if (line.ahead) 0 else trip?.stepRepeat ?: 0)

  private fun stillHere(g: Given) = shown && g.at === current && !(g.line.soon && g.at.nowSaid)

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
    if (g.at === current) g.metres = measured(at) ?: g.metres
  }

  /** How far from the point a given line was said (or due), as far as that's known. */
  fun metresOf(id: String): Double? = given[id]?.metres

  private fun same(text: String) = text.trim().split(Regex("\\s+")).joinToString(" ").lowercase()
}
