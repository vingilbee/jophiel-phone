package expo.modules.jophielsenses

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/** The most accurate position of those that came, the newest of equals. Pure. */
internal class PositionPick<T : Any> {
  companion object {
    /** Good enough to stop waiting: the right side of a block, a route from the right street. */
    const val GOOD_M = 20f
  }

  var best: T? = null
    private set
  private var accuracyM = Float.MAX_VALUE

  /** True when it needn't wait for a better one. */
  fun take(one: T, accuracyM: Float): Boolean {
    if (best == null || accuracyM <= this.accuracyM) {
      best = one
      this.accuracyM = accuracyM
    }
    return this.accuracyM <= GOOD_M
  }
}

/**
 * One position, now. The first one GPS gives after a pause can be 100 m out with a good one a second behind it (a real
 * walk, 2026-12-25: a route was read from a point 150 m away), so it waits a few seconds for that, then takes the best.
 */
internal object Position {
  /** A good one comes within a second or two outside; indoors there may never be one. */
  private const val SETTLE_MS = 6_000L
  /** None at all by then: the phone's last one if that isn't old, else there's none. */
  private const val TIMEOUT_MS = 10_000L
  private const val EVERY_MS = 1_000L
  /** Walking, some 10 m. */
  private const val FRESH_MS = 8_000L
  private const val LAST_MAX_AGE_MS = 2 * 60_000L

  private val main = Handler(Looper.getMainLooper())

  /** Location permission is the caller's to check. `done(null)`: no position. Called once, on the main thread. */
  @SuppressLint("MissingPermission")
  fun read(context: Context, done: (Location?) -> Unit) {
    val client = LocationServices.getFusedLocationProviderClient(context)
    val pick = PositionPick<Location>()
    var over = false
    lateinit var updates: LocationCallback
    fun finish(location: Location?) {
      if (over) return
      over = true
      main.removeCallbacksAndMessages(updates)
      client.removeLocationUpdates(updates)
      done(location)
    }
    updates = object : LocationCallback() {
      override fun onLocationResult(result: LocationResult) {
        for (one in result.locations) if (pick.take(one, one.accuracy)) return finish(pick.best)
      }
    }
    fun last() {
      if (over) return
      client.lastLocation
        .addOnSuccessListener { finish(it?.takeIf { one -> ageMs(one) <= LAST_MAX_AGE_MS }) }
        .addOnFailureListener { finish(null) }
    }
    val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, EVERY_MS)
      .setMinUpdateIntervalMillis(EVERY_MS / 2)
      .setMaxUpdateAgeMillis(FRESH_MS)
      .build()
    val began = SystemClock.uptimeMillis()
    main.postAtTime({ pick.best?.let(::finish) }, updates, began + SETTLE_MS)
    main.postAtTime({ pick.best?.let(::finish) ?: last() }, updates, began + TIMEOUT_MS)
    client.requestLocationUpdates(request, updates, Looper.getMainLooper()).addOnFailureListener {
      Log.w(TAG, "position updates refused", it)
      last()
    }
  }

  private fun ageMs(location: Location) = SystemClock.elapsedRealtime() - location.elapsedRealtimeNanos / 1_000_000
}
