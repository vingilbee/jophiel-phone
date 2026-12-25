import type { PhoneActionResultFrame } from '@/actions/protocol'

/**
 * Chat WebSocket frames: the one hand-written copy of the protocol on the phone.
 * Source of truth: the header of ../app/backend/app/api/routes/chat.py (reference client:
 * ../app/frontend/src/hooks/useChatSocket.ts). Text and voice share the socket; audio itself moves
 * as binary frames (16-bit mono PCM). Thought and subagent frames are ignored.
 */

export type MessageStatus = 'completed' | 'partial' | 'cancelled' | 'failed' | 'silent'

export interface StoredMessage {
  id: string
  turn_id: string | null
  role: 'user' | 'assistant'
  content: string
  status: MessageStatus
  source_channel: 'web' | 'whatsapp' | 'system' | 'phone'
  created_at: string
  written_at?: string | null
  seen_at?: string | null
  image_ids?: string[] | null
  asset_ids?: string[] | null
  /** Interrupted voice replies: characters of `content` the user heard. */
  heard_chars?: number | null
  /**
   * Phase 7: `phone_activity` is a quiet line in the conversation ("Opened Maps → Kemang Village",
   * "Used your location once"), not a message bubble. `trip`: a Maps trip she guides, one entry
   * that opens to its lines. Absent: a message.
   */
  kind?: 'message' | 'phone_activity' | 'trip' | null
  /** Kind `trip`. */
  trip?: Trip | null
}

/** A line that reached you on a trip she guided. */
export interface TripLine {
  id: string
  /** The wording that was said. */
  text: string
  /** `maps`: Maps' own instruction, read in her voice while hers wasn't ready. */
  source: 'her' | 'maps'
  /** `notified`: shown with a buzz, no call was on. */
  status: 'played' | 'cut' | 'notified'
  /** Cut off: characters of `text` you heard. */
  heard_chars: number | null
  at: string
}

export interface Trip {
  /** She's guiding it now. */
  on: boolean
  started_at: string
  ended_at: string | null
  /** In the order they reached you. */
  lines: TripLine[]
}

/**
 * The server's decision on a held interruption: carry on with the paused reply, drop it and stay
 * quiet, or drop it and answer the new utterance.
 */
export type BargeAction = 'resume' | 'stop' | 'turn'

export type VoiceState = 'off' | 'idle' | 'listening' | 'thinking' | 'speaking'

/** Phone-side timing stages of a voice turn (the backend's voice_latency names them so). */
export type VoiceLatencyStage =
  | 'speech_last_active'
  | 'vad_endpoint'
  | 'voice_end_sent'
  | 'browser_first_audio'
  | 'browser_playback_started'

export interface VoiceLatencyReport {
  outcome: 'audio' | 'no_audio' | 'error' | 'interrupted'
  endpoint: 'vad' | 'manual'
  /** Wall-clock epoch milliseconds per stage. */
  marks: Partial<Record<VoiceLatencyStage, number>>
}

export type ServerFrame =
  | { type: 'meta'; conversation_id: string; turn_id?: string }
  | { type: 'history'; conversation_id: string | null; messages: StoredMessage[] }
  | { type: 'ack'; turn_id: string; user_message_id: string; conversation_id: string }
  | { type: 'seen'; message_id: string; conversation_id?: string | null }
  | { type: 'token'; turn_id?: string; message_id?: string; content: string }
  | { type: 'sticker'; turn_id?: string; message_id?: string; sticker: string }
  | { type: 'nudge_start'; conversation_id: string; reason: string; message_id?: string | null }
  | { type: 'nudge_token'; content: string }
  | { type: 'nudge_sticker'; sticker: string }
  | { type: 'nudge_end' }
  | { type: 'reply_interrupted'; reason: string }
  | { type: 'state'; awareness: unknown }
  /** `no_words`: the utterance had nothing understandable in it. */
  | { type: 'done'; turn_id?: string; status?: MessageStatus; no_words?: boolean }
  | { type: 'stopped'; turn_id?: string; status?: MessageStatus }
  | { type: 'error'; turn_id?: string; detail: string }
  | { type: 'transcript'; turn_id?: string; content: string }
  | { type: 'audio_start'; turn_id?: string; sample_rate: number; unprompted?: boolean }
  | { type: 'audio_segment'; turn_id?: string; segment: number; text_start: number; text_end: number }
  | { type: 'audio_end'; turn_id?: string }
  | { type: 'barge_resolved'; turn_id: string; action: BargeAction }
  /** Phase 7: an action for this phone (see src/actions/protocol.ts). Never reaches the chat model. */
  | {
      type: 'phone_action'
      action_id: string
      action: string
      args?: Record<string, unknown> | null
      expires_at?: string
    }
  /** Phase 7: a quiet line in the chat for an action she took or a position she used. */
  | {
      type: 'phone_activity'
      conversation_id?: string | null
      message_id: string
      text: string
      created_at: string
      /** A late answer: this replaces the text of the line already shown with this id ("sent, no answer yet"). */
      replaces?: boolean
    }
  /** Live guidance: the trip's entry in the chat, whole each time (it began, a line reached you, it ended). */
  | { type: 'trip'; conversation_id: string; message_id: string; text: string; created_at: string; trip: Trip }
  /** Live guidance: the trip she's guiding changed; the phone reads it again (src/guidance). */
  | { type: 'guidance'; trip_id: string; revision: number }

const HANDLED = new Set([
  'meta', 'history', 'ack', 'seen', 'token', 'sticker', 'nudge_start', 'nudge_token', 'nudge_sticker',
  'nudge_end', 'reply_interrupted', 'state', 'done', 'stopped', 'error',
  'transcript', 'audio_start', 'audio_segment', 'audio_end', 'barge_resolved',
  'phone_action', 'phone_activity', 'trip', 'guidance',
])

/** Parse a text frame; frames the phone doesn't handle (thought, subagent…) give null. */
export function parseFrame(raw: string): ServerFrame | null {
  let data: unknown
  try {
    data = JSON.parse(raw)
  } catch {
    return null
  }
  if (!data || typeof data !== 'object') return null
  const type = (data as { type?: unknown }).type
  return typeof type === 'string' && HANDLED.has(type) ? (data as ServerFrame) : null
}

export interface RunFrame {
  type: 'run'
  conversation_id: string | null
  content: string
  turn_id: string
  written_at: string
  image_ids: string[]
}

/**
 * Phase 6: what the phone says about itself, the one copy of the field list on the phone. Source of
 * truth: `PhoneStateReport` in ../app/backend/app/schemas/phone.py (`extra="forbid"`: no other
 * names; a value outside these types fails the whole frame). Partial: only fields sent change; an
 * explicit null means "no longer known".
 */
export const PHONE_FIELDS = [
  'screen',
  'locked',
  'battery',
  'charging',
  'headphones',
  'network',
  'wifi_name',
  'dnd',
  'ringer',
  'motion',
  'place',
  'media',
  'navigation',
  'messages_on',
  'control_on',
  'says_lines',
  'follows_routes',
] as const

export type PhoneField = (typeof PHONE_FIELDS)[number]

export interface PhoneState {
  screen: 'on' | 'off' | null
  locked: boolean | null
  /** Integer 0–100. */
  battery: number | null
  charging: boolean | null
  /** Wired or Bluetooth. */
  headphones: boolean | null
  network: 'wifi' | 'cellular' | 'none' | null
  /** At most 64 characters. */
  wifi_name: string | null
  dnd: boolean | null
  ringer: 'normal' | 'vibrate' | 'silent' | null
  motion: 'still' | 'walking' | 'running' | 'cycling' | 'vehicle' | null
  /** A place's name (at most 60 characters), never coordinates. */
  place: string | null
  /** Phase 8: now playing (from the notification listener). */
  media: MediaState | null
  /** Phase 8: the Maps trip's next step and time left, while navigating. */
  navigation: NavigationState | null
  /** Phase 8: Settings → Phone actions → Messages (and the master switch) on: her replies and drafts may go out. */
  messages_on: boolean | null
  /** Phase 9: the master switch and Phone control both on (false wipes her short-term screen memory). */
  control_on: boolean | null
  /** Live guidance: this build can say the lines she writes for a trip. */
  says_lines: boolean | null
  /** Live guidance: it times them by its own GPS on the route, not by the distance Maps shows. */
  follows_routes: boolean | null
}

export interface MediaState {
  app: string
  title: string
  artist: string | null
  state: 'playing' | 'paused'
  /** Where in the track when observed (Android's PlaybackState), ms; left out when the app doesn't say. */
  position_ms?: number
  /** How long the track is (MediaMetadata), ms; left out when unknown (a live stream). */
  duration_ms?: number
}

export interface NavigationState {
  next_step: string
  distance_text: string | null
  eta_text: string | null
  /** Steps in a row in these same words right before this one; left out when there were none. */
  step_repeat?: number
}

/**
 * Phase 8: notifications as a sense (PLAN_PHASE_8.md "Notifications"). Built natively
 * (modules/jophiel-notifications) and passed through as is: over the socket while it's open, else
 * `POST /api/phone/notifications` with the same body.
 */
export interface PhoneNotificationsFrame {
  type: 'phone_notifications'
  posted: unknown[]
  removed: { key: string; reason: string }[]
  /** The sense was switched off: nothing reported before is still known. */
  all_removed?: boolean
}

export type PhoneStateReport = Partial<PhoneState> & {
  /** When the phone saw it (ISO). */
  observed_at?: string
}

export interface SenseFrame {
  type: 'sense'
  client: 'phone'
  timezone: string
  route: string
  /** `speaking`: the mic is open and capturing your turn. */
  activity: 'idle' | 'reading' | 'typing' | 'speaking'
  /** Phase 2 presence: the app is on screen. */
  visible: boolean
  last_active_at?: string
  /** A voice call is on and the mic isn't muted: she hears you. */
  hearing_enabled: boolean
  /** A voice call is on, muted or not (not paused for a phone call): what she says is spoken here. */
  call_live: boolean
  /** No wake word on the phone yet (phase 9). */
  wake_armed: false
  voice_state: VoiceState
  /** Phase 6: the whole state on connect, afterwards only what changed. */
  phone?: PhoneStateReport
}

/**
 * What the mic heard while an utterance was open (src/voice/micMeter.ts): numbers only, never audio or
 * words. Levels are RMS, 0-1. The server writes it beside the clip's transcription record.
 */
export interface MicReport {
  /** The input Android really used, and where her voice comes out. */
  device?: string
  route?: string
  /** Settings → Voice → Microphone on calls. */
  choice?: 'auto' | 'phone' | 'headset'
  /** What decided there was speech. */
  detector?: 'model' | 'loudness'
  listened_ms?: number
  speech_ms?: number
  speech_level?: number
  noise_level?: number
  peak_level?: number
  speech_prob?: number
  peak_prob?: number
}

export type VoiceFrame =
  | { type: 'voice_start'; conversation_id: string | null; turn_id: string; sample_rate: number }
  | {
      type: 'voice_interrupt'
      cancel_turn_id: string | null
      new_turn_id: string
      conversation_id: string | null
      sample_rate: number
      tentative?: boolean
    }
  | { type: 'voice_interrupt_commit'; turn_id: string }
  | { type: 'voice_heard'; turn_id: string; heard_chars: number }
  | { type: 'voice_end'; turn_id: string | null; mic?: MicReport }
  | { type: 'voice_cancel'; mic?: MicReport }
  | ({ type: 'voice_latency'; turn_id: string } & VoiceLatencyReport)

export type ClientFrame =
  | RunFrame
  | SenseFrame
  | VoiceFrame
  | PhoneActionResultFrame
  | PhoneNotificationsFrame
  | { type: 'stop'; conversation_id: string | null; turn_id?: string | null }

/**
 * The backend's `created_at` is stored without a time zone and serialized without an offset
 * ("2026-11-21T07:17:00"), though it is UTC; JavaScript would read that as the phone's local time.
 * Times with an offset (`written_at`, `seen_at`, the phone's own) pass through unchanged.
 */
export function serverTime(iso: string): string {
  return /(?:Z|[+-]\d{2}:?\d{2})$/i.test(iso) ? iso : `${iso}Z`
}

/** Old stored replies may still carry sticker markers; they are cut out, never shown. */
export const STICKER_MARKER = /\[\[sticker:[a-z0-9-]+\]\]/g

export function stripStickers(text: string): string {
  return text.replace(STICKER_MARKER, '')
}
