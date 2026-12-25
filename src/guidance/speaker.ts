import type { Clock } from '@/voice/clock'
import type { LineOutcome, SpokenLine } from '@/voice/lines'

/**
 * Live guidance during a call: the lines the native follower says are due (modules/jophiel-notifications
 * Guidance.kt decides when), said over the call. Their audio is fetched ahead, so a due line waits for
 * nothing. Whatever can't be said goes back to native, which shows it if it's still for now. Pure
 * apart from what's injected.
 */

export type Wording = 'plain' | 'cut_in'

/** What saying a line needs of `GuidanceLine` in ../app/backend/app/schemas/phone.py. */
export interface GuidanceLine {
  id: string
  when: 'soon' | 'now'
  text: string
  cutInText: string | null
  audio: Wording[]
}

export interface Clip {
  pcm: Int16Array
  sampleRate: number
}

export interface SpeakerNative {
  claim: (id: string) => boolean
  wanted: (id: string) => boolean
  started: (id: string) => void
  unsaid: (id: string) => void
  said: (id: string, status: 'played' | 'cut', version: Wording, heardChars: number, cutInOn: 'user' | 'her' | null) => void
}

export type Say = (line: SpokenLine) => boolean

/**
 * A due line whose audio is still being fetched waits this long, then it's shown instead. Outside, a whole route's
 * clips took more than 3 s; whether the line is still for now is asked again right before it's said.
 */
export const AUDIO_WAIT_MS = 8_000
/** The cutting-in wording, once the plain one is there: said without it rather than later. */
export const CUT_IN_WAIT_MS = 1_000

function parseLine(raw: unknown): GuidanceLine | null {
  if (!raw || typeof raw !== 'object') return null
  const l = raw as Record<string, unknown>
  if (typeof l.id !== 'string' || typeof l.text !== 'string') return null
  if (l.when !== 'soon' && l.when !== 'now') return null
  const audio = Array.isArray(l.audio) ? l.audio.filter((v): v is Wording => v === 'plain' || v === 'cut_in') : []
  return { id: l.id, when: l.when, text: l.text, cutInText: typeof l.cut_in_text === 'string' ? l.cut_in_text : null, audio }
}

function parse(json: string): unknown {
  try {
    return JSON.parse(json)
  } catch {
    return null
  }
}

export function createSpeaker(native: SpeakerNative, fetchClip: (id: string, version: Wording) => Promise<Clip | null>, clock: Clock) {
  let say: Say | null = null
  const clips = new Map<string, Promise<Clip | null>>()

  const clip = (line: GuidanceLine, version: Wording): Promise<Clip | null> => {
    if (!line.audio.includes(version)) return Promise.resolve(null)
    const key = `${line.id}:${version}`
    const known = clips.get(key)
    if (known) return known
    const fetched = fetchClip(line.id, version)
      .catch(() => null)
      .then((got) => {
        // Not there this time: the next look tries again.
        if (!got && clips.get(key) === fetched) clips.delete(key)
        return got
      })
    clips.set(key, fetched)
    return fetched
  }

  const inTime = <T,>(work: Promise<T>, ms: number): Promise<T | null> =>
    new Promise((resolve) => {
      const timer = clock.setTimeout(() => resolve(null), ms)
      void work.then((got) => {
        clock.clearTimeout(timer)
        resolve(got)
      })
    })

  const settled = ({ id, status, version, heardChars, cutInOn }: LineOutcome) => {
    if (status === 'dropped') native.unsaid(id)
    else native.said(id, status, version, heardChars, cutInOn)
  }

  return {
    /** A call is on (how to say a line), or null. */
    setSay(next: Say | null) {
      say = next
      if (!next) clips.clear()
    },

    /** The lines still to say: their audio is fetched now, and what's no longer among them is let go. */
    prepare(json: string) {
      const raw = parse(json)
      if (!say || !Array.isArray(raw)) return
      const lines = raw.map(parseLine).filter((line): line is GuidanceLine => line !== null)
      const ids = new Set(lines.map((line) => line.id))
      for (const key of clips.keys()) if (!ids.has(key.slice(0, key.indexOf(':')))) clips.delete(key)
      for (const line of lines) for (const version of line.audio) void clip(line, version)
    },

    /** This line's moment has come. */
    async due(json: string) {
      const line = parseLine(parse(json))
      if (!line || !native.claim(line.id)) return
      const cuttingIn = clip(line, 'cut_in')
      const plain = await inTime(clip(line, 'plain'), AUDIO_WAIT_MS)
      const cutIn = plain && (await inTime(cuttingIn, CUT_IN_WAIT_MS))
      const given =
        plain !== null &&
        (say?.({
          id: line.id,
          text: line.text,
          pcm: plain.pcm,
          sampleRate: plain.sampleRate,
          when: line.when,
          cutIn: cutIn && line.cutInText ? { text: line.cutInText, ...cutIn } : undefined,
          stillWanted: () => native.wanted(line.id),
          onStart: () => native.started(line.id),
          onOutcome: settled,
        }) ??
          false)
      if (!given) native.unsaid(line.id)
    },
  }
}
