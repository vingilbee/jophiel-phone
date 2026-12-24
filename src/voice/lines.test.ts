import { describe, expect, test } from 'bun:test'
import type { Clock, TimerHandle } from './clock'
import { createLinePlayer, type Floor, type LineNative, type LineOutcome, type SpokenLine } from './lines'

const RATE = 24_000

function setup(startFloor: Floor = 'open') {
  const state = {
    floor: startFloor, token: 0, played: 0, refuse: false, started: [] as number[], stops: 0,
    ended: [] as Array<(event: { token: number; playedFrames: number }) => void>,
    outcomes: [] as LineOutcome[], playing: [] as boolean[],
    timers: new Map<number, () => void>(), timerId: 0,
  }
  const clock: Clock = {
    setTimeout(callback) {
      state.timers.set(++state.timerId, callback)
      return state.timerId as TimerHandle
    },
    clearTimeout(handle) {
      if (handle != null) state.timers.delete(handle)
    },
  }
  const native: LineNative = {
    playLine(pcm) {
      if (state.refuse) return -1
      state.started.push(pcm.byteLength / 2)
      return ++state.token
    },
    stopLine: () => { state.stops++; return state.played },
    lineLevel: () => 0.2,
    onLineEnded(listener) {
      state.ended.push(listener)
      return { remove: () => { state.ended = state.ended.filter((l) => l !== listener) } }
    },
    clock,
  }
  const lines = createLinePlayer(native, {
    floor: () => state.floor,
    onPlaying: (playing) => state.playing.push(playing),
  })
  const finish = (token = state.token, playedFrames = RATE) => state.ended.forEach((l) => l({ token, playedFrames }))
  const tick = () => {
    const due = [...state.timers.values()]
    state.timers.clear()
    due.forEach((callback) => callback())
  }
  const line = (id: string, when: 'soon' | 'now', extra: Partial<SpokenLine> = {}): SpokenLine => ({
    id, text: 'left here!', pcm: new Int16Array(RATE), sampleRate: RATE, when,
    onOutcome: (outcome) => state.outcomes.push(outcome), ...extra,
  })
  return { lines, state, finish, tick, line }
}

describe('lines said at their moment', () => {
  test('a line plays once, however often it is given', () => {
    const { line, lines, state, finish } = setup()
    expect(lines.say(line('a', 'now'))).toBe(true)
    expect(lines.say(line('a', 'now'))).toBe(false)
    finish()
    expect(lines.say(line('a', 'now'))).toBe(false)
    expect(state.started).toHaveLength(1)
    expect(state.playing).toEqual([true, false])
    expect(state.outcomes).toEqual([{ id: 'a', status: 'played', version: 'plain', heardChars: 10, cutInOn: null }])
  })

  test.each(['user', 'her'] as const)('a "now" line cuts in on %s, and says so', (floor) => {
    const { line, lines, state, finish } = setup(floor)
    lines.say(line('a', 'now'))
    expect(lines.playing).toBe('now')
    finish()
    expect(state.outcomes[0]?.cutInOn).toBe(floor)
  })

  test('the wording for cutting in plays only when it cuts in, and what was heard is of that wording', () => {
    const cutIn = { text: 'sorry, left!', pcm: new Int16Array(RATE / 2), sampleRate: RATE }
    const { line, lines, state, finish } = setup('user')
    lines.say(line('a', 'now', { cutIn }))
    expect(state.started).toEqual([RATE / 2])
    finish(1, RATE / 2)
    expect(state.outcomes[0]).toEqual({ id: 'a', status: 'played', version: 'cut_in', heardChars: 12, cutInOn: 'user' })
    state.floor = 'open'
    lines.say(line('b', 'now', { cutIn }))
    expect(state.started[1]).toBe(RATE)
    finish()
    expect(state.outcomes[1]?.version).toBe('plain')
  })

  test('a heads-up waits while either talks, then plays', () => {
    const { line, lines, state, tick } = setup('user')
    lines.say(line('a', 'soon'))
    tick()
    state.floor = 'her'
    tick()
    expect(state.started).toHaveLength(0)
    state.floor = 'open'
    tick()
    expect(lines.playing).toBe('soon')
    expect(state.timers.size).toBe(0)
  })

  test('a heads-up whose step passed while it waited never plays', () => {
    const { line, lines, state, tick } = setup('her')
    let step = 1
    lines.say(line('a', 'soon', { stillWanted: () => step === 1 }))
    step = 2
    state.floor = 'open'
    tick()
    expect(state.started).toHaveLength(0)
    expect(state.outcomes).toEqual([{ id: 'a', status: 'dropped', version: 'plain', heardChars: 0, cutInOn: null }])
  })

  test('a "now" line no longer wanted never plays either', () => {
    const { line, lines, state } = setup()
    lines.say(line('a', 'now', { stillWanted: () => false }))
    expect(state.started).toHaveLength(0)
    expect(state.outcomes[0]?.status).toBe('dropped')
  })

  test('the turn itself replaces a heads-up still playing; the late end of the old one is ignored', () => {
    const { line, lines, state, finish } = setup()
    lines.say(line('a', 'soon'))
    state.played = RATE / 2
    lines.say(line('b', 'now'))
    expect(state.outcomes).toEqual([{ id: 'a', status: 'cut', version: 'plain', heardChars: 5, cutInOn: null }])
    expect(lines.playing).toBe('now')
    finish(1)
    expect(lines.playing).toBe('now')
  })

  test('two "now" lines play one after the other', () => {
    const { line, lines, state, finish } = setup()
    lines.say(line('a', 'now'))
    lines.say(line('b', 'now'))
    expect(state.started).toHaveLength(1)
    finish()
    expect(state.started).toHaveLength(2)
    finish()
    expect(state.outcomes.map((o) => [o.id, o.status])).toEqual([['a', 'played'], ['b', 'played']])
  })

  test('cut off part way: only what was heard counts', () => {
    const { line, lines, state } = setup()
    lines.say(line('a', 'now'))
    state.played = RATE / 5
    lines.cut()
    expect(state.outcomes).toEqual([{ id: 'a', status: 'cut', version: 'plain', heardChars: 2, cutInOn: null }])
    expect(lines.level).toBe(0)
  })

  test('with no call nothing is said, and nothing is kept for later', () => {
    const { line, lines, state, tick } = setup('closed')
    lines.say(line('a', 'now'))
    lines.say(line('b', 'soon'))
    state.floor = 'open'
    tick()
    expect(state.started).toHaveLength(0)
    expect(state.outcomes.map((o) => o.status)).toEqual(['dropped', 'dropped'])
  })

  test('a line the phone refuses to play is not reported as said', () => {
    const { line, lines, state } = setup()
    state.refuse = true
    lines.say(line('a', 'now'))
    expect(lines.playing).toBeNull()
    expect(state.outcomes[0]?.status).toBe('dropped')
  })

  test('taking a waiting line back, and closing', () => {
    const { line, lines, state } = setup('user')
    lines.say(line('a', 'soon'))
    lines.drop('a')
    lines.say(line('b', 'soon'))
    lines.close()
    expect(state.outcomes.map((o) => [o.id, o.status])).toEqual([['a', 'dropped'], ['b', 'dropped']])
    expect(state.timers.size).toBe(0)
    expect(state.ended).toHaveLength(0)
    expect(lines.say(line('c', 'now'))).toBe(false)
  })
})
