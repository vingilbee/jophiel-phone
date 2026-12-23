package expo.modules.jophielsenses

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Walking pace or faster: the fix's own direction of travel is where they're going. */
private const val COURSE_MIN_SPEED = 0.8f
private const val COURSE_MAX_ACCURACY_DEG = 30f
/** A cached fix may be minutes old; its course says nothing about now. */
private const val COURSE_MAX_AGE_MS = 10_000L
/** How long the compass is sampled (averaged as a circular mean), then the sensor is released. */
private const val COMPASS_SAMPLE_MS = 600L
/** Pitched beyond this, the phone is held up: the heading is where the back camera points. */
private const val UPRIGHT_PITCH_DEG = 45.0
/** The rotation vector's own heading accuracy (radians), when it reports one: beyond this, unreliable. */
private const val COMPASS_MAX_ACCURACY_RAD = 0.52f

/** One heading for one position lookup (PLAN_HEADING.md): true north, never stored or logged. */
data class HeadingReading(val degrees: Double, val source: String, val reliable: Boolean)

internal object Heading {
  /** The fix's direction of travel while they move, else the compass; null when neither can tell. */
  fun read(context: Context, location: Location, done: (HeadingReading?) -> Unit) {
    course(location)?.let {
      done(it)
      return
    }
    compass(context, location, done)
  }

  private fun course(location: Location): HeadingReading? {
    if (!location.hasBearing() || !location.hasSpeed() || location.speed < COURSE_MIN_SPEED) return null
    if (System.currentTimeMillis() - location.time > COURSE_MAX_AGE_MS) return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
      (!location.hasBearingAccuracy() || location.bearingAccuracyDegrees > COURSE_MAX_ACCURACY_DEG)
    ) {
      return null
    }
    return HeadingReading(((location.bearing.toDouble() % 360) + 360) % 360, "course", true)
  }

  private fun compass(context: Context, location: Location, done: (HeadingReading?) -> Unit) {
    val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    val sensor = manager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    if (manager == null || sensor == null) {
      done(null)
      return
    }
    val main = Handler(Looper.getMainLooper())
    var sinSum = 0.0
    var cosSum = 0.0
    var samples = 0
    var reliable = true
    val matrix = FloatArray(9)
    val remapped = FloatArray(9)
    val angles = FloatArray(3)
    val listener = object : SensorEventListener {
      override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        SensorManager.getOrientation(matrix, angles)
        val upright = abs(Math.toDegrees(angles[1].toDouble())) > UPRIGHT_PITCH_DEG
        if (upright) {
          // Held up in front of them: the azimuth of the back camera's axis.
          SensorManager.remapCoordinateSystem(matrix, SensorManager.AXIS_X, SensorManager.AXIS_Z, remapped)
          SensorManager.getOrientation(remapped, angles)
        }
        sinSum += sin(angles[0].toDouble())
        cosSum += cos(angles[0].toDouble())
        samples += 1
        if (event.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) reliable = false
        if (event.values.size > 4 && event.values[4] > COMPASS_MAX_ACCURACY_RAD) reliable = false
      }

      override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) reliable = false
      }
    }
    if (!manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME, main)) {
      done(null)
      return
    }
    main.postDelayed({
      manager.unregisterListener(listener)
      if (samples == 0) {
        done(null)
      } else {
        val magnetic = Math.toDegrees(atan2(sinSum, cosSum))
        val declination = GeomagneticField(
          location.latitude.toFloat(), location.longitude.toFloat(), location.altitude.toFloat(), System.currentTimeMillis(),
        ).declination
        done(HeadingReading(((magnetic + declination) % 360 + 360) % 360, "compass", reliable))
      }
    }, COMPASS_SAMPLE_MS)
  }
}
