import { describe, expect, test } from 'bun:test'
import { createMicGate } from './micGate'
import { createPcmRingBuffer } from './pcmRingBuffer'
import { createVad, speechOnsetPosition } from './vad'

const RATE = 16_000
const FRAME = 320

/** The mic path of a call while listening, as useVoiceSession wires it: ring, gate, VAD, pre-roll. */
function listening() {
  const ring = createPcmRingBuffer(RATE * 0.8)
  const gate = createMicGate()
  const sent: number[] = []
  let talking = false
  let next = 0
  const send = (pcm: Int16Array) => sent.push(...pcm)
  const vad = createVad(RATE, (event, ms) => {
    if (event !== 'speech-start') return
    talking = true
    const from = gate.open()
    if (from === null) return
    send(ring.snapshotFrom(Math.max(speechOnsetPosition(ring.endSamplePosition, ms, RATE, 150), from)))
  })
  /** Frames numbered by when they were captured, so what was sent can be checked for order and gaps. */
  const frames = (count: number, speech: number, linePlaying: boolean) => {
    for (let i = 0; i < count; i++) {
      const pcm = new Int16Array(FRAME).fill(next++)
      ring.push(pcm)
      const passes = gate.passes(ring.endSamplePosition - FRAME, linePlaying, talking)
      vad.push(0.01, FRAME, speech)
      if (passes) send(pcm)
    }
  }
  const sentFrames = () => sent.filter((_, i) => i % FRAME === 0)
  return { frames, sentFrames, gate }
}

const range = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => from + i)

describe('the open mic while a line of hers plays', () => {
  test('you were talking: every frame still goes out, once, in order', () => {
    const { frames, sentFrames } = listening()
    frames(20, 0.9, false)
    frames(50, 0.9, true)
    frames(20, 0.9, false)
    expect(sentFrames()).toEqual(range(0, 90))
  })

  test('nobody was talking: her own line is never sent', () => {
    const { frames, sentFrames, gate } = listening()
    frames(10, 0, false)
    frames(50, 0.1, true)
    frames(30, 0, false)
    expect(sentFrames()).toEqual(range(0, 10))
    expect(gate.holding).toBe(true)
  })

  test('you answer during or after the line: sent from just before your first word', () => {
    for (const during of [true, false]) {
      const { frames, sentFrames } = listening()
      frames(10, 0, false)
      frames(50, 0, true)
      frames(30, 0.9, during)
      const after = sentFrames().slice(10)
      // Speech began at frame 60; the pre-roll reaches 150 ms further back.
      expect(after[0]).toBeGreaterThanOrEqual(51)
      expect(after[0]).toBeLessThanOrEqual(60)
      expect(after).toEqual(range(after[0] as number, 90))
    }
  })

  test('your first word began just before the line: nothing is sent twice', () => {
    const { frames, sentFrames } = listening()
    frames(10, 0, false)
    frames(4, 0.9, false)
    frames(30, 0.9, true)
    expect(sentFrames()).toEqual(range(0, 44))
  })
})
