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
)

internal data class GuideTrip(val id: String, val revision: Int, val lines: List<GuideLine>)

/**
 * Live guidance, the decision: which line is due now, from what Maps shows on this phone and the
 * lines last read from the backend. The step is this phone's, so a line written ahead for the next
 * step is ready the moment Maps shows it, before the backend knows. A line is given at most once,
 * and one heads-up and one turn line at most while Maps stays on a step. Pure; times are ms.
 */
internal class GuideFollow {
  private class Given(val line: GuideLine, val at: Step, var metres: Double?)

  /** One step, while Maps stays on it. */
  private class Step(val text: String, val since: Long) {
    var soonSaid = false
    var nowSaid = false
    /** The last distance Maps gave for it, when it first showed it, and how far along the trip that was. */
    var known: Double? = null
    var knownAt = 0L
    var knownProgress: Int? = null
  }

  companion object {
    /** Another step shown for less than this and then the same one again: Maps flickered, nothing changed. */
    const val FLICKER_MS = 5_000L
    /** A step Maps never gives a distance for is at hand; "Rerouting..." and the like are gone sooner than this. */
    const val HELD_MS = 3_000L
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

  val guiding: Boolean get() = trip != null

  /** Lines that may still be said. */
  val waiting: List<GuideLine> get() = trip?.lines.orEmpty().filter { it.id !in given }

  /** Maps has stopped giving a distance: time alone can make a line due, so look again soon. */
  val untold: Boolean get() = guiding && shown && metres == null && waiting.isNotEmpty()

  /** What Maps shows now. True when that's another step than before (or no trip any more). */
  fun moved(now: Navigation?, at: Long): Boolean {
    val was = step
    shown = now != null
    metres = MapsTrip.metres(now?.distanceText)
    progress = now?.progress
    // Its notification going and coming back on one step isn't a new step.
    if (now != null && same(now.nextStep) != current?.text) {
      val text = same(now.nextStep)
      val back = before?.takeIf { it.first.text == text && at - it.second < FLICKER_MS }?.first
      before = current?.let { it to at }
      current = back ?: Step(text, at)
    }
    val here = current
    val told = metres
    if (here != null && told != null && told != here.known) {
      here.known = told
      here.knownAt = at
      here.knownProgress = progress
    }
    return step != was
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
    val ready = waiting.filter { same(it.stepText) == here.text && left <= it.distanceM }
      .sortedBy { if (it.source == "her") 0 else 1 }
    val line = ready.firstOrNull { !it.soon && !here.nowSaid }
      ?: ready.firstOrNull { it.soon && !here.soonSaid && !here.nowSaid }
      ?: return null
    if (line.soon) here.soonSaid = true else here.nowSaid = true
    given[line.id] = Given(line, here, measured(at))
    return line
  }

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
