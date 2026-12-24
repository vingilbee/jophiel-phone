/** The Mic test's words and what its notes say, for the Developer screen (the recording is native, MicTest.kt). */

/** Said in every recording, so they can be compared. */
export const SENTENCES = ['Which way?', 'What is a pedestrian overpass?', 'How far is it?', 'Is it left or right?', 'Are you still there?']
/** Only the noise, at the start of each recording. */
export const QUIET_MS = 2_000
export const SENTENCE_MS = 3_500
/** As a call: how much of her voice before each sentence, and the long quiet near the end. */
export const HER_SECONDS = 3
export const LONG_QUIET_MS = 12_000
/** The native test's cue while she talks. */
const HER_CUE = -2

const NAMES: Record<string, string> = {
  headphones_now: 'AirPods, as on a call now',
  headphones_no_silence: 'AirPods, without the fix',
  headphones_effects_off: "AirPods, Android's effects off",
  headphones_recognition: 'AirPods, speech recognition mic',
  headphones_unprocessed: 'AirPods, unprocessed mic',
  phone_now: "The phone's own mic, as on a call now",
}

export const recordingName = (key: string) => NAMES[key] ?? key

/** What to do right now, from a progress event's cue. */
export function cueText(cue: number | undefined): string {
  if (cue === undefined) return 'Wait…'
  if (cue === HER_CUE) return 'She’s talking. Stay quiet…'
  return cue < 0 ? 'Stay quiet…' : (SENTENCES[cue] ?? '')
}

export interface SavedMicTest {
  startedAt: number
  /** `silence`: the silent track that keeps the output awake was on; null in an older test. */
  recordings: { key: string; mic: string; rightMic: boolean; silence: boolean | null }[]
}

/** The saved notes, or null when there are none or they can't be read. */
export function readNotes(text: string | null): SavedMicTest | null {
  if (!text) return null
  try {
    const notes = JSON.parse(text) as { startedAt?: unknown; recordings?: { key?: unknown; device?: { mic?: unknown }; rightMic?: unknown; silence?: unknown }[] }
    if (typeof notes.startedAt !== 'number' || !Array.isArray(notes.recordings)) return null
    return {
      startedAt: notes.startedAt,
      recordings: notes.recordings.map((r) => ({
        key: String(r.key),
        mic: String(r.device?.mic ?? 'none'),
        rightMic: r.rightMic === true,
        silence: typeof r.silence === 'boolean' ? r.silence : null,
      })),
    }
  } catch {
    return null
  }
}
