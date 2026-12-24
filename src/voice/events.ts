import type { VoiceEvents } from '@/chat/voice'
import { addReplyAudio, beginReplyClip } from './replyClip'
import type { VoiceSession } from './useVoiceSession'

/** The chat socket's voice events, handed to the call as it is now (`session` gives the newest render's). */
export function voiceEvents(session: () => VoiceSession): VoiceEvents {
  return {
    onAudioStart: (rate, unprompted) => {
      const { state } = session()
      if (state === 'off') return
      beginReplyClip(rate)
      // A reply to a message typed during the call arrives while idle, like her own: the same bookkeeping,
      // or playback ends with the call stuck on speaking. Listening again (you unmuted meanwhile) but not
      // talking: it's said too; mid-sentence it stays text.
      if (unprompted || state === 'idle' || state === 'listening') session().beginUnpromptedSpeech()
    },
    onAudio: (pcm, rate) => {
      if (session().state === 'off') return
      addReplyAudio(pcm)
      session().handleAudio(pcm, rate)
    },
    onAudioEnd: () => session().handleAudioEnd(),
    onAudioSegment: (segment, start, end) => session().handleAudioSegment(segment, start, end),
    onBargeResolved: (action) => session().handleBargeResolved(action),
    onReplyInterrupted: () => session().yieldToEvent(),
    onDisconnect: () => session().handleDisconnect(),
    onWorking: () => session().handleWorking(),
    onSent: () => session().handleSent(),
  }
}
