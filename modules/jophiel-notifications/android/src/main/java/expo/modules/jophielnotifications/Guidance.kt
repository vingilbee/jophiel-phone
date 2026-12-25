package expo.modules.jophielnotifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Live guidance on the phone: the lines she wrote for a Maps trip, each said at its distance
 * (contract: `../app/backend/app/services/guidance.py`). It lives here, beside the listener that reads
 * Maps' distance, so it goes on with the app closed; distances never leave the phone.
 *
 * On foot to a place she sent Maps to, the lines are for the steps of Google's route and go by where this phone's GPS has
 * them on it ([placed], from [RouteTracker]); on any other trip, and while GPS is too poor, by the distance Maps shows.
 * The backend hears which of the two it is, the step they're on, and for her to read how far the turn is and which way
 * they go ([Whereabouts]), never a position.
 *
 * It reads the trip whole from the backend: when told to (a `guidance` frame or push), at every
 * new Maps step and [AGAIN_MS] after it (the backend hears of the step only then), and every
 * [POLL_MS] while guiding (every [AGAIN_MS] for a while once they've left the route), so a lost push costs little. What's due goes to JS
 * to be said when a call is on (`voice`); with no call, or JS not answering, it's shown as a
 * notification with a buzz. What became of each line is kept on disk until the backend has it.
 */
internal object Guidance {
  private const val CHANNEL = "guidance"
  private const val NOTIFICATION_ID = 7401
  /** JS that doesn't take a due line in this long is asleep or gone. */
  private const val CLAIM_MS = 1_500L
  private const val POLL_MS = 20_000L
  private const val AGAIN_MS = 3_000L
  /** They left the route: another one and its lines are here within this, and a lost push mustn't hold them up. */
  private const val ANOTHER_MS = 45_000L
  private const val RETRY_MS = 5_000L
  private const val RETRY_MAX_MS = 60_000L
  /** An outcome this old is of no use any more. */
  private const val OUTCOME_MAX_AGE_MS = 6 * 3600_000L
  private const val TIMEOUT_MS = 8_000

  /** The call, as JS runs it: the lines to fetch ahead, and the one due now. */
  internal interface Voice {
    fun lines(json: String)
    fun due(json: String)
  }

  private var follow = GuideFollow()
  /** What Maps showed last. */
  private var shown: Navigation? = null
  @Volatile private var voice: Voice? = null

  /** A call is on that says the lines. */
  val onCall: Boolean get() = voice != null
  /** Lines JS was told are due and hasn't taken yet. */
  private val unclaimed = HashMap<String, GuideLine>()
  /** Every line given and not settled yet, for showing it after all. */
  private val open = HashMap<String, GuideLine>()
  private var reading = false
  /** Maps came to a new step: one more read soon after the first. */
  private var again = false
  /** Read every [AGAIN_MS] until then (elapsed ms). */
  private var hurryUntil = 0L
  private var left: Left? = null
  private var failures = 0
  /** Where on the route they are: when the backend is told, and what it's still to be told. */
  private val whereTold = WhereTold()
  private var toTell: WhereTold.Said? = null
  /** Telling it is under way or waiting its turn. */
  private var telling = false
  /** The line shown as a notification now. */
  private var shownLine: String? = null
  /** Sign-out: an answer still on its way belongs to the account before it. */
  private var generation = 0

  private val handler by lazy { Handler(HandlerThread("jophiel-guidance").apply { start() }.looper) }
  /** One at a time and in order: an outcome is in before the trip is read again. */
  private val net = Executors.newSingleThreadExecutor()
  private val refreshToken = Any()
  private val lookToken = Any()

  // ---- What Maps shows ----

  /** Every update of Maps' notification, distance-only ones too. How many steps in the same words came right before. */
  @Synchronized
  fun moved(context: Context, now: Navigation?): Int {
    val app = context.applicationContext
    shown = now
    // On a trip by its route another step of Maps' is nothing: during a reroute it flips between them.
    if (follow.moved(now, SystemClock.elapsedRealtime()) && !follow.byRoute) {
      // What's shown is about the turn before.
      manager(app).cancel(NOTIFICATION_ID)
      if (now != null) {
        again = true
        refresh(app)
      }
    }
    sayDue(app)
    RouteTracker.moved(app, now, follow.repeat)
    return follow.repeat
  }

  // ---- Where on the route they are ----

  /**
   * This phone's GPS has them there, or can't tell (`place` null). `step`: the one whose turn they made last. `left`:
   * they've left the route, which makes the backend read another one from where they are.
   */
  @Synchronized
  fun placed(context: Context, routeId: String, step: Int, place: OnRoute?, where: Whereabouts?, left: Left?) {
    val app = context.applicationContext
    if (!follow.guiding) return
    follow.placed(place)
    if (shownLine?.let(follow::behind) == true) unshow(app)
    if (left != null && this.left == null) hurryUntil = SystemClock.elapsedRealtime() + ANOTHER_MS
    this.left = left
    val now = WhereTold.Said(routeId, step, place != null, where, left)
    when (whereTold.next(now, SystemClock.elapsedRealtime(), onCall)) {
      WhereTold.Tell.NO -> {}
      WhereTold.Tell.PLACE -> {
        toTell = now
        // Reading the trip tells it first.
        if (hurrying) refresh(app) else tellPlace(app)
      }
      WhereTold.Tell.READ -> {
        toTell = now
        refresh(app)
      }
    }
    sayDue(app)
  }

  /** Only where they are: nothing about the trip is another for it. Not reached: the next one is newer anyway. */
  private fun tellPlace(app: Context) {
    // One waiting takes whatever is newest when its turn comes.
    if (telling) return
    telling = true
    net.execute {
      synchronized(this) { telling = false }
      val credentials = Store.credentials(app) ?: return@execute
      try {
        sendPlace(credentials)
      } catch (e: Exception) {
        Log.i(TAG, "place on the route not told: ${e.message}")
      }
    }
  }

  /** Throws when the backend can't be reached: it goes first next time. */
  private fun sendPlace(credentials: Store.Credentials) {
    val now = synchronized(this) { toTell } ?: return
    val (code, _) = http(credentials, "PUT", "/api/phone/guidance/place", placeBody(now).toString())
    if (code == 401 || code == 408 || code == 429 || code >= 500) throw IOException("place: HTTP $code")
    if (code >= 400) Log.w(TAG, "place on the route refused ($code)")
    synchronized(this) { if (toTell === now) toTell = null }
  }

  /** Times as how long ago: the two clocks needn't agree. */
  private fun placeBody(now: WhereTold.Said): JSONObject {
    val body = JSONObject().put("route", now.route).put("step", now.step).put("by", if (now.byGps) "gps" else "maps")
    // Only then: a backend from before it refuses a report that has it.
    now.left?.let { body.put("left", it.name.lowercase()) }
    val where = now.where ?: return body
    fun secondsSince(at: Long) = ((SystemClock.elapsedRealtime() - at) / 1000).coerceAtLeast(0)
    return body.put("where", JSONObject()
      .put("age_s", secondsSince(where.at))
      .put("to_turn_m", where.toTurnM.roundToInt())
      .put("since_turn_m", where.sinceTurnM.roundToInt())
      .put("on_route", where.onRoute)
      .put("off_m", where.offM.roundToInt())
      .put("going", where.going?.name?.lowercase() ?: JSONObject.NULL)
      .put("walked", where.walked?.name?.lowercase() ?: JSONObject.NULL)
      .put("still_s", where.stillSince?.let(::secondsSince) ?: JSONObject.NULL)
      .put("accuracy_m", where.accuracyM.roundToInt()))
  }

  private val hurrying: Boolean get() = SystemClock.elapsedRealtime() < hurryUntil

  // ---- What the backend holds ----

  /** Read the trip again now. */
  @Synchronized
  fun refresh(context: Context) {
    val app = context.applicationContext
    handler.removeCallbacksAndMessages(refreshToken)
    if (reading) return
    reading = true
    val asked = generation
    net.execute { read(app, asked) }
  }

  @Synchronized
  private fun refreshIn(app: Context, ms: Long) {
    handler.removeCallbacksAndMessages(refreshToken)
    handler.postAtTime({ refresh(app) }, refreshToken, SystemClock.uptimeMillis() + ms)
  }

  private fun read(app: Context, asked: Int) {
    val credentials = Store.credentials(app)
    // From here on, something new asks for another read.
    synchronized(this) { reading = false }
    if (credentials == null) return
    try {
      sendOutcomes(app, credentials)
      sendPlace(credentials)
      val (code, body) = http(credentials, "GET", "/api/phone/guidance", null)
      when {
        code == 200 -> loaded(app, asked, parse(body))
        // A backend without guidance.
        code == 404 -> loaded(app, asked, null)
        code == 401 -> Log.i(TAG, "guidance refused (401)")
        else -> throw IOException("HTTP $code")
      }
    } catch (e: Exception) {
      Log.i(TAG, "guidance not read: ${e.message}")
      synchronized(this) {
        if (asked != generation || (follow.step == null && Store.outcomes(app).isEmpty())) return
        refreshIn(app, (RETRY_MS shl failures.coerceAtMost(4)).coerceAtMost(RETRY_MAX_MS))
        failures++
      }
    }
  }

  @Synchronized
  private fun loaded(app: Context, asked: Int, trip: GuideTrip?) {
    if (asked != generation) return
    failures = 0
    follow.load(trip)
    if (trip == null && shownLine != null) unshow(app)
    RouteTracker.load(app, trip?.route)
    tellVoice()
    sayDue(app)
    // (Audio that's ready is told as well; that can be lost.)
    if (trip != null && follow.step != null) refreshIn(app, if (again || hurrying || follow.awaitingAudio) AGAIN_MS else POLL_MS)
    again = false
  }

  private fun parse(body: String): GuideTrip? {
    val trip = JSONObject(body).optJSONObject("trip") ?: return null
    val lines = trip.getJSONArray("lines")
    return GuideTrip(
      trip.getString("id"),
      trip.getInt("revision"),
      (0 until lines.length()).map { at ->
        val line = lines.getJSONObject(at)
        GuideLine(
          id = line.getString("id"),
          stepText = line.getString("step_text"),
          source = line.getString("source"),
          soon = line.getString("when") == "soon",
          distanceM = line.getInt("distance_m"),
          text = line.getString("text"),
          raw = line.toString(),
          ahead = line.isNull("step"),
          routeStep = if (line.isNull("route_step")) null else line.getInt("route_step"),
          hasAudio = line.getJSONArray("audio").length() > 0,
        )
      },
      trip.optInt("step_repeat", 0),
      trip.optJSONObject("route")?.let(::parseRoute),
      trip.optString("by") == "route",
    )
  }

  /** Null when it has no line to follow: the lines are said by Maps' distance all the same. */
  private fun parseRoute(route: JSONObject): Route? = try {
    val steps = route.getJSONArray("steps")
    Route(
      route.getString("id"),
      (0 until steps.length()).map { at ->
        val step = steps.getJSONObject(at)
        val points = step.getJSONArray("points")
        RouteStep(
          step.getString("words"),
          if (step.isNull("turn")) null else step.getString("turn"),
          (0 until points.length()).map { p -> points.getJSONArray(p).let { LatLng(it.getDouble(0), it.getDouble(1)) } },
        )
      },
    ).takeIf { it.hasLine }
  } catch (e: Exception) {
    Log.w(TAG, "route not read: ${e.javaClass.simpleName}")
    null
  }

  // ---- Saying it ----

  /** A call is on (JS says the lines), or null: they're shown. */
  @Synchronized
  fun setVoice(context: Context, next: Voice?) {
    val app = context.applicationContext
    voice = next
    if (next != null) {
      tellVoice()
      refresh(app)
      return
    }
    // Told, but the call ended before JS took them.
    val left = unclaimed.values.toList()
    unclaimed.clear()
    left.forEach { show(app, it) }
  }

  private fun tellVoice() {
    voice?.lines("[" + follow.waiting.joinToString(",") { it.raw } + "]")
  }

  private fun sayDue(app: Context) {
    handler.removeCallbacksAndMessages(lookToken)
    while (true) {
      val line = follow.due(SystemClock.elapsedRealtime(), onCall) ?: break
      open[line.id] = line
      val sink = voice
      if (sink == null) {
        show(app, line)
        continue
      }
      unclaimed[line.id] = line
      handler.postDelayed({ unanswered(app, line) }, CLAIM_MS)
      sink.due(line.raw)
    }
    follow.lookIn(SystemClock.elapsedRealtime())?.let { ms ->
      handler.postAtTime({ look(app) }, lookToken, SystemClock.uptimeMillis() + ms)
    }
  }

  @Synchronized
  private fun look(app: Context) = sayDue(app)

  @Synchronized
  private fun unanswered(app: Context, line: GuideLine) {
    if (unclaimed.remove(line.id) != null) show(app, line)
  }

  /** JS says this line. False: too late, it was shown instead. */
  @Synchronized
  fun claim(id: String): Boolean = unclaimed.remove(id) != null

  @Synchronized
  fun wanted(id: String): Boolean = follow.wanted(id)

  @Synchronized
  fun started(id: String) = follow.started(id, SystemClock.elapsedRealtime())

  /** JS couldn't say it (the call ended, no audio, its moment passed): shown if it's still for now. */
  @Synchronized
  fun unsaid(context: Context, id: String) {
    val app = context.applicationContext
    show(app, open[id] ?: return)
  }

  private fun show(app: Context, line: GuideLine) {
    if (!follow.guiding) {
      // She stopped, or the trip is over: the backend knows.
      open.remove(line.id)
      return
    }
    if (!follow.wanted(line.id)) {
      // Replaced by a newer line of hers: that one may be due already. Otherwise its moment passed.
      if (follow.replaced(line.id)) {
        open.remove(line.id)
        sayDue(app)
      } else {
        settle(app, line.id, "dropped", null, null, null)
      }
      return
    }
    // Not allowed to show anything: then nothing was said, and nothing is claimed.
    if (notify(app, line)) settle(app, line.id, "notified", null, null, null) else open.remove(line.id)
  }

  private fun notify(app: Context, line: GuideLine): Boolean {
    val manager = manager(app)
    if (manager.getNotificationChannel(CHANNEL) == null) {
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL, "Directions", NotificationManager.IMPORTANCE_HIGH).apply {
          description = "What Jophiel says on a trip she's guiding, when no call is on."
          setSound(null, null)
          enableVibration(true)
          vibrationPattern = longArrayOf(0, 250, 150, 250)
        },
      )
    }
    if (!manager.areNotificationsEnabled()) return false
    if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
    val icon = app.resources.getIdentifier("ic_stat_jophiel", "drawable", app.packageName)
    val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
      ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    val notification = Notification.Builder(app, CHANNEL)
      .setSmallIcon(if (icon != 0) icon else app.applicationInfo.icon)
      // Maps' words are never passed off as hers.
      .setContentTitle(if (line.source == "maps") "Google Maps" else "Jophiel")
      .setContentText(line.text)
      .setStyle(Notification.BigTextStyle().bigText(line.text))
      .setCategory(Notification.CATEGORY_NAVIGATION)
      .setAutoCancel(true)
      .apply {
        if (launch != null) {
          setContentIntent(PendingIntent.getActivity(app, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
      }
      .build()
    return try {
      // One at a time: the turn takes the heads-up's place, and buzzes again.
      manager.notify(NOTIFICATION_ID, notification)
      shownLine = line.id
      true
    } catch (e: SecurityException) {
      false
    }
  }

  private fun unshow(app: Context) {
    shownLine = null
    manager(app).cancel(NOTIFICATION_ID)
  }

  private fun manager(app: Context) = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

  // ---- What became of it ----

  @Synchronized
  fun settle(context: Context, id: String, status: String, version: String?, heardChars: Int?, cutInOn: String?) {
    val app = context.applicationContext
    if (open.remove(id) == null) return
    val body = JSONObject()
      .put("status", status)
      .put("version", version ?: JSONObject.NULL)
      .put("heard_chars", heardChars ?: JSONObject.NULL)
      .put("cut_in_on", cutInOn ?: JSONObject.NULL)
      .put("distance_m", follow.metresOf(id) ?: JSONObject.NULL)
      .put("at", Instant.now().toString())
    Store.addOutcome(app, id, body, System.currentTimeMillis())
    refresh(app)
  }

  /** Throws when the backend can't be reached: they stay, and go first next time. */
  private fun sendOutcomes(app: Context, credentials: Store.Credentials) {
    for (outcome in Store.outcomes(app)) {
      if (System.currentTimeMillis() - outcome.at <= OUTCOME_MAX_AGE_MS) {
        val (code, _) = http(credentials, "POST", "/api/phone/guidance/lines/${outcome.line}/outcome", outcome.body)
        if (code == 401 || code == 408 || code == 429 || code >= 500) throw IOException("outcome: HTTP $code")
        if (code >= 400) Log.w(TAG, "line outcome refused ($code)")
      }
      Store.removeOutcome(app, outcome.line)
    }
  }

  private fun http(credentials: Store.Credentials, method: String, path: String, body: String?): Pair<Int, String> {
    val connection = URL(credentials.serverUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
    try {
      connection.requestMethod = method
      connection.connectTimeout = TIMEOUT_MS
      connection.readTimeout = TIMEOUT_MS
      connection.setRequestProperty("Accept", "application/json")
      connection.setRequestProperty("Authorization", "Bearer ${credentials.token}")
      if (body != null) {
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
      }
      val code = connection.responseCode
      val text = (if (code < 400) connection.inputStream else connection.errorStream)
        ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
      return code to text
    } finally {
      connection.disconnect()
    }
  }

  /** Signed out, or another server: nothing of that account's trip stays. */
  @Synchronized
  fun reset(context: Context) {
    generation++
    handler.removeCallbacksAndMessages(null)
    // The trip in Maps goes on: what it shows is still known.
    follow = GuideFollow().also { it.moved(shown, SystemClock.elapsedRealtime()) }
    unclaimed.clear()
    open.clear()
    failures = 0
    hurryUntil = 0
    left = null
    whereTold.reset()
    toTell = null
    shownLine = null
    Store.clearOutcomes(context.applicationContext)
    RouteTracker.reset(context)
    manager(context.applicationContext).cancel(NOTIFICATION_ID)
  }
}
