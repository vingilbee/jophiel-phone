package expo.modules.jophielnotifications

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * This phone's GPS on the route of the trip she's guiding (PLAN_GPS_GUIDANCE.md in ../app): on while there's a route and
 * Maps shows its trip, off when either is gone. Each position is placed by [RouteFollow], and [Guidance] times her lines
 * by that; when GPS is too poor for it ([RouteTrust]) or off, it's told so. What the backend hears of it is where along the
 * route they are, which way they go ([Whereabouts]) and that they've left it ([RouteLeft]): then it reads another one, which
 * goes on from the last positions of this one ([RouteWalk]). No position leaves the phone from here.
 */
internal object RouteTracker {
  private const val EVERY_MS = 2_000L
  private const val AT_MOST_EVERY_MS = 1_000L
  /** Maps' notification can go and come back (a reroute); the backend ends the trip after as long. */
  private const val GONE_MS = 60_000L
  private const val LOOK_MS = 3_000L

  private val thread by lazy { HandlerThread("jophiel-route").apply { start() } }
  private val handler by lazy { Handler(thread.looper) }
  private val goneToken = Any()
  private val lookToken = Any()

  private var walk: RouteWalk? = null
  /** The last positions, for a new route to begin with ([RouteWalk]). In memory only, gone with the trip. */
  private val recent = ArrayDeque<Fix>()
  private var shown = false
  /** The updates asked for, null when GPS is off. */
  private var updates: LocationCallback? = null
  /** Why it couldn't be turned on, said in the log once. */
  private var refused: String? = null

  /** The trip's route as the backend last served it; null: no trip, or none known for it. Asked again, it tries GPS again. */
  @Synchronized
  fun load(context: Context, next: Route?) {
    val app = context.applicationContext
    if (next?.id != walk?.route?.id) {
      val at = SystemClock.elapsedRealtime()
      while (recent.isNotEmpty() && at - recent.first().at > RouteWalk.RECENT_MS) recent.removeFirst()
      walk = next?.let { RouteWalk(it, at, recent.toList()) }
      // Another one in the middle of a walk: where they are on it is known now, not at the next position.
      walk?.seen?.let { tell(app, it.on, it.where, it.left) }
    }
    if (next == null) {
      recent.clear()
      stop(app, "no_route")
    } else if (shown) {
      start(app)
    }
  }

  /** What Maps shows now. */
  @Synchronized
  fun moved(context: Context, now: Navigation?, repeat: Int) {
    val app = context.applicationContext
    val was = shown
    shown = now != null
    if (now == null) {
      // From when it went: told again that there's none, the time runs on.
      if (was) handler.postAtTime({ gone(app) }, goneToken, SystemClock.uptimeMillis() + GONE_MS)
    } else {
      handler.removeCallbacksAndMessages(goneToken)
      if (walk != null) start(app)
    }
    if (walk == null) return
    GpsLog.write(app, "maps") {
      put("step", now?.nextStep ?: JSONObject.NULL)
      put("metres", MapsTrip.metres(now?.distanceText) ?: JSONObject.NULL)
      put("progress", now?.progress ?: JSONObject.NULL)
      put("length", now?.length ?: JSONObject.NULL)
      put("repeat", repeat)
    }
  }

  @Synchronized
  private fun gone(app: Context) {
    if (!shown) stop(app, "maps_gone")
  }

  @SuppressLint("MissingPermission") // checked first
  private fun start(app: Context) {
    if (updates != null) return
    if (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
      refuse(app, "no_permission")
      return
    }
    val callback = object : LocationCallback() {
      override fun onLocationResult(result: LocationResult) = result.locations.forEach { fix(app, this, it) }
    }
    val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, EVERY_MS)
      .setMinUpdateIntervalMillis(AT_MOST_EVERY_MS)
      .build()
    try {
      LocationServices.getFusedLocationProviderClient(app)
        .requestLocationUpdates(request, callback, thread.looper)
        .addOnFailureListener { failed(app, callback, it) }
      updates = callback
      refused = null
      walk?.begin(SystemClock.elapsedRealtime())
      lookLater(app)
      log(app, on = true, why = null)
    } catch (e: Exception) {
      refuse(app, e.javaClass.simpleName)
    }
  }

  @Synchronized
  private fun failed(app: Context, callback: LocationCallback, e: Exception) {
    if (updates !== callback) return
    updates = null
    refuse(app, e.javaClass.simpleName)
  }

  /** Without positions there's nothing to time a line by, and no position to notice it with. */
  @Synchronized
  private fun look(app: Context) {
    if (updates == null) return
    if (walk?.look(SystemClock.elapsedRealtime()) == false) tell(app, null, null, null)
    lookLater(app)
  }

  private fun lookLater(app: Context) {
    handler.removeCallbacksAndMessages(lookToken)
    handler.postAtTime({ look(app) }, lookToken, SystemClock.uptimeMillis() + LOOK_MS)
  }

  /**
   * To [Guidance], from this thread's queue and never from inside its lock or this one's: each calls the other.
   * `place` null: this phone can't tell where on the route they are. `where`: the same for her to read. `left`: they've
   * left it, and another one is to be read.
   */
  private fun tell(app: Context, place: OnRoute?, where: Whereabouts?, left: Left?) {
    val now = walk ?: return
    val at = now.seen?.step ?: 0
    handler.post { Guidance.placed(app, now.route.id, at, place, where, left) }
  }

  private fun refuse(app: Context, why: String) {
    tell(app, null, null, null)
    if (refused == why) return
    refused = why
    Log.w(TAG, "route: no GPS ($why)")
    log(app, on = false, why = why)
  }

  private fun stop(app: Context, why: String) {
    val callback = updates ?: return
    updates = null
    handler.removeCallbacksAndMessages(lookToken)
    LocationServices.getFusedLocationProviderClient(app).removeLocationUpdates(callback)
    log(app, on = false, why = why)
  }

  private fun log(app: Context, on: Boolean, why: String?) = GpsLog.write(app, "gps") {
    put("on", on)
    put("why", why ?: JSONObject.NULL)
    put("in_background_allowed", Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
      app.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED)
  }

  @Synchronized
  private fun fix(app: Context, from: LocationCallback, location: Location) {
    // One still on its way when GPS was turned off.
    if (from !== updates) return
    val now = walk ?: return
    val at = location.elapsedRealtimeNanos / 1_000_000
    val fix = Fix(at, location.latitude, location.longitude, location.accuracy.toDouble())
    val seen = now.fix(fix)
    if (seen != null) {
      recent.addLast(fix)
      while (at - recent.first().at > RouteWalk.RECENT_MS) recent.removeFirst()
      tell(app, seen.on, seen.where, seen.left)
    }
    val place = seen?.place
    val where = seen?.where
    GpsLog.route(app, now.route)
    GpsLog.write(app, "fix") {
      put("route", now.route.id)
      put("late_ms", SystemClock.elapsedRealtime() - at)
      put("lat", location.latitude)
      put("lng", location.longitude)
      put("accuracy_m", location.accuracy.toDouble())
      // Not used to place them: here to see what they'd add.
      if (location.hasSpeed()) put("speed", location.speed.toDouble())
      if (location.hasSpeedAccuracy()) put("speed_accuracy", location.speedAccuracyMetersPerSecond.toDouble())
      if (location.hasBearing()) put("bearing", location.bearing.toDouble())
      if (location.hasBearingAccuracy()) put("bearing_accuracy", location.bearingAccuracyDegrees.toDouble())
      if (place != null) {
        put("step", place.step)
        put("along_m", place.alongM)
        put("to_turn_m", place.toTurnM)
        put("off_m", place.offM)
        put("going", place.going?.name?.lowercase() ?: JSONObject.NULL)
        put("walked", where?.walked?.name?.lowercase() ?: JSONObject.NULL)
        put("still_ms", where?.stillSince?.let { at - it } ?: JSONObject.NULL)
        put("on_route", where?.onRoute ?: JSONObject.NULL)
        put("sure", place.sure)
        put("good", now.good)
        put("left", seen.left?.name?.lowercase() ?: JSONObject.NULL)
      }
      put("screen_on", app.getSystemService(PowerManager::class.java).isInteractive)
      put("call_on", Guidance.onCall)
    }
  }

  /** Signed out, or another server: that account's route and track go. What Maps shows stays known. */
  @Synchronized
  fun reset(context: Context) {
    load(context, null)
    GpsLog.delete(context.applicationContext)
  }
}

/**
 * The log of a test walk (Settings → Developer, off until switched on): positions, where [RouteFollow] put them and what
 * Maps showed then, one JSON object a line, in the app's own files. It's read over USB (`adb pull`) and deleted there;
 * nothing sends it.
 */
internal object GpsLog {
  /** Some twenty hours of walking. Full, it stops: what's there is the walk to look at. */
  private const val MOST_BYTES = 10_000_000L
  private var routeId: String? = null

  private fun file(app: Context): File? = app.getExternalFilesDir(null)?.let { File(it, "trip_gps.jsonl") }

  fun bytes(context: Context): Long = file(context.applicationContext)?.length() ?: 0

  @Synchronized
  fun delete(context: Context): Boolean {
    routeId = null
    val file = file(context.applicationContext) ?: return true
    return !file.exists() || file.delete()
  }

  /** The route the fixes after it are on, once: with it a walk can be followed again from the log alone. */
  @Synchronized
  fun route(app: Context, route: Route) {
    if (route.id == routeId || !Store.gpsLog(app)) return
    write(app, "route") {
      put("route", route.id)
      put("steps", JSONArray(route.steps.map { step ->
        JSONObject().put("words", step.words).put("turn", step.turn ?: JSONObject.NULL)
          .put("points", JSONArray(step.points.map { JSONArray(listOf(it.lat, it.lng)) }))
      }))
    }
    routeId = route.id
  }

  @Synchronized
  fun write(app: Context, what: String, fill: JSONObject.() -> Unit) {
    if (!Store.gpsLog(app)) return
    try {
      val file = file(app) ?: return
      if (file.length() > MOST_BYTES) return
      file.appendText(JSONObject().put("at", System.currentTimeMillis()).put("what", what).apply(fill).toString() + "\n")
    } catch (e: Exception) {
      Log.w(TAG, "GPS log not written", e)
    }
  }
}
