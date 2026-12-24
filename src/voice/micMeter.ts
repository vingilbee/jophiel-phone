import type { MicReport } from '@/chat/frames'

/**
 * What the mic heard while an utterance was open, as numbers: how loud you were, how loud the rest was, how
 * sure the speech model was. For finding out why a clip came back without words (var/stt.jsonl on the
 * server); nothing in the call reads it. Never audio or words.
 */
export interface MicMeter {
  /** One captured frame, after the VAD has seen it. */
  push: (frame: MeteredFrame) => void
  /** The VAD confirmed speech, which began `ms` ago. */
  began: (ms: number) => void
  report: () => MicReport
  /** How long the mic has been open for this utterance, ms. */
  readonly listenedMs: number
  reset: () => void
}

export interface MeteredFrame {
  ms: number
  rms: number
  /** The speech model's probability, or null when loudness decided. */
  speech: number | null
  /** Confirmed speech, not one of its pauses. */
  talking: boolean
  /** Might turn out to be speech: counted as neither. */
  unsure: boolean
}

const round = (value: number, digits: number) => Number(value.toFixed(digits))
/** RMS and probabilities are 0-1; anything else is a broken frame. */
const unit = (value: number) => Math.min(1, Math.max(0, value))

export function createMicMeter(): MicMeter {
  let listened = 0
  let speechMs = 0
  let peak = 0
  let peakProb: number | null = null
  let talk = { frames: 0, rms: 0, probs: 0, prob: 0 }
  let rest = { frames: 0, rms: 0 }

  const reset = () => {
    listened = 0
    speechMs = 0
    peak = 0
    peakProb = null
    talk = { frames: 0, rms: 0, probs: 0, prob: 0 }
    rest = { frames: 0, rms: 0 }
  }

  return {
    push({ ms, rms, speech, talking, unsure }) {
      if (!Number.isFinite(rms)) return
      listened += ms
      peak = Math.max(peak, rms)
      if (speech !== null) peakProb = Math.max(peakProb ?? 0, speech)
      if (talking) {
        speechMs += ms
        talk.frames += 1
        talk.rms += rms
        if (speech !== null) {
          talk.probs += 1
          talk.prob += speech
        }
      } else if (!unsure) {
        rest.frames += 1
        rest.rms += rms
      }
    },
    began(ms) {
      speechMs += ms
    },
    report() {
      return {
        detector: peakProb === null ? 'loudness' : 'model',
        listened_ms: Math.round(listened),
        speech_ms: Math.round(speechMs),
        peak_level: round(unit(peak), 4),
        ...(talk.frames ? { speech_level: round(unit(talk.rms / talk.frames), 4) } : {}),
        ...(rest.frames ? { noise_level: round(unit(rest.rms / rest.frames), 4) } : {}),
        ...(talk.probs ? { speech_prob: round(unit(talk.prob / talk.probs), 3) } : {}),
        ...(peakProb !== null ? { peak_prob: round(unit(peakProb), 3) } : {}),
      }
    },
    get listenedMs() {
      return listened
    },
    reset,
  }
}
