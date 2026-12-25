import { baseUrl } from '@/api/client'
import { getToken } from '@/auth/token'
import { linesAvailable } from '@/voice/audio'
import { clearTimeout, setTimeout } from '@/voice/timers'
import JophielNotifications from '../../modules/jophiel-notifications'
import { createSpeaker, type Clip, type Say, type Wording } from './speaker'

/**
 * Live guidance on the phone, JS's part: telling the native follower when to read the trip again,
 * and saying the lines it calls due while a call is on (./speaker). With no call, or with JS not
 * running, native shows them by itself.
 */

/** This build can follow a trip and say its lines (`says_lines`): without it she can't start guiding. */
export const guidanceAvailable = linesAvailable && typeof JophielNotifications?.refreshGuidance === 'function'

/** It can also time them by its own place on the route (`follows_routes`): without it her lines go by Maps. */
export const followsRoutes = guidanceAvailable && JophielNotifications?.followsRoutes?.() === true

const FETCH_TIMEOUT_MS = 8_000

/** One wording, whole: 16-bit mono PCM. Null when there's none (any more). */
async function fetchClip(id: string, version: Wording): Promise<Clip | null> {
  const token = await getToken()
  if (!token) return null
  const controller = new AbortController()
  // The call's clock: JS timers don't fire in the background, where a walk mostly is.
  const timer = setTimeout(() => controller.abort(), FETCH_TIMEOUT_MS)
  try {
    const response = await fetch(`${baseUrl()}/api/phone/guidance/lines/${encodeURIComponent(id)}/audio/${version}`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: controller.signal,
    })
    const sampleRate = Number(response.headers.get('X-Sample-Rate'))
    if (!response.ok || !(sampleRate > 0)) return null
    const bytes = await response.arrayBuffer()
    const pcm = new Int16Array(bytes, 0, Math.floor(bytes.byteLength / 2))
    return pcm.length ? { pcm, sampleRate } : null
  } finally {
    clearTimeout(timer)
  }
}

const speaker = createSpeaker(
  {
    claim: (id) => JophielNotifications?.claimLine?.(id) ?? false,
    wanted: (id) => JophielNotifications?.lineWanted?.(id) ?? false,
    started: (id) => JophielNotifications?.lineStarted?.(id),
    unsaid: (id) => JophielNotifications?.lineUnsaid?.(id),
    said: (id, status, version, heardChars, cutInOn) =>
      JophielNotifications?.lineSaid?.(id, status, version, heardChars, cutInOn),
  },
  fetchClip,
  { setTimeout, clearTimeout },
)

if (guidanceAvailable) {
  JophielNotifications?.addListener('onGuidance', ({ lines }) => speaker.prepare(lines))
  JophielNotifications?.addListener('onLineDue', ({ line }) => void speaker.due(line))
}

/** Something about the trip changed (a `guidance` frame or push), or the socket just connected. */
export function refreshGuidance() {
  JophielNotifications?.refreshGuidance?.()
}

/** A call is on and can speak (how to say a line), or null: due lines are shown instead. */
export function setGuidanceVoice(say: Say | null) {
  if (!guidanceAvailable) return
  speaker.setSay(say)
  JophielNotifications?.setGuidanceVoice?.(say !== null)
}
