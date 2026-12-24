import JophielAudio, { type AudioInput, type AudioRoute, type CallAction, type MicChoice, type MicTestProgress } from '../../modules/jophiel-audio'
import { startNativeCapture, type CaptureFrame, type MicCapture } from './capture'
import { createLinePlayer, type LinePlayer } from './lines'
import { createPcmPlayer, type PcmPlayer } from './player'
import { clearTimeout, setTimeout } from './timers'

export type { AudioInput, AudioRoute, MicChoice }

/** The native module is in this build (a build made before phase 4 doesn't have it). */
export const audioAvailable = JophielAudio !== null

/** This build can say lines over a call (one made before live guidance can't). */
export const linesAvailable = typeof JophielAudio?.playLine === 'function'

function native() {
  if (!JophielAudio) {
    throw Object.assign(new Error('This build has no voice audio. Rebuild the app.'), { code: 'ERR_NO_AUDIO_MODULE' })
  }
  return JophielAudio
}

export function startCapture(onFrame: (frame: CaptureFrame) => void): Promise<MicCapture> {
  const audio = native()
  return startNativeCapture(
    {
      startCapture: () => audio.startCapture(),
      stopCapture: () => audio.stopCapture(),
      setMuted: (muted) => audio.setMuted(muted),
      isCapturing: () => audio.isCapturing(),
      onFrame: (listener) => audio.addListener('onFrame', listener),
    },
    onFrame,
  )
}

export function createPlayer(): PcmPlayer {
  const audio = native()
  return createPcmPlayer({
    enqueue: (pcm, sampleRate, leadFrames) => audio.enqueue(pcm, sampleRate, leadFrames),
    pause: () => audio.pause(),
    resume: () => audio.resume(),
    stopPlayback: () => audio.stopPlayback(),
    playedFrames: () => audio.playedFrames(),
    level: () => audio.level(),
    onDrained: (listener) => audio.addListener('onPlaybackDrained', listener),
    clock: { setTimeout, clearTimeout },
  })
}

/** Lines said over the call (./lines). Null in a build whose audio module can't play them yet. */
export function createLines(events: Parameters<typeof createLinePlayer>[1]): LinePlayer | null {
  const audio = native()
  if (!audio.playLine) return null
  return createLinePlayer(
    {
      playLine: (pcm, sampleRate, gapMs) => audio.playLine?.(pcm, sampleRate, gapMs) ?? -1,
      stopLine: () => audio.stopLine?.() ?? 0,
      lineLevel: () => audio.lineLevel?.() ?? 0,
      onLineEnded: (listener) => audio.addListener('onLineEnded', listener),
      clock: { setTimeout, clearTimeout },
    },
    events,
  )
}

const noSubscription = { remove() {} }

/** A call or another app took the audio, or the mic stopped working. */
export function onAudioInterrupted(listener: (reason: 'focus_lost' | 'mic_lost') => void) {
  return JophielAudio ? JophielAudio.addListener('onInterrupted', (event) => listener(event.reason)) : noSubscription
}

export function onRouteChanged(listener: (route: AudioRoute) => void) {
  return JophielAudio ? JophielAudio.addListener('onRouteChanged', (event) => listener(event.route)) : noSubscription
}

export function currentRoute(): AudioRoute {
  return JophielAudio ? JophielAudio.route() : 'none'
}

/** This build can choose the mic. */
export const micChoiceAvailable = typeof JophielAudio?.setMicrophone === 'function'

/** Which mic calls listen with; what Android then really uses comes as `onInputChanged`. */
export function setMicrophone(choice: MicChoice) {
  JophielAudio?.setMicrophone?.(choice)
}

export function currentInput(): AudioInput {
  return JophielAudio?.input?.() ?? 'none'
}

export function onInputChanged(listener: (input: AudioInput, refused: boolean) => void) {
  return JophielAudio ? JophielAudio.addListener('onInputChanged', (event) => listener(event.input, event.refused)) : noSubscription
}

export type { CallAction, MicTestProgress }

/** This build has the Mic test (Developer screen). */
export const micTestAvailable = typeof JophielAudio?.runMicTest === 'function'

/** Records the test; the notes as JSON text, or null if it was stopped. Rejects with the reason. With `call`, she talks before each sentence. */
export async function runMicTest(
  sentences: string[],
  { quietMs, sentenceMs, call }: { quietMs: number; sentenceMs: number; call?: { waitMs: number; her: Int16Array; sampleRate: number } },
  onProgress: (progress: MicTestProgress) => void,
) {
  const audio = native()
  const subscription = audio.addListener('onMicTest', onProgress)
  try {
    if (call) {
      const her = new Uint8Array(call.her.buffer, call.her.byteOffset, call.her.byteLength)
      return (await audio.runCallMicTest?.(sentences, quietMs, sentenceMs, call.waitMs, her, call.sampleRate)) ?? null
    }
    return (await audio.runMicTest?.(sentences, quietMs, sentenceMs)) ?? null
  } finally {
    subscription.remove()
  }
}

export function stopMicTest() {
  JophielAudio?.stopMicTest?.()
}

export function savedMicTest(): string | null {
  return JophielAudio?.savedMicTest?.() ?? null
}

export function deleteMicTest(): boolean {
  return JophielAudio?.deleteMicTest?.() ?? false
}

/** Phase 5: the audio came back after a phone call; the mic is open again. */
export function onFocusRegained(listener: () => void) {
  return JophielAudio ? JophielAudio.addListener('onFocusRegained', () => listener()) : noSubscription
}

/** Phase 5: pressed on the call notification, or the headset button. */
export function onCallAction(listener: (action: CallAction) => void) {
  return JophielAudio ? JophielAudio.addListener('onCallAction', (event) => listener(event.action)) : noSubscription
}

/** Phase 5: the app was swiped away from recents; the call has to end. */
export function onCallEnded(listener: (reason: 'swiped') => void) {
  return JophielAudio ? JophielAudio.addListener('onCallEnded', (event) => listener(event.reason)) : noSubscription
}

/** Phase 5: the call service came up in the foreground (true), was refused or stopped (false). */
export function onCallServiceState(listener: (running: boolean) => void) {
  return JophielAudio ? JophielAudio.addListener('onCallServiceState', (event) => listener(event.running)) : noSubscription
}

/** Phase 5: the foreground service + notification that keeps a call going in the background. */
export function startCallService(): boolean {
  try {
    return JophielAudio?.startCallService() ?? false
  } catch {
    return false
  }
}

export function stopCallService() {
  JophielAudio?.stopCallService()
}

export function updateCallNotification(text: string, primary: 'interrupt' | 'talk' | null, muted: boolean) {
  JophielAudio?.updateCallNotification(text, primary, muted)
}

export function showCallEndedNotification(text: string) {
  JophielAudio?.showCallEndedNotification(text)
}

/** Belt and braces after a call ends: capture and playback off, audio mode and focus given back. */
export function endAudioSession() {
  JophielAudio?.endSession()
}
