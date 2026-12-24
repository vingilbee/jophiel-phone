/**
 * Two short sounds for a call with the screen out of sight: what you just said reached her ('sent',
 * two notes going up), or it didn't and has to be said again ('again', two lower notes going down).
 * They play as lines (./lines), so they come through the same output as her voice.
 */
import type { SpokenLine } from './lines'

export type Cue = 'sent' | 'again'

export const CUE_RATE = 24_000
/** After this long a sound would no longer be about what you just said. */
export const CUE_WANTED_MS = 1500

const NOTE_MS = 90
const GAP_MS = 30
/** Ramped in and out, or each note starts and ends with a click. */
const RAMP_MS = 12
const VOLUME = 0.22

const NOTES: Record<Cue, [number, number]> = { sent: [660, 990], again: [440, 294] }

function samples(ms: number) {
  return Math.round((CUE_RATE * ms) / 1000)
}

function render(notes: [number, number]): Int16Array {
  const note = samples(NOTE_MS)
  const ramp = samples(RAMP_MS)
  const pcm = new Int16Array(note * 2 + samples(GAP_MS))
  notes.forEach((hz, n) => {
    const from = n * (note + samples(GAP_MS))
    for (let i = 0; i < note; i++) {
      const edge = Math.min(1, i / ramp, (note - 1 - i) / ramp)
      pcm[from + i] = Math.round(Math.sin((2 * Math.PI * hz * i) / CUE_RATE) * edge * VOLUME * 32767)
    }
  })
  return pcm
}

const rendered: Partial<Record<Cue, Int16Array>> = {}
let played = 0

export function cueLine(cue: Cue): SpokenLine {
  const asked = Date.now()
  return {
    id: `cue-${++played}`,
    text: '',
    pcm: (rendered[cue] ??= render(NOTES[cue])),
    sampleRate: CUE_RATE,
    // Never over either of you: it waits for a pause, and is dropped if none comes soon.
    when: 'soon',
    stillWanted: () => Date.now() - asked < CUE_WANTED_MS,
  }
}
