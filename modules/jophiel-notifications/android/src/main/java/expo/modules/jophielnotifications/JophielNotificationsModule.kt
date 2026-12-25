package expo.modules.jophielnotifications

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.Exceptions
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

/**
 * Phase 8: notifications as a sense, and the actions that need the listener (reply through a
 * notification's reply button, dismiss, media control). JS owns the switches, the socket and the
 * action channel; this module does the Android parts and the closed-app path.
 */
class JophielNotificationsModule : Module() {
  private val context: Context
    get() = appContext.reactContext?.applicationContext ?: throw Exceptions.ReactContextLost()

  override fun definition() = ModuleDefinition {
    Name("JophielNotifications")

    Events("onNotifications", "onGuidance", "onLineDue")

    /** "Notification access" is on for Jophiel. */
    Function("hasAccess") { hasAccess(context) }

    /** Android's notification access page (Jophiel's own entry where Android has one). */
    Function("openAccessSettings") {
      val ctx = context
      val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
          .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, JophielNotificationListener.component(ctx).flattenToString())
      } else {
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
      }
      try {
        start(ctx, intent)
      } catch (e: Exception) {
        start(ctx, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
      }
    }

    /**
     * The Notifications sense switch and the Messages switch. Switching the sense off sends one
     * "all removed"; on again sends what's on the phone now. Also asks Android to bind the
     * listener if it isn't (Samsung battery).
     */
    Function("configure") { enabled: Boolean, messagesOn: Boolean ->
      val ctx = context
      val wasEnabled = Store.enabled(ctx)
      Store.setSwitches(ctx, enabled, messagesOn)
      val listener = JophielNotificationListener.instance
      if (listener != null) {
        if (wasEnabled != enabled) listener.setEnabled(enabled)
      } else {
        // Not bound (no access, or Samsung killed it): the clear can't wait for a listener that
        // may never come back. Switching on again resyncs once it binds.
        if (wasEnabled && !enabled) Outbox.clearAll(ctx)
        if (hasAccess(ctx)) runCatching { NotificationListenerService.requestRebind(JophielNotificationListener.component(ctx)) }
      }
    }

    /** Signed in: where background sends go (token stored encrypted). */
    Function("setReporting") { serverUrl: String, token: String ->
      val ctx = context
      val previous = Store.credentials(ctx)
      // Another server: what the last one was told means nothing here.
      if (previous != null && previous.serverUrl != serverUrl) {
        Store.clearAccount(ctx)
        Guidance.reset(ctx)
      }
      Store.setCredentials(ctx, Store.Credentials(serverUrl, token))
    }

    /** Logout: queued batches dropped, no more sends. */
    Function("clearReporting") {
      val ctx = context
      Outbox.cancelAll(ctx)
      Store.clearAccount(ctx)
      Guidance.reset(ctx)
      Contacts.forgetCache()
    }

    /** JS live: batches come to JS (`onNotifications`) for the socket. */
    Function("startLive") {
      val ctx = context
      Outbox.setLive(ctx) { id, body ->
        try {
          sendEvent("onNotifications", mapOf("id" to id, "body" to body))
        } catch (e: Throwable) {
          // JS went away between the check and the send: the batch takes the background path.
          main.post { Outbox.settled(ctx, id, sent = false) }
        }
      }
    }

    Function("stopLive") { Outbox.setLive(context, null) }

    /** JS may send batch `id` now (false: it timed out and went the background way; drop it). */
    Function("claim") { id: String -> Outbox.claim(id) }

    /** JS sent batch `id` over the socket (`sent`), or has no socket: then it goes as a background POST. */
    Function("settled") { id: String, sent: Boolean -> Outbox.settled(context, id, sent) }

    // ---- Live guidance (Guidance.kt) ----

    /** Something about the trip she's guiding changed (a `guidance` frame or push), or JS just connected. */
    Function("refreshGuidance") { Guidance.refresh(context) }
    // Her lines can go by this phone's own place on the route (`follows_routes`).
    Function("followsRoutes") { true }

    /** A call is on: due lines go to JS (`onLineDue`), with the ones to fetch ahead (`onGuidance`). Off: they're shown. */
    Function("setGuidanceVoice") { on: Boolean ->
      Guidance.setVoice(
        context,
        if (!on) null else object : Guidance.Voice {
          override fun lines(json: String) = tell("onGuidance", "lines", json)
          override fun due(json: String) = tell("onLineDue", "line", json)
        },
      )
    }

    /** JS says this line now (false: too late, it was shown instead). */
    Function("claimLine") { id: String -> Guidance.claim(id) }

    /** Asked right before it's said: false once its step passed or she replaced it. */
    Function("lineWanted") { id: String -> Guidance.wanted(id) }

    Function("lineStarted") { id: String -> Guidance.started(id) }

    /** It wasn't said after all: shown as a notification if it's still for now. */
    Function("lineUnsaid") { id: String -> Guidance.unsaid(context, id) }

    /** It was said: `played` or `cut`, in which wording, how much was heard, and who it cut in on. */
    Function("lineSaid") { id: String, status: String, version: String, heardChars: Int, cutInOn: String? ->
      Guidance.settle(context, id, status, version, heardChars, cutInOn)
    }

    /** Settings → Developer: the log of a test walk (GpsLog), whether it's on and how much is in it. */
    Function("gpsLog") { mapOf("on" to Store.gpsLog(context), "bytes" to GpsLog.bytes(context).toDouble()) }

    Function("setGpsLog") { on: Boolean -> Store.setGpsLog(context, on) }

    /** False when the file couldn't be deleted. */
    Function("deleteGpsLog") { GpsLog.delete(context) }

    /** For Settings: access, whether the listener is bound, how many notifications she knows of, when last sent. */
    Function("status") {
      val ctx = context
      mapOf(
        "access" to hasAccess(ctx),
        "connected" to (JophielNotificationListener.instance != null),
        "known" to Store.sentKeys(ctx).size,
        "lastSentAt" to Store.lastSentAt(ctx).toDouble(),
      )
    }

    /** Reply through the notification's own reply button. Resolves `{ status, reason }`. */
    AsyncFunction("reply") { key: String, conversationId: String?, revision: Int?, text: String, promise: Promise ->
      val listener = listener(promise) ?: return@AsyncFunction
      listener.reply(key, conversationId, revision, text) { promise.resolve(answer(it)) }
    }

    AsyncFunction("dismiss") { key: String, promise: Promise ->
      val listener = listener(promise) ?: return@AsyncFunction
      listener.dismiss(key) { promise.resolve(answer(it)) }
    }

    /** Play the top hit for `query` through that app's media session (Spotify), without opening it. */
    AsyncFunction("playFromSearch") { packageName: String, query: String, promise: Promise ->
      val listener = listener(promise) ?: return@AsyncFunction
      listener.playFromSearch(packageName, query) { promise.resolve(answer(it)) }
    }

    /** play / pause / next / previous on what's playing. */
    AsyncFunction("mediaControl") { command: String, promise: Promise ->
      val listener = listener(promise) ?: return@AsyncFunction
      listener.mediaControl(command) { promise.resolve(answer(it)) }
    }

    OnDestroy {
      runCatching { Outbox.setLive(context, null) }
      runCatching { Guidance.setVoice(context, null) }
    }
  }

  private val main = android.os.Handler(android.os.Looper.getMainLooper())

  /** JS that's gone doesn't answer, and the line is then shown (Guidance). */
  private fun tell(event: String, key: String, json: String) {
    runCatching { sendEvent(event, mapOf(key to json)) }
  }

  /** The bound listener, or the promise answered with why there's none. */
  private fun listener(promise: Promise): JophielNotificationListener? {
    val listener = JophielNotificationListener.instance
    if (listener != null) return listener
    val ctx = context
    promise.resolve(
      when {
        !hasAccess(ctx) -> answer(Answer("refused", "no_notification_access"))
        !Store.enabled(ctx) -> answer(Answer("refused", "switched_off"))
        else -> answer(Answer("failed", "not_connected"))
      },
    )
    return null
  }

  private fun answer(a: Answer) = mapOf("status" to a.status, "reason" to a.reason)

  private fun hasAccess(context: Context): Boolean =
    NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

  private fun start(context: Context, intent: Intent) {
    val activity = appContext.currentActivity
    if (activity != null) activity.startActivity(intent) else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  }
}
