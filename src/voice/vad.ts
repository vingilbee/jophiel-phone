// From ../app/frontend/src/audio/vad.ts at web commit db6ba59. The phone adds the speech model
// (`speech` per frame from modules/jophiel-audio's Silero VAD) and the utterance cap; the loudness
// path is the web's, kept in step with it.
/**
 * Voice activity detection and utterance endpointing.
 *
 * This is what replaces a fixed listening window. A 20-second timer either cuts
 * the user off mid-sentence or leaves the mic open through 18 seconds of
 * silence; neither feels like talking to something. Instead: speech ends when
 * the user actually stops talking, detected as a run of quiet frames.
 *
 * On the phone a frame can carry `speech`, the probability from a small speech
 * model (Silero VAD, run natively): then it decides, not loudness. Seen on a bus
 * 2026-12-22: loudness over a noise floor split sentences, let street noise hold
 * the mic for up to a minute and sent clips of pure noise. Without `speech` (the
 * model didn't load, an older build) RMS plus an adaptive noise floor decides,
 * as on the web.
 */

export interface VadConfig {
  /** Speech must exceed the noise floor by this ratio to count. */
  speechRatio: number
  /** Absolute floor, so a silent room can't make the threshold ~0. */
  minThreshold: number
  /** Quiet time after speech before the utterance is considered over. */
  hangoverMs: number
  /** Speech must last this long to count as a real onset (rejects clicks). */
  minSpeechMs: number
  /**
   * Before an onset is confirmed, a dip shorter than this doesn't restart the
   * count. Speech dips below the threshold between syllables and words; with
   * 8ms frames, demanding an unbroken run makes a longer `minSpeechMs`
   * almost unreachable for normal talking.
   */
  onsetGapMs: number
  /** Speech model: probability that starts speech (Silero's usual 0.5). */
  speechProb: number
  /** Speech model: while speaking, frames at least this likely still count (Silero's 0.15 under the start). */
  keepProb: number
  /**
   * The longest one utterance can run without a pause that ends it: then it ends anyway, so nothing
   * (noise the model still takes for speech, a stuck mic) holds the mic open. 0 = no cap.
   */
  maxUtteranceMs: number
}

export const DEFAULT_VAD: VadConfig = {
  speechRatio: 2.5,
  minThreshold: 0.012,
  // ~800ms is the sweet spot: shorter clips people who pause mid-thought,
  // longer and the assistant feels slow to respond.
  hangoverMs: 800,
  minSpeechMs: 150,
  onsetGapMs: 120,
  speechProb: 0.5,
  keepProb: 0.35,
  maxUtteranceMs: 15_000,
}

export type VadEvent = 'speech-start' | 'speech-end'

export function createVad(
  sampleRate: number,
  /**
   * `ms` dates the event, since both are confirmed only after the fact.
   * For 'speech-start' it is how long ago the confirmed speech began (short
   * dips included), i.e. it began that long before the frame just pushed
   * (barge-in uses it to send pre-roll from the real onset). For 'speech-end'
   * it is how long it has been quiet, i.e. how far back the last speech frame
   * was; timing marks use it to date the real end of speech rather than the
   * moment the hangover expired.
   */
  onEvent: (e: VadEvent, ms: number) => void,
  config: VadConfig = DEFAULT_VAD,
) {
  let noiseFloor = config.minThreshold
  let minSpeechMs = config.minSpeechMs
  let hangoverMs = config.hangoverMs
  let speechRatio = config.speechRatio
  let speaking = false
  let speechMs = 0
  let quietMs = 0
  // Time since speech-start, short dips included: what the utterance cap counts.
  let utteranceMs = 0
  // The newest frame's speech probability, or null when that frame had none (loudness decided).
  let lastSpeech: number | null = null
  // Time since the first loud frame of a not-yet-confirmed onset, gaps
  // included: what pre-roll needs to reach back to where speech began.
  let onsetElapsedMs = 0

  return {
    /**
     * Feed one captured frame. `samples` is the frame length; `speech` the speech model's
     * probability for it, when there is one.
     */
    push(rms: number, samples: number, speech?: number | null) {
      const frameMs = (samples / sampleRate) * 1000
      const threshold = Math.max(noiseFloor * speechRatio, config.minThreshold)
      const model = typeof speech === 'number' && Number.isFinite(speech)
      lastSpeech = model ? (speech as number) : null
      const loud = model
        ? (speech as number) >= (speaking ? Math.min(config.keepProb, config.speechProb) : config.speechProb)
        : rms > threshold

      if (speaking) {
        utteranceMs += frameMs
        if (config.maxUtteranceMs > 0 && utteranceMs >= config.maxUtteranceMs) {
          // Held open too long: end it here. What follows starts a new onset.
          speaking = false
          speechMs = 0
          quietMs = 0
          utteranceMs = 0
          onEvent('speech-end', 0)
          return
        }
      }

      if (loud) {
        quietMs = 0
        speechMs += frameMs
        if (!speaking) onsetElapsedMs += frameMs
        if (!speaking && speechMs >= minSpeechMs) {
          speaking = true
          utteranceMs = 0
          onEvent('speech-start', onsetElapsedMs)
          onsetElapsedMs = 0
        }
      } else {
        // Only adapt the noise floor while nobody is talking, or the user's own
        // voice drags the threshold up until they get cut off.
        noiseFloor = noiseFloor * 0.97 + rms * 0.03
        if (speaking) {
          quietMs += frameMs
          if (quietMs >= hangoverMs) {
            const endedAgoMs = quietMs
            speaking = false
            speechMs = 0
            quietMs = 0
            utteranceMs = 0
            onEvent('speech-end', endedAgoMs)
          }
        } else if (speechMs > 0) {
          quietMs += frameMs
          onsetElapsedMs += frameMs
          if (quietMs > config.onsetGapMs) {
            speechMs = 0
            quietMs = 0
            onsetElapsedMs = 0
          }
        }
      }
    },
    get speaking() {
      return speaking
    },
    /**
     * How much sustained speech confirms an onset. Raised while the assistant
     * talks, so a short "mm-hm" or a burst of her own echo doesn't cut her off.
     */
    setMinSpeechMs(ms: number) {
      minSpeechMs = ms
    },
    /**
     * Quiet time that ends an utterance. Shortened while the assistant is
     * held mid-reply: an "I see" should resume her quickly, and a pause there
     * costs only a resume, not a cut-off question.
     */
    setHangoverMs(ms: number) {
      hangoverMs = ms
    },
    /**
     * How far above the noise floor speech must be. Lowered while the
     * assistant talks: her voice leaking into the mic raises the floor, which
     * would otherwise raise the bar exactly when the user needs to cut in.
     */
    setSpeechRatio(ratio: number) {
      speechRatio = ratio
    },
    /** Internal state, for dev diagnostics only. */
    get stats() {
      return {
        noiseFloor,
        threshold: Math.max(noiseFloor * speechRatio, config.minThreshold),
        speaking,
        speechMs,
        quietMs,
        utteranceMs,
        /** The newest frame's speech probability; null = loudness decided it. */
        speech: lastSpeech,
      }
    },
    reset() {
      // Each follow-up starts after audio has played through the speakers.
      // Even with echo cancellation, that residual output can raise the
      // adaptive floor enough that normal speech is missed on the next turn.
      // Start endpointing the new utterance from the configured baseline.
      noiseFloor = config.minThreshold
      speaking = false
      speechMs = 0
      quietMs = 0
      onsetElapsedMs = 0
      utteranceMs = 0
      lastSpeech = null
    },
  }
}

/**
 * Where to start sending what you said while she was listening: well before the VAD's onset, since in noise as
 * loud as you the speech model is sure only a word or two late. Never from before `quietFrom` (her own line was
 * still sounding), except for the usual padding, and never before `unsentFrom`.
 */
export function listeningStart(
  onset: { endPosition: number; speechMs: number; sampleRate: number },
  lead: { leadMs: number; paddingMs: number },
  quietFrom: number,
  unsentFrom: number,
): number {
  const { endPosition, speechMs, sampleRate } = onset
  const near = speechOnsetPosition(endPosition, speechMs, sampleRate, lead.paddingMs)
  const far = speechOnsetPosition(endPosition, speechMs, sampleRate, lead.leadMs)
  return Math.max(Math.min(near, Math.max(far, quietFrom)), unsentFrom)
}

/**
 * Absolute sample position where confirmed speech began, minus `paddingMs` of
 * lead-in so a soft first consonant isn't clipped. `endPosition` is the
 * capture position right after the frame that confirmed speech.
 */
export function speechOnsetPosition(
  endPosition: number,
  speechMs: number,
  sampleRate: number,
  paddingMs: number,
): number {
  const back = Math.ceil(((speechMs + paddingMs) / 1000) * sampleRate)
  return Math.max(0, endPosition - back)
}
