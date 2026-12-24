import { NativeModule, requireOptionalNativeModule } from 'expo'

/**
 * Voice audio on Android (local Expo module, Kotlin in ./android): mic capture and reply playback
 * in one voice-communication session, so Android's echo canceller removes her voice from the mic.
 * All the logic (VAD, barge-in, segments, jitter cushion) lives in JS under src/voice/.
 */

export type AudioRoute = 'speaker' | 'headphones' | 'bluetooth' | 'earpiece' | 'none'

/** The mic in use: 'phone' its own, 'bluetooth' / 'bluetooth_le' / 'wired' / 'usb' the headset's, else 'type_<n>'. */
export type AudioInput = 'none' | 'phone' | 'bluetooth' | 'bluetooth_le' | 'wired' | 'usb' | (string & {})

/** Which mic a call listens with (Settings → Voice). */
export type MicChoice = 'auto' | 'phone' | 'headset'

export type JophielAudioEvents = {
  /**
   * One 20 ms mic frame: 16 kHz mono 16-bit PCM (little endian, base64), its RMS (0–1) and, once the
   * speech model (Silero VAD, assets/silero_vad.onnx) has loaded, how likely the newest 32 ms is speech.
   */
  onFrame: (event: { pcm: string; rms: number; speech?: number }) => void
  /** Everything queued has played. */
  onPlaybackDrained: () => void
  /** The line `playLine` started is over by itself (not after `stopLine`); how much of it played. */
  onLineEnded: (event: { token: number; playedFrames: number }) => void
  /** A call or another app took the audio (`focus_lost`), or the mic stopped working (`mic_lost`). */
  onInterrupted: (event: { reason: 'focus_lost' | 'mic_lost' }) => void
  /** Output moved (headphones plugged in or out). */
  onRouteChanged: (event: { route: AudioRoute }) => void
  /**
   * The mic Android settled on. `refused`: the phone's own was asked for and Android kept the headset's, so her
   * voice moved to the loudspeaker, which goes with the phone's mic.
   */
  onInputChanged: (event: { input: AudioInput; refused: boolean }) => void
  /** Phase 5: the audio came back after `focus_lost` (the phone call ended); the mic is open again. */
  onFocusRegained: () => void
  /** Phase 5: a native timer (`setTimer`) fired. */
  onTimer: (event: { id: number }) => void
  /** Phase 5: pressed on the call notification, or the headset button (`button`). */
  onCallAction: (event: { action: CallAction }) => void
  /** Phase 5: the call has to end (`swiped`: the app was swiped away from recents). */
  onCallEnded: (event: { reason: 'swiped' }) => void
  /**
   * Phase 5: Android promoted the call service to the foreground (`running: true`), refused to, or
   * it stopped (`false`). `startCallService` only submits the request; this is the answer.
   */
  onCallServiceState: (event: { running: boolean }) => void
  /** The Mic test moved on: which recording, and the sentence to say (absent: the mic settles; -1: stay quiet; -2: she's talking). */
  onMicTest: (event: MicTestProgress) => void
}

export interface MicTestProgress {
  key: string
  index: number
  total: number
  cue?: number
}

export type CallAction = 'interrupt' | 'talk' | 'mute' | 'unmute' | 'end' | 'button'

declare class JophielAudioModule extends NativeModule<JophielAudioEvents> {
  /** Opens the mic and the voice session. Resolves with the capture sample rate (16000). */
  startCapture(): Promise<number>
  stopCapture(): void
  /** Stops delivering frames without tearing the mic down. */
  setMuted(muted: boolean): void
  isCapturing(): boolean
  /**
   * Queues PCM at `sampleRate` after `leadFrames` of silence. Returns the frame position where the
   * audio starts, or -1 if nothing was queued.
   */
  enqueue(pcm: Uint8Array, sampleRate: number, leadFrames: number): number
  pause(): void
  resume(): void
  /** Drops everything queued and playing; the next audio starts a new track (positions from 0). */
  stopPlayback(): void
  /** Frames of the current track that have played (the playback clock). */
  playedFrames(): number
  /** RMS of the audio playing right now, 0 when paused or silent. */
  level(): number
  /**
   * Plays one whole line over the reply, on its own track: the reply is held where it is and goes on
   * `gapMs` after the line, unless `pause` holds it too. Returns the line's token, or -1 if it can't
   * play. Missing in a build made before live guidance.
   */
  playLine?(pcm: Uint8Array, sampleRate: number, gapMs: number): number
  /** Cuts the line off (no `onLineEnded`); returns the frames of it that played. */
  stopLine?(): number
  /** RMS of the line playing right now, 0 with none. */
  lineLevel?(): number
  route(): AudioRoute
  /** Which mic calls listen with, from now on (also mid-call). Missing in an older build. */
  setMicrophone?(choice: MicChoice): void
  /** The mic really in use now. Missing in an older build. */
  input?(): AudioInput
  /**
   * The Mic test (MicTest.kt), outside a call: the sentences recorded several ways into the app's external
   * files. Resolves with its notes as JSON text, or null if stopped. Missing in an older build.
   */
  runMicTest?(sentences: string[], quietMs: number, sentenceMs: number): Promise<string | null>
  /** The same as a call goes: `her` plays before each sentence on one open mic. Missing in an older build. */
  runCallMicTest?(sentences: string[], quietMs: number, sentenceMs: number, waitMs: number, her: Uint8Array, sampleRate: number): Promise<string | null>
  stopMicTest?(): void
  savedMicTest?(): string | null
  deleteMicTest?(): boolean
  /** Stops capture and playback and gives the audio mode and focus back to Android. */
  endSession(): void
  /** Phase 5: fires `onTimer({ id })` once after `ms`, also with the app in the background. */
  setTimer(id: number, ms: number): void
  clearTimer(id: number): void
  /**
   * Phase 5: the foreground service that keeps a call going in the background. Start it while the
   * app is visible (Android 14 refuses otherwise). False if the request itself was refused; whether
   * Android then promotes it comes as `onCallServiceState`.
   */
  startCallService(): boolean
  stopCallService(): void
  isCallServiceRunning(): boolean
  /** The call notification's text, its context action (null = none) and the Mute/Unmute action. */
  updateCallNotification(text: string, primary: 'interrupt' | 'talk' | null, muted: boolean): void
  /** A note after the call ended by itself in the background. */
  showCallEndedNotification(text: string): void
}

/** Null in a build made before this module existed: rebuild with `bunx expo run:android`. */
export default requireOptionalNativeModule<JophielAudioModule>('JophielAudio')
