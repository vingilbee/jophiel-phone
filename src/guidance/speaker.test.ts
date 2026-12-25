import { describe, expect, test } from 'bun:test'
import type { Clock, TimerHandle } from '@/voice/clock'
import type { SpokenLine } from '@/voice/lines'
import { createSpeaker, type Clip, type Wording } from './speaker'

const PCM: Clip = { pcm: new Int16Array(10), sampleRate: 24_000 }

function setup(options: { fetch?: (id: string, version: Wording) => Promise<Clip | null>; claim?: boolean; call?: boolean; takes?: boolean } = {}) {
  const calls: unknown[][] = []
  const fetched: string[] = []
  const said: SpokenLine[] = []
  const timers: (() => void)[] = []
  const clock: Clock = {
    setTimeout: (callback) => timers.push(callback) as TimerHandle,
    clearTimeout: () => {},
  }
  const speaker = createSpeaker(
    {
      claim: () => options.claim ?? true,
      wanted: () => true,
      started: (id) => calls.push(['started', id]),
      unsaid: (id) => calls.push(['unsaid', id]),
      said: (...args) => calls.push(['said', ...args]),
    },
    (id, version) => {
      fetched.push(`${id}:${version}`)
      return options.fetch ? options.fetch(id, version) : Promise.resolve(PCM)
    },
    clock,
  )
  if (options.call !== false) {
    speaker.setSay((line) => {
      if (options.takes === false) return false
      said.push(line)
      return true
    })
  }
  return { speaker, calls, fetched, said, timers }
}

const line = (id: string, extra: object = {}) => ({
  id, step: 1, step_text: 'Turn left', source: 'her', when: 'now', distance_m: 15, text: 'left here',
  cut_in_text: 'sorry, left here', audio: ['plain', 'cut_in'], sample_rate: 24_000, ...extra,
})

const flush = () => new Promise((resolve) => setTimeout(resolve, 0))

describe('saying the lines that are due', () => {
  test('audio is fetched ahead, once, and the due line is said in both wordings', async () => {
    const { speaker, fetched, said, calls } = setup()
    speaker.prepare(JSON.stringify([line('a')]))
    speaker.prepare(JSON.stringify([line('a')]))
    await speaker.due(JSON.stringify(line('a')))
    expect(fetched).toEqual(['a:plain', 'a:cut_in'])
    expect(said[0]).toMatchObject({ id: 'a', when: 'now', text: 'left here', cutIn: { text: 'sorry, left here' } })
    said[0]?.onStart?.()
    said[0]?.onOutcome?.({ id: 'a', status: 'cut', version: 'cut_in', heardChars: 5, cutInOn: 'user' })
    expect(calls).toEqual([['started', 'a'], ['said', 'a', 'cut', 'cut_in', 5, 'user']])
  })

  test('taken back by native (too late): not said', async () => {
    const { speaker, said, calls } = setup({ claim: false })
    await speaker.due(JSON.stringify(line('a')))
    expect(said).toEqual([])
    expect(calls).toEqual([])
  })

  test.each([
    ['no call any more', { call: false }],
    ['the call won’t take it', { takes: false }],
    ['no audio', { fetch: () => Promise.resolve(null) }],
    ['no connection', { fetch: () => Promise.reject(new Error('offline')) }],
  ])('%s: handed back to be shown', async (_, options) => {
    const { speaker, calls } = setup(options)
    await speaker.due(JSON.stringify(line('a')))
    expect(calls).toEqual([['unsaid', 'a']])
  })

  test('a line dropped while it waited is handed back, never reported as said', async () => {
    const { speaker, said, calls } = setup()
    await speaker.due(JSON.stringify(line('a', { when: 'soon' })))
    said[0]?.onOutcome?.({ id: 'a', status: 'dropped', version: 'plain', heardChars: 0, cutInOn: null })
    expect(calls).toEqual([['unsaid', 'a']])
  })

  test('audio still on its way at the limit: shown', async () => {
    const { speaker, calls, timers } = setup({ fetch: () => new Promise(() => {}) })
    const due = speaker.due(JSON.stringify(line('a')))
    await flush()
    timers.forEach((fire) => fire())
    await due
    expect(calls).toEqual([['unsaid', 'a']])
  })

  test('only the cutting-in wording is late: the plain one is said', async () => {
    const { speaker, said, timers } = setup({
      fetch: (_, version) => (version === 'plain' ? Promise.resolve(PCM) : new Promise(() => {})),
    })
    const due = speaker.due(JSON.stringify(line('a')))
    await flush()
    timers.forEach((fire) => fire())
    await due
    expect(said[0]?.pcm).toBe(PCM.pcm)
    expect(said[0]?.cutIn).toBeUndefined()
  })

  test('the audio comes after a few seconds: still said, with its cutting-in wording if that is there', async () => {
    let arrive: (clip: Clip) => void = () => {}
    const { speaker, said, calls } = setup({
      fetch: (_, version) => (version === 'plain' ? new Promise((resolve) => (arrive = resolve)) : Promise.resolve(PCM)),
    })
    const due = speaker.due(JSON.stringify(line('a')))
    await flush()
    expect(said).toEqual([])
    arrive(PCM)
    await due
    expect(said[0]).toMatchObject({ id: 'a', cutIn: { text: 'sorry, left here' } })
    expect(calls).toEqual([])
  })

  test('a failed download is tried again at the next look', async () => {
    let online = false
    const { speaker, fetched, said } = setup({ fetch: () => (online ? Promise.resolve(PCM) : Promise.reject(new Error('offline'))) })
    speaker.prepare(JSON.stringify([line('a', { audio: ['plain'] })]))
    await flush()
    online = true
    speaker.prepare(JSON.stringify([line('a', { audio: ['plain'] })]))
    await speaker.due(JSON.stringify(line('a', { audio: ['plain'] })))
    expect(fetched).toEqual(['a:plain', 'a:plain'])
    expect(said).toHaveLength(1)
  })

  test('nonsense from native says nothing', async () => {
    const { speaker, said } = setup()
    speaker.prepare('{')
    await speaker.due('null')
    await speaker.due(JSON.stringify({ id: 'a' }))
    expect(said).toEqual([])
  })
})
