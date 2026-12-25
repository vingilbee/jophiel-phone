import { beforeEach, describe, expect, mock, test } from 'bun:test'
import * as React from 'react'
import type { ClientFrame, ServerFrame } from '@/chat/frames'
import { VoiceChannel } from '@/chat/voice'
import { cueLine } from './cues'
import { createLinePlayer } from './lines'

/**
 * The call itself (useVoiceSession) with the real voice channel, on a fake mic, player, clock and server.
 * React's hooks are replaced by the smallest thing that runs one component.
 */

(globalThis as { __DEV__?: boolean }).__DEV__ = false

// ---- a one-component React ----------------------------------------------------------------------
let cells: unknown[] = []
let at = 0
let effects: (() => void)[] = []
const cell = <T,>(make: () => T): { i: number; value: T } => {
  const i = at++
  if (!(i in cells)) cells[i] = make()
  return { i, value: cells[i] as T }
}
const same = (a?: unknown[], b?: unknown[]) => !!a && !!b && a.length === b.length && a.every((x, i) => Object.is(x, b[i]))
const hooks = {
  useState: (initial: unknown) => {
    const { i, value } = cell(() => (typeof initial === 'function' ? initial() : initial))
    return [value, (next: unknown) => (cells[i] = typeof next === 'function' ? next(cells[i]) : next)]
  },
  useRef: (initial: unknown) => cell(() => ({ current: initial })).value,
  useMemo: (make: () => unknown, deps?: unknown[]) => {
    const { i, value } = cell(() => ({ made: make(), deps }))
    if (!same(value.deps, deps)) cells[i] = { made: make(), deps }
    return (cells[i] as { made: unknown }).made
  },
  useCallback: (fn: unknown, deps?: unknown[]) => hooks.useMemo(() => fn, deps),
  useEffect: (run: () => void, deps?: unknown[]) => {
    const { i, value } = cell<{ deps?: unknown[] }>(() => ({}))
    if (same(value.deps, deps)) return
    cells[i] = { deps }
    effects.push(run)
  },
}
mock.module('react', () => ({ ...React, ...hooks, default: { ...React, ...hooks } }))
mock.module('react-native', () => ({ AppState: { currentState: 'active', addEventListener: () => ({ remove() {} }) } }))
mock.module('@react-native-async-storage/async-storage', () => ({
  default: { getItem: async () => null, setItem: async () => {} },
}))

// ---- fake clock, mic, player ----------------------------------------------------------------------
let now = 0
let timers: { at: number; run: () => void; id: number }[] = []
let ids = 0
const fakeSetTimeout = (run: () => void, ms = 0) => {
  timers.push({ at: now + ms, run, id: ++ids })
  return ids
}
const fakeClearTimeout = (id: unknown) => {
  timers = timers.filter((timer) => timer.id !== id)
}
mock.module('./timers', () => ({ setTimeout: fakeSetTimeout, clearTimeout: fakeClearTimeout }))
const settle = async () => {
  for (let i = 0; i < 12; i++) await Promise.resolve()
}
async function wait(ms: number) {
  now += ms
  for (const timer of timers.filter((t) => t.at <= now)) {
    timers = timers.filter((t) => t !== timer)
    timer.run()
    await settle()
  }
}

let micFrame: (frame: { pcm: Int16Array; rms: number; speech?: number }) => void = () => {}
let queued = 0
let paused = false
let drained: (() => void)[] = []
/** What's queued is heard to its end; paused, nothing is. */
const finishPlaying = async () => {
  if (paused) return
  queued = 0
  drained.splice(0).forEach((done) => done())
  await settle()
}
// The two sounds: what played, and the end of the one playing.
let cues: Int16Array[] = []
let cueToken = 0
let cueEnded: (event: { token: number; playedFrames: number }) => void = () => {}
const cueDone = () => cueEnded({ token: cueToken, playedFrames: 1e9 })
const none = () => ({ remove() {} })
mock.module('./audio', () => ({
  audioAvailable: true,
  createLines: (events: Parameters<typeof createLinePlayer>[1]) =>
    createLinePlayer(
      {
        playLine: (pcm) => (cues.push(new Int16Array(pcm.buffer, pcm.byteOffset, pcm.byteLength / 2)), ++cueToken),
        stopLine: () => 0,
        lineLevel: () => 0,
        onLineEnded: (listener) => ((cueEnded = listener), { remove() {} }),
        clock: { setTimeout: fakeSetTimeout, clearTimeout: fakeClearTimeout },
      },
      events,
    ),
  createPlayer: () => ({
    enqueue: (pcm: Int16Array) => ((queued += pcm.length), 0),
    stop: () => {
      queued = 0
      paused = false
      drained.splice(0).forEach((done) => done())
    },
    pause: () => (paused = true),
    resume: () => (paused = false),
    beginSegment() {},
    heardTextEnd: () => null,
    waitUntilDone: () => (queued ? new Promise<void>((done) => drained.push(done)) : Promise.resolve()),
    close() {},
    get playing() {
      return queued > 0
    },
    level: 0,
  }),
  currentInput: () => 'bluetooth',
  currentRoute: () => 'bluetooth',
  onAudioInterrupted: none,
  onCallEnded: none,
  onFocusRegained: none,
  onInputChanged: none,
  onRouteChanged: none,
  showCallEndedNotification() {},
  startCapture: async (onFrame: typeof micFrame) => {
    micFrame = onFrame
    return { stop() {}, setMuted() {}, resume: async () => true, sampleRate: 16000, active: true }
  },
}))

const { useVoiceSession } = await import('./useVoiceSession')
const { voiceEvents } = await import('./events')

const RATE = 16_000
const FRAME = 320

function call() {
  cells = []
  effects = []
  timers = []
  queued = 0
  paused = false
  drained = []
  cues = []
  const sent: ClientFrame[] = []
  const audio: number[] = []
  const channel = new VoiceChannel({
    send: (frame) => (sent.push(frame), true),
    sendBinary: (bytes) => (audio.push(...new Int16Array(bytes.slice().buffer)), true),
    ready: () => true,
    settleTurn() {},
    knowsMessage: () => false,
    conversationId: () => 'c1',
  })
  const render = () => {
    at = 0
    effects = []
    const session = useVoiceSession({
      conversationId: 'c1', connected: true, keepInBackground: true, micChoice: 'auto', socket: channel as never,
    })
    effects.splice(0).forEach((run) => run())
    return session
  }
  render()
  channel.events = voiceEvents(render)
  let captured = 0
  return {
    sent,
    audio,
    get session() {
      return render()
    },
    from: (frame: ServerFrame) => channel.handleFrame(frame),
    close: () => channel.handleClose(),
    sound: (samples = 2400) => channel.handleBinary(new Int16Array(samples).buffer),
    /** `ms` of mic audio; samples are numbered by frame, so what was sent can be placed in time. */
    mic: async (ms: number, speech: number, rms = speech > 0.5 ? 0.05 : 0.01) => {
      for (let i = 0; i < ms / 20; i++) micFrame({ pcm: new Int16Array(FRAME).fill(++captured), rms, speech })
      await settle()
    },
    of: <T extends ClientFrame['type']>(type: T) => sent.filter((f) => f.type === type) as Extract<ClientFrame, { type: T }>[],
  }
}

async function live() {
  const c = call()
  await c.session.enable()
  await settle()
  return c
}

/** She answers something typed, aloud. */
function typedReply(c: ReturnType<typeof call>, turn: string) {
  c.from({ type: 'audio_start', turn_id: turn, sample_rate: 24000 })
  c.sound()
}

beforeEach(() => {
  now = 0
})

describe('typing during a call', () => {
  test('the mic stays muted; the reply is spoken and the call goes back to idle', async () => {
    const c = await live()
    c.session.pauseForText()
    expect(c.session.muted).toBe(true)
    typedReply(c, 't1')
    expect(c.session.state).toBe('speaking')
    c.from({ type: 'audio_end', turn_id: 't1' })
    await finishPlaying()
    expect(c.session.state).toBe('idle')
    expect(c.session.muted).toBe(true)
  })

  test('unmuted before the reply came: it is still said, then the mic listens again', async () => {
    const c = await live()
    c.session.pauseForText()
    c.session.setMuted(false)
    expect(c.session.state).toBe('listening')
    typedReply(c, 't1')
    expect(c.session.state).toBe('speaking')
    c.from({ type: 'audio_end', turn_id: 't1' })
    await finishPlaying()
    expect(c.session.state).toBe('listening')
  })

  test('mid-sentence, a typed reply is not said over you', async () => {
    const c = await live()
    c.session.pauseForText()
    c.session.setMuted(false)
    await c.mic(400, 0.9)
    typedReply(c, 't1')
    expect(c.session.state).toBe('listening')
    expect(queued).toBe(0)
  })

  test('a second message while the first is being said: the first goes quiet for good, the second is said', async () => {
    const c = await live()
    c.session.pauseForText()
    typedReply(c, 't1')
    c.session.pauseForText()
    c.sound() // still on its way when you sent the second
    expect(c.session.state).toBe('idle')
    expect(queued).toBe(0)
    c.from({ type: 'stopped', turn_id: 't1', status: 'partial' })
    typedReply(c, 't2')
    expect(c.session.state).toBe('speaking')
    c.from({ type: 'audio_end', turn_id: 't2' })
    await finishPlaying()
    expect(c.session.state).toBe('idle')
  })

  test('a spoken reply the server cuts short does not leave the call on "speaking"', async () => {
    const c = await live()
    typedReply(c, 't1')
    c.from({ type: 'stopped', turn_id: 't1', status: 'partial' }) // no audio_end
    await finishPlaying()
    expect(c.session.state).toBe('listening')
  })
})

describe('what is sent while listening', () => {
  test('nothing until you talk; then from just before your first word', async () => {
    const c = await live()
    await c.mic(30_000, 0.05)
    expect(c.audio).toEqual([])
    await c.mic(1000, 0.9)
    // Your first word is frame 1501; the audio sent begins 1.5 s (75 frames) before it.
    expect(c.audio[0]).toBe(1426)
    await c.mic(800, 0.05)
    expect(c.session.state).toBe('thinking')
    const frames = [...new Set(c.audio)]
    expect(frames).toEqual(Array.from({ length: frames.length }, (_, i) => (frames[0] as number) + i))
    expect(c.audio.length / RATE).toBeLessThan(3.5)
  })

  test('the clip comes with what the mic measured, and no words shows for a moment', async () => {
    const c = await live()
    await c.mic(10_000, 0.05, 0.01)
    await c.mic(1000, 0.9, 0.05)
    await c.mic(800, 0.05, 0.01)
    const [end] = c.of('voice_end')
    expect(end?.mic).toMatchObject({
      device: 'bluetooth', route: 'bluetooth', choice: 'auto', detector: 'model', speech_ms: 1000, speech_level: 0.05,
      speech_prob: 0.9, noise_level: 0.01, peak_prob: 0.9,
    })
    expect(end?.mic?.listened_ms).toBeGreaterThan(11_000)
    c.from({ type: 'done', turn_id: end?.turn_id as string, no_words: true })
    await settle()
    expect(c.session.missed).toBe(true)
    expect(c.session.state).toBe('listening')
    await wait(4000)
    expect(c.session.missed).toBe(false)
  })

  test('a mic that never heard you reports its numbers when you give up and type', async () => {
    const c = await live()
    await c.mic(60_000, 0.2, 0.02)
    expect(c.of('voice_end')).toEqual([])
    c.session.pauseForText()
    expect(c.of('voice_cancel')[0]?.mic).toMatchObject({ listened_ms: 60_000, speech_ms: 0, peak_prob: 0.2, noise_level: 0.02 })
    c.session.setMuted(false)
    c.session.pauseForText()
    expect(c.of('voice_cancel')[1]?.mic).toBeUndefined()
  })

  test('talking over her still sends from your first word, with its numbers', async () => {
    const c = await live()
    typedReply(c, 't1')
    await c.mic(2000, 0.05)
    await c.mic(600, 0.9)
    expect(c.session.holding).toBe(true)
    expect(c.audio[0]).toBeLessThanOrEqual(101)
    await c.mic(500, 0.05)
    expect(c.of('voice_end')[0]?.mic?.speech_ms).toBeGreaterThanOrEqual(580)
  })
})

describe('the sounds that say whether it reached her', () => {
  const sentSound = cueLine('sent').pcm
  const againSound = cueLine('again').pcm

  /** You said something and stopped; the turn it became. */
  async function said() {
    const c = await live()
    await c.mic(1000, 0.9)
    await c.mic(800, 0.05)
    return { c, turn: c.of('voice_end')[0]?.turn_id as string }
  }
  const ack = (turn: string) => ({ type: 'ack', turn_id: turn, user_message_id: 'm1', conversation_id: 'c1' }) as ServerFrame

  test('up once it is saved, not when it is only recorded; once per message', async () => {
    const { c, turn } = await said()
    expect(cues).toEqual([])
    c.from(ack(turn))
    c.from(ack(turn))
    expect(cues).toEqual([sentSound])
    cueDone()
    // Her reply follows as always, and its end adds no sound.
    c.from({ type: 'token', turn_id: turn, content: 'Hi' })
    c.from({ type: 'audio_start', turn_id: turn, sample_rate: 24000 })
    c.sound()
    c.from({ type: 'audio_end', turn_id: turn })
    c.from({ type: 'done', turn_id: turn })
    await finishPlaying()
    expect(c.session.state).toBe('listening')
    expect(cues).toHaveLength(1)
  })

  test('down when no words were understood, and the mic listens again', async () => {
    const { c, turn } = await said()
    c.from({ type: 'done', turn_id: turn, no_words: true })
    await settle()
    expect(cues).toEqual([againSound])
    expect(c.session.state).toBe('listening')
  })

  test('down when it could not be transcribed', async () => {
    const { c } = await said()
    c.from({ type: 'error', detail: "Couldn't transcribe that." } as ServerFrame)
    await settle()
    expect(cues).toEqual([againSound])
  })

  test('the connection drops: down only if what you said was not saved', async () => {
    const { c } = await said()
    c.close()
    expect(cues).toEqual([againSound])

    const saved = await said()
    saved.c.from(ack(saved.turn))
    cueDone()
    saved.c.close()
    expect(cues).toEqual([sentSound])
  })

  test('a typed message makes no sound', async () => {
    const c = await live()
    c.session.pauseForText()
    c.from(ack('typed'))
    expect(cues).toEqual([])
  })
})

describe('a sound that turns out to be nothing', () => {
  /** You asked something and she's thinking; her reply is on its way. */
  async function asked() {
    const c = await live()
    await c.mic(1000, 0.9)
    await c.mic(800, 0.05)
    const turn = c.of('voice_end')[0]?.turn_id as string
    c.from({ type: 'ack', turn_id: turn, user_message_id: 'm1', conversation_id: 'c1' } as ServerFrame)
    cueDone()
    expect(c.session.state).toBe('thinking')
    return { c, turn }
  }
  async function noise(c: ReturnType<typeof call>) {
    await c.mic(600, 0.9)
    expect(c.session.holding).toBe(true)
    await c.mic(1500, 0.05)
  }
  const nothing = async (c: ReturnType<typeof call>) => {
    const held = c.of('voice_end').at(-1)?.turn_id as string
    c.from({ type: 'barge_resolved', turn_id: held, action: 'resume' })
    await settle()
  }
  const reply = (c: ReturnType<typeof call>, turn: string) => {
    c.from({ type: 'audio_start', turn_id: turn, sample_rate: 24000 })
    c.sound()
  }
  async function heard(c: ReturnType<typeof call>, turn: string) {
    c.from({ type: 'audio_end', turn_id: turn })
    c.from({ type: 'done', turn_id: turn })
    await finishPlaying()
    expect(queued).toBe(0)
    expect(c.session.state).toBe('listening')
  }

  test('while she is thinking: the reply that comes is heard', async () => {
    const { c, turn } = await asked()
    await noise(c)
    await nothing(c)
    expect(c.session.state).toBe('thinking')
    reply(c, turn)
    await heard(c, turn)
  })

  test('her reply begins while the sound is being looked at: it goes on after it', async () => {
    const { c, turn } = await asked()
    await noise(c)
    reply(c, turn)
    expect(paused).toBe(true)
    await nothing(c)
    await heard(c, turn)
  })

  test('and nothing was said on that turn: her next words are heard', async () => {
    const { c, turn } = await asked()
    await noise(c)
    c.from({ type: 'done', turn_id: turn })
    await nothing(c)
    expect(c.session.state).toBe('listening')
    reply(c, 'later')
    await heard(c, 'later')
  })

  test('muted while it is being looked at: her reply is heard all the same', async () => {
    const { c, turn } = await asked()
    await c.mic(600, 0.9)
    expect(c.session.holding).toBe(true)
    c.session.setMuted(true)
    reply(c, turn)
    c.from({ type: 'audio_end', turn_id: turn })
    c.from({ type: 'done', turn_id: turn })
    await finishPlaying()
    expect(queued).toBe(0)
  })
})
