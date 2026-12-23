// From ../app/frontend/src/audio/vad.test.ts at web commit db6ba59, plus the phone's speech model and utterance cap.
import { describe, expect, test } from 'bun:test'
import { createVad, DEFAULT_VAD, type VadEvent } from './vad'

const RATE = 16_000
const FRAME = 128 // 8ms

function harness(minSpeechMs: number) {
  const events: Array<[VadEvent, number]> = []
  const vad = createVad(RATE, (e, ms) => events.push([e, ms]))
  vad.setMinSpeechMs(minSpeechMs)
  const feed = (ms: number, rms: number) => {
    for (let t = 0; t < ms; t += 8) vad.push(rms, FRAME)
  }
  return { vad, events, loud: (ms: number) => feed(ms, 0.2), quiet: (ms: number) => feed(ms, 0) }
}

describe('vad onset', () => {
  test('short dips between syllables do not restart the count', () => {
    const { events, loud, quiet } = harness(250)
    // Syllables of ~100ms with ~60ms dips: never 250ms unbroken.
    for (let i = 0; i < 3; i++) {
      loud(96)
      quiet(56)
    }
    expect(events.map(([e]) => e)).toEqual(['speech-start'])
  })

  test('a long enough gap does restart it', () => {
    const { events, loud, quiet } = harness(250)
    loud(160)
    quiet(DEFAULT_VAD.onsetGapMs + 16)
    loud(160)
    expect(events).toEqual([])
  })

  test('speech-start reports elapsed time since speech began, gaps included', () => {
    const { events, loud, quiet } = harness(250)
    loud(96)
    quiet(56)
    loud(96)
    quiet(56)
    loud(64) // 256ms loud in total; confirmed on this run
    const [[, ms]] = events
    expect(ms).toBeGreaterThanOrEqual(96 + 56 + 96 + 56 + 56)
    expect(ms).toBeLessThanOrEqual(96 + 56 + 96 + 56 + 64)
  })
})

function modelHarness(config: Partial<typeof DEFAULT_VAD> = {}) {
  const events: Array<[VadEvent, number]> = []
  const vad = createVad(RATE, (e, ms) => events.push([e, ms]), { ...DEFAULT_VAD, ...config })
  // 20 ms frames, as the phone sends them; `rms` loud throughout: the street.
  const feed = (ms: number, speech: number, rms = 0.3) => {
    for (let t = 0; t < ms; t += 20) vad.push(rms, 320, speech)
  }
  return { vad, events, feed }
}

describe('vad with the speech model', () => {
  test('loud noise the model calls not speech never starts an utterance', () => {
    const { events, feed } = modelHarness()
    feed(5000, 0.02)
    expect(events).toEqual([])
  })

  test('quiet speech the model hears starts and ends one', () => {
    const { events, feed } = modelHarness()
    feed(600, 0.9, 0.001)
    feed(DEFAULT_VAD.hangoverMs + 40, 0.05, 0.001)
    expect(events.map(([e]) => e)).toEqual(['speech-start', 'speech-end'])
  })

  test('once speaking, frames between keep and start probability still count', () => {
    const { events, feed } = modelHarness()
    feed(300, 0.9)
    feed(2000, 0.4) // under 0.5, over 0.35: a soft stretch of the same sentence
    expect(events.map(([e]) => e)).toEqual(['speech-start'])
    feed(DEFAULT_VAD.hangoverMs + 40, 0.2)
    expect(events.map(([e]) => e)).toEqual(['speech-start', 'speech-end'])
  })

  test('the utterance cap ends speech that never pauses', () => {
    const { events, feed } = modelHarness({ maxUtteranceMs: 3000 })
    feed(3200, 0.9) // starts at ~160 ms, capped 3 s later
    expect(events.map(([e]) => e)).toEqual(['speech-start', 'speech-end'])
    // Still talking: what follows starts a new utterance.
    feed(400, 0.9)
    expect(events.map(([e]) => e)).toEqual(['speech-start', 'speech-end', 'speech-start'])
  })

  test('no cap with 0', () => {
    const { events, feed } = modelHarness({ maxUtteranceMs: 0 })
    feed(30_000, 0.9)
    expect(events.map(([e]) => e)).toEqual(['speech-start'])
  })

  test('a frame without a probability falls back to loudness', () => {
    const events: VadEvent[] = []
    const vad = createVad(RATE, (e) => events.push(e))
    for (let t = 0; t < 400; t += 20) vad.push(0.2, 320, undefined)
    expect(events).toEqual(['speech-start'])
    expect(vad.stats.speech).toBeNull()
  })
})
