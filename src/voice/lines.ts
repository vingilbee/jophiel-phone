import { jsClock, type Clock, type TimerHandle } from './clock'

/**
 * Lines she wrote ahead of time, said at their moment (live guidance: "left here"). Not a reply and
 * not a nudge: a line plays on its own native track (modules/jophiel-audio `playLine`), over
 * whatever is going on in the call, and never opens, closes or cancels an utterance.
 *
 *  - 'soon' (a heads-up) waits while either of you is talking, then plays only if it's still wanted.
 *    Talk over it and it stops, like any reply of hers.
 *  - 'now' (the turn itself) cuts in: what you're saying keeps being recorded, and her own reply is
 *    held (natively) and goes on from the same word after it.
 *
 * A line can come in a second wording for cutting in; which one plays is settled the moment it starts.
 * Each line plays at most once. Pure apart from the injected native half and clock, so the rules can
 * be tested without a phone.
 */

export interface SpokenLine {
  id: string
  text: string
  /** The whole line, fetched ahead: once it's due nothing is waited for. */
  pcm: Int16Array
  sampleRate: number
  when: 'soon' | 'now'
  /** Her wording for when one of you is talking as it starts; without it the plain one plays. */
  cutIn?: { text: string; pcm: Int16Array; sampleRate: number }
  /** Asked right before it plays: false = its moment has passed (the step changed). */
  stillWanted?: () => boolean
  /** It starts playing now. */
  onStart?: () => void
  /** What became of it. Called exactly once. */
  onOutcome?: (outcome: LineOutcome) => void
}

/** What's going on in the call: who has the floor, or 'closed' when nothing may be said aloud. */
export type Floor = 'closed' | 'user' | 'her' | 'open'

export interface LineOutcome {
  id: string
  /** 'cut': it started but wasn't heard to the end. 'dropped': it never played. */
  status: 'played' | 'cut' | 'dropped'
  /** Which wording played. */
  version: 'plain' | 'cut_in'
  /** How much of that wording was heard, as `heardTextEnd` counts it for a reply. */
  heardChars: number
  /** Who was talking when it cut in. */
  cutInOn: 'user' | 'her' | null
}

/** The native half; injected so the logic can be tested without a phone. */
export interface LineNative {
  /** Returns the line's token, or -1 if it can't play. */
  playLine: (pcm: Uint8Array, sampleRate: number, gapMs: number) => number
  /** Cuts the line off; returns the frames of it that played. */
  stopLine: () => number
  lineLevel: () => number
  onLineEnded: (listener: (event: { token: number; playedFrames: number }) => void) => { remove: () => void }
  clock?: Clock
}

interface LineEvents {
  floor: () => Floor
  /** A line started or ended: the mic hears her now, or no longer. */
  onPlaying?: (playing: boolean) => void
}

export interface LinePlayer {
  /** Its moment has come. False if this id was already given (each line plays at most once). */
  say: (line: SpokenLine) => boolean
  /** Take back a line that's still waiting. */
  drop: (id: string) => void
  /** Cut off the line playing now, if any. */
  cut: () => void
  /** Drop what's waiting and cut what's playing (the call ended). */
  clear: () => void
  close: () => void
  readonly playing: 'soon' | 'now' | null
  /** RMS of the line coming out of the speakers right now (0 when none). */
  readonly level: number
}

/** The breath between a line and the rest of the sentence it cut into. */
export const RESUME_GAP_MS = 250
/** How often a waiting heads-up looks whether it can go. */
export const WAIT_POLL_MS = 200
/** Ids remembered as given, so a line reported twice still plays once. */
const IDS_KEPT = 200

export function createLinePlayer(native: LineNative, events: LineEvents): LinePlayer {
  const clock = native.clock ?? jsClock()
  let waiting: SpokenLine[] = []
  let current: {
    line: SpokenLine
    token: number
    cutInOn: 'user' | 'her' | null
    version: 'plain' | 'cut_in'
    said: { text: string; pcm: Int16Array }
  } | null = null
  let given: string[] = []
  let poll: TimerHandle | null = null
  let closed = false

  const dropped = (line: SpokenLine) =>
    line.onOutcome?.({ id: line.id, status: 'dropped', version: 'plain', heardChars: 0, cutInOn: null })

  /** The line playing is over; `playedFrames` of it were heard. */
  const settle = (playedFrames: number) => {
    const ended = current
    if (!ended) return
    current = null
    const { line, cutInOn, version, said } = ended
    // No word timings from the voice engine: assume the text is spread evenly over the audio.
    const whole = playedFrames >= said.pcm.length
    const heardChars = whole
      ? said.text.length
      : Math.floor((Math.max(0, playedFrames) / said.pcm.length) * said.text.length)
    events.onPlaying?.(false)
    line.onOutcome?.({ id: line.id, status: whole ? 'played' : 'cut', version, heardChars, cutInOn })
  }

  const cut = () => {
    if (current) settle(native.stopLine())
  }

  const start = (line: SpokenLine, floor: Floor) => {
    const cutInOn = floor === 'user' || floor === 'her' ? floor : null
    const cutIn = cutInOn && line.cutIn?.pcm.length ? line.cutIn : null
    const said = cutIn ?? line
    const bytes = new Uint8Array(said.pcm.buffer, said.pcm.byteOffset, said.pcm.byteLength)
    const token = native.playLine(bytes, said.sampleRate, RESUME_GAP_MS)
    if (token < 0) {
      dropped(line)
      return
    }
    current = { line, token, cutInOn, version: cutIn ? 'cut_in' : 'plain', said }
    events.onPlaying?.(true)
    line.onStart?.()
  }

  const pump = () => {
    if (poll !== null) clock.clearTimeout(poll)
    poll = null
    if (closed) return
    const floor = events.floor()
    // What can't be said any more goes first, whatever is playing.
    const stale = waiting.filter((line) => floor === 'closed' || line.stillWanted?.() === false)
    waiting = waiting.filter((line) => !stale.includes(line))
    stale.forEach(dropped)

    const now = waiting.find((line) => line.when === 'now')
    // The turn itself doesn't wait behind a heads-up.
    if (now && current?.line.when === 'soon') cut()
    if (!current) {
      const next = now ?? (floor === 'open' ? waiting[0] : undefined)
      if (next) {
        waiting = waiting.filter((line) => line !== next)
        start(next, floor)
      }
    }
    if (waiting.length > 0 && poll === null) poll = clock.setTimeout(pump, WAIT_POLL_MS)
  }

  const ended = native.onLineEnded(({ token, playedFrames }) => {
    // A line already cut off or replaced reports nothing new.
    if (current?.token !== token) return
    settle(playedFrames)
    pump()
  })

  const player: LinePlayer = {
    say(line) {
      if (closed || line.pcm.length === 0 || given.includes(line.id)) return false
      given = [...given, line.id].slice(-IDS_KEPT)
      waiting.push(line)
      pump()
      return true
    },

    drop(id) {
      const line = waiting.find((waitingLine) => waitingLine.id === id)
      if (!line) return
      waiting = waiting.filter((waitingLine) => waitingLine !== line)
      dropped(line)
    },

    cut() {
      cut()
      pump()
    },

    clear() {
      const left = waiting
      waiting = []
      if (poll !== null) clock.clearTimeout(poll)
      poll = null
      left.forEach(dropped)
      cut()
    },

    close() {
      player.clear()
      closed = true
      ended.remove()
    },

    get playing() {
      return current?.line.when ?? null
    },

    get level() {
      return current ? native.lineLevel() : 0
    },
  }
  return player
}
