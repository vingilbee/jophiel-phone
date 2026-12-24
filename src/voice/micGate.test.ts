import { describe, expect, test } from 'bun:test'
import { createMicGate } from './micGate'
import { createPcmRingBuffer } from './pcmRingBuffer'
import { createVad, listeningStart } from './vad'

const RATE = 16_000
const FRAME = 320

/** The mic path of a call while listening, as useVoiceSession wires it: ring, gate, VAD, pre-roll. */
function listening() {
  const ring = createPcmRingBuffer(RATE * 3)
  const gate = createMicGate()
  const sent: number[] = []
  let talking = false
  let next = 0
  let quietFrom = 0
  const send = (pcm: Int16Array) => sent.push(...pcm)
  const vad = createVad(RATE, (event, ms) => {
    if (event !== 'speech-start') return
    talking = true
    const from = gate.open()
    if (from === null) return
    send(ring.snapshotFrom(listeningStart(
      { endPosition: ring.endSamplePosition, speechMs: ms, sampleRate: RATE }, { leadMs: 1500, paddingMs: 150 }, quietFrom, from,
    )))
  })
  /** Frames numbered by when they were captured, so what was sent can be checked for order and gaps. */
  const frames = (count: number, speech: number, linePlaying = false) => {
    for (let i = 0; i < count; i++) {
      const pcm = new Int16Array(FRAME).fill(next++)
      ring.push(pcm)
      if (linePlaying) quietFrom = ring.endSamplePosition
      const passes = gate.passes(ring.endSamplePosition - FRAME, talking)
      vad.push(0.01, FRAME, speech)
      if (passes) send(pcm)
    }
  }
  /** The frames sent, in order; the first one may be a part of a frame. */
  const sentFrames = () => sent.filter((value, i) => i === 0 || value !== sent[i - 1])
  return { frames, sentFrames, sent, gate }
}

const range = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => from + i)

describe('the open mic', () => {
  test('nobody talks: nothing is sent, however long it waits', () => {
    const { frames, sent, gate } = listening()
    frames(3000, 0.1)
    expect(sent).toEqual([])
    expect(gate.holding).toBe(true)
  })

  test('you talk after a long wait: sent from just before your first word, whole and in order', () => {
    const { frames, sentFrames, sent } = listening()
    frames(3000, 0)
    frames(60, 0.9)
    const first = sentFrames()[0] as number
    // Speech was taken to begin at frame 3000; what's sent reaches 1.5 s (75 frames) further back.
    expect(first).toBe(2925)
    expect(sentFrames()).toEqual(range(first, 3060))
    expect(sent.length).toBe(60 * FRAME + 1.5 * RATE)
  })

  test('you talk at once: nothing before the first frame, and none twice', () => {
    const { frames, sentFrames } = listening()
    frames(44, 0.9)
    expect(sentFrames()).toEqual(range(0, 44))
  })

  test('just after a line of hers: her voice is not sent, your first word is', () => {
    for (const during of [true, false]) {
      const { frames, sentFrames } = listening()
      frames(100, 0)
      frames(50, 0, true)
      frames(during ? 0 : 20, 0)
      frames(30, 0.9, during)
      const first = sentFrames()[0] as number
      // Over the line: only the usual 150 ms before you began. After it: back to its end.
      expect(first).toBe(during ? 142 : 150)
    }
  })

  test('pauses inside what you say are sent too', () => {
    const { frames, sentFrames } = listening()
    frames(100, 0)
    frames(20, 0.9)
    frames(30, 0)
    frames(20, 0.9)
    expect(sentFrames()).toEqual(range(sentFrames()[0] as number, 170))
  })

  test('a halting first word (short sounds with gaps) is there from its first sound', () => {
    const { frames, sentFrames } = listening()
    frames(100, 0)
    // 20 ms of sound, 100 ms of gap: confirmed only after the eighth sound, most of a second later.
    for (let i = 0; i < 10; i++) {
      frames(1, 0.9)
      frames(5, 0.1)
    }
    expect(sentFrames()[0]).toBeLessThanOrEqual(100)
    expect(sentFrames()).toEqual(range(sentFrames()[0] as number, 160))
  })
})
