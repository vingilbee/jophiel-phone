# Jophiel phone app (Android)

Phases 0–3 of `PLAN.md` / `PLAN_PHASE_0-3.md`: login, chat with ticks and an offline queue, push
notifications, settings, first-run setup. Phase 4 (`PLAN_PHASE_4.md`): voice calls with the app open.
Design: `DESIGN.md`. Backend: `../app` (not touched here).

## First time on the Mac

1. Install **Android Studio**. In its SDK Manager install the latest SDK Platform, Platform-Tools and
   Build-Tools. Add to `~/.zshrc`:
   ```sh
   export ANDROID_HOME="$HOME/Library/Android/sdk"
   export PATH="$PATH:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator"
   ```
   Java: Android Studio bundles a JDK. If Gradle complains about Java 21, point `JAVA_HOME` at it:
   `export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"`.
2. Device Manager → create a Pixel-size phone with a **Google Play** system image (needed for push).
3. Start the backend (`../app`) on port 8000, start the emulator, then:
   ```sh
   bun install
   bun run android        # = bunx expo run:android: builds the dev client and installs it
   ```
   Afterwards `bun start` is enough for JS changes (hot reload).

In the emulator the server address is prefilled as `http://10.0.2.2:8000` (the Mac's localhost).
Plain HTTP works only in debug builds; release builds need HTTPS (Tailscale).

## Push notifications (phase 2)

Push is compiled in only when `google-services.json` is in this folder (it's git-ignored):

1. Create a Firebase project → add an Android app with package `com.jophiel.app` → download
   `google-services.json` here.
2. Give the backend a service account for FCM HTTP v1 (backend side).
3. Regenerate the native project and rebuild (a plain rebuild reuses the old `android/` folder,
   which has no Firebase in it):
   ```sh
   bunx expo prebuild --platform android --clean
   bun run android
   ```
   Skipping this gives "No Firebase App '[DEFAULT]'" in older builds; now the app just runs without
   push and logs a warning saying to rebuild.

Without the file the app works; it just doesn't show notification settings or the Setup step.

## Voice (phase 4)

Voice needs the native module in `modules/jophiel-audio` (Kotlin, autolinked). After pulling it, or
after any change under `modules/` or to `app.config.ts`, rebuild the dev client:

```sh
bunx expo prebuild --platform android
bun run android
```

An older build still runs; the call button just stays hidden (no audio module).

- The call button (☎) is in the Chat header, shown when the server reports `voice_enabled`.
- **Emulator:** Extended controls → Microphone → turn on "Virtual microphone uses host audio
  input". Wear headphones on the Mac to try barge-in: the emulator has no real echo cancellation, so
  through the Mac speakers she interrupts herself (that says nothing about the phone).
- **Settings → Developer** (dev builds only): mic meter, the echo test for the S21 (step 4.2b),
  live VAD tuning and the echo fallbacks. Tuning is saved on the phone; **Copy** puts it on the
  clipboard as JSON.
- **Mic test** (Settings → Developer, release builds too): five sentences recorded with the headphones' mic several
  ways (as on a call, effects off, other mic sources) and with the phone's, as 16 kHz WAVs with `mic_test.json` in
  the app's external files, `mic_test/` (`MicTest.kt`). Only the newest test, deletable there, never uploaded. Pull it with
  `adb pull /sdcard/Android/data/com.jophiel.app/files/mic_test`. **With her voice** does it as a call goes: one open
  mic, her last reply (or a buzz) before each sentence, then a long quiet and one more sentence: the AirPods without
  the silent track below (the control, first so nothing before it helps: its mic should go dead), with it, and the
  phone's mic with it.
- **The mic stays awake** (`SilentOutput.kt`): on the S21 the mic gave only exact zeros from 3.0 s after her voice
  ended until she spoke again, most likely because Android puts an idle output to sleep after 3 s. So a silent
  voice-call track plays for as long as the mic is open (muted too; not while a phone call or another app has the
  audio). Under it, `DeadMicWatch.kt` reopens a mic that gives 1 s of exact zeros while she isn't playing, at any point
  in the call, then after 3, 6, 12, 24 and every 30 s if it stays dead.
- **Lines during a call** (live guidance, the audio half): `session.sayLine` plays a line fetched
  ahead (`src/voice/lines.ts`) on its own native track. A `now` line cuts in: her reply is held and
  goes on from the same word, and what you're saying keeps being recorded. A `soon` line waits for a
  pause and is dropped if `stillWanted` says no. `onOutcome` says whether
  it played, how much was heard and who it cut in on. `cutIn` is her wording for when it cuts in. The
  Developer screen's **Lines during a call** plays a stand-in line, 8 s after you press. Needs a build
  with this module.
- **What is sent:** nothing until you talk (`src/voice/micGate.ts`), then from 1.5 s before the speech model's
  onset: in noise as loud as you it's sure only a word or two late. 150 ms when you talk over her or right after
  one of her lines, so she never hears herself as you.
- **Microphone on calls** (Settings → Voice): Automatic, This phone or Headset (`MicChoice.kt`). "This phone" keeps
  her voice in the headphones; if Android goes on using the headset's mic, her voice moves to the speaker. The call
  view shows what's really in use.
- **What the mic heard** goes with each clip as numbers (`src/voice/micMeter.ts`): the mic in use, loudness, noise,
  speech probability; also when a mic open 3 s or more is closed with no clip. In the backend's `var/stt.jsonl`.
- **Typing during a call** mutes the mic until you unmute it. The reply is spoken, also when you've unmuted
  meanwhile and aren't talking. Stop names the reply it's about.
- A clip with no words in it shows "Didn't catch that" for 4 s.
- **Sounds, for when you can't look** (`src/voice/cues.ts`): two notes going up once the server has saved what you said
  as a message; two lower notes going down when it was lost (no words understood, an error, no answer, the connection
  dropped before it was saved): say it again. Neither: the mic never took it for speech. They play as lines, so never
  over either of you.

- A sound that pauses her and turns out to be nothing lets her go on, also when it came before her reply's first audio.

## Live guidance

She guides a Google Maps trip with lines written ahead; the phone says each at its distance. Contract:
`../app/backend/app/services/guidance.py`.

- **When** is native (`modules/jophiel-notifications`: `GuidanceLogic.kt` decides, `Guidance.kt` does the
  rest), beside the listener that reads Maps' notification, so it goes on with the app closed. It
  reads the trip on a `guidance` frame or push, at each new step and 3 s after, and every 20 s.
- **By the route** (on foot, to a place she sent Maps to): a line is for a step of Google's route and is due by where this
  phone's GPS has them on it, whatever Maps shows: within its metres of the turn, past the turn before it (two turns under
  15 m apart count as one place), not once it's behind them, and not while they're off the line or walking back. A distance under 10 m
  counts as 10: GPS can't tell nearer. The way out's line (step 1) is said at once, whichever way they walk.
- **Leaving the route** (`RouteLeft`): over 25 m (or twice the GPS error) further from its line than they were, for 8 s, or
  walking back along it; not in a route's first 40 s, not once they've arrived, not when they're coming back to it, never on poor
  GPS. The place report then has `left` (`off` / `against`), the backend reads another route from where they are, and the phone
  reads the trip every 3 s for 45 s, so a lost push doesn't hold it up. The new route begins with the last 30 s of positions
  (`RouteWalk`). Simulated: `RouteLeftTest`, `RouteAgainTest`.
- **GPS too poor** (`RouteTrust`: no position within 30 m of error for 10 s, or near the line without knowing which part of
  it; good again after 5 s of good ones) or refused. Far from the line isn't poor GPS: they're off the route, and it's left. When it is too poor, the backend is told (`PUT /api/phone/guidance/place`: route, step, `gps` or `maps`)
  and serves the lines for the steps Maps shows until it's good again. Every other trip goes by Maps too, as below.
- **How far, by Maps**: Maps' own distance. For the last stretch (about 35 to 50 m on foot) Maps shows none: then the last
  one less the metres walked since, by its progress bar's count, else at walking pace.
- **Maps' own words** are given only for a step that has been on show 2 s without a break: during a reroute Maps
  flips between steps. Never for a step Maps gave no distance for, which is what "Rerouting..." is. Her own lines don't
  wait. On a trip by the route they aren't given at all.
- **On a call** (muted too) `src/guidance` fetches the audio ahead and says the line. One due before its audio is made (a new
  route's first line) waits up to 8 s for it, and up to 8 s more for a slow download, then it's shown. **With no call**,
  or if JS doesn't answer in 1.5 s, it's a notification with a buzz (channel "Directions").
- **Which step**: Maps' words, and for two steps in a row in the same words the distance: suddenly further than
  a point you were close to, or Maps' metre count 15 m past it, for 2 s. The backend hears of it as
  `navigation.step_repeat`.
- **In the chat** a trip is one entry where it began (`TripEntry`), opening to the lines that reached you.
- What became of each line is kept on the phone until the backend has it.
- `trip_distances.csv` (`adb pull /sdcard/Android/data/com.jophiel.app/files/trip_distances.csv`): each
  update of Maps' notification in numbers, never a street.
- **Where on the route** (`RouteTracker.kt`, `RouteFollow.kt`): on foot, with a route of Google's from the backend, the
  phone's GPS is on (a position every 2 s) while Maps shows the trip, and each position is placed on the route's line: the
  step, metres to its turn, metres off the line, and going with it, against it, or standing still. Her lines are timed
  by that. Simulated walks: `RouteFollowTest`; the lines said on them: `RouteLinesTest`.
- **What she's told of it** (`Whereabouts`, `RouteSense`, `WhereTold`): metres to the next turn and from the last, on or off
  the route, which way they go and last walked, how exact and how old: `where` in `PUT /api/phone/guidance/place`, never a
  position. At once when one of those changes, else every 5 s on a call and 15 s without one. A stop shows late: 25 s after
  it at 5 m of GPS error, about 53 s at 10 m. Needs a backend that knows `where` and `left`: an older one refuses the report.
- **GPS log** (Settings → Developer → Keep a GPS log, off by default, release builds too): positions, where on the route
  that put them and what Maps showed then, one JSON object a line. `adb pull
  /sdcard/Android/data/com.jophiel.app/files/trip_gps.jsonl`, then delete it there. Nothing sends it; signing out deletes it.
- Needs a backend that knows `says_lines` and `follows_routes`: an older one refuses the whole `sense` frame.

## Release build (real phone over Tailscale)

The dev build needs Metro on the Mac; the release build carries its own JS and talks to the backend
over HTTPS only, i.e. through Tailscale (`tailscale serve --bg 8000` on the Mac, then log in with
`https://<mac>.<tailnet>.ts.net`).

Release builds are signed with Jophiel's own key, kept outside the repo in `~/.jophiel-release/`
(`jophiel-release.jks` + `keystore.properties`; `plugins/withReleaseSigning.js` reads it at build time).
**Back that folder up**: without it the installed app can't be updated. Without the folder, release
builds fail instead of signing with the debug key.

```sh
bunx expo prebuild --platform android
cd android && ./gradlew assembleRelease      # needs ANDROID_HOME (see above)
adb install -r app/build/outputs/apk/release/app-release.apk
```

Debug and release builds have different keys: switching between them on the phone means
uninstalling first (local settings and login are lost; chats live on the backend). R8 shrinking is
off (it stripped WorkManager's constructor and crashed the app on launch).

## Scripts

| | |
|---|---|
| `bun run android` | build + install the dev build |
| `bun start` | Metro for the dev build |
| `bun run typecheck` | `tsc --noEmit` |
| `bun run lint` | oxlint |
| `bun test src` | unit tests (store/merge, queue, ticks, backoff, markdown, notification grouping, voice frames/fencing, VAD, player, lines, mic gate, the call itself, guidance) |
| `bun run gen:api` | regenerate `src/api/types.gen.ts` from the backend's `/openapi.json` |

## Layout

```
src/app/            screens (Expo Router): (auth)/login, (main)/index = chat, settings, setup/[step]
src/chat/           frames.ts (WS protocol), model.ts (store + merge + ticks), queue.ts, connection.ts, voice.ts (voice half of the socket), ChatProvider
src/push/           plan.ts (pure), display.ts (notifee), background.ts, registration.ts (FCM)
src/settings/       versioned phone-side settings
src/connection/     backoff + banner state
src/setup/          permission reads (always from Android)
src/voice/          voice call: useVoiceSession (ported from the web), VAD, ring buffer, player, capture, tuning
modules/jophiel-audio/  native mic + playback in one Android voice-communication session (Kotlin)
modules/jophiel-senses/ phone senses: live readers, geofences, motion, background PUT (Kotlin)
modules/jophiel-actions/ her actions: Maps, volume, ringer/DND, alarms, opening apps/links, Spotify, WhatsApp drafts (Kotlin)
modules/jophiel-notifications/ notifications as a sense (listener), replies, dismiss, media control (Kotlin)
src/actions/        the phone-action channel: parse, checks, dispatch, answer once
src/notifications/  notification frames over the socket while live
src/senses/         phone senses controller (sense frames), groups, places
src/components/     UI building blocks
src/theme/          palette + type tokens
plugins/            config plugins: notification status-bar icon, release signing
```
