/**
 * What of the open mic goes to the server: only from when you start talking.
 *
 * While you're not, nothing is sent: waiting, street noise, or a line of hers coming back through the speaker
 * (./lines). Once the VAD confirms you're talking, the mic's ring buffer fills in from where your speech
 * began, as it does when you talk over her, so your first word is never lost; from then on everything goes,
 * pauses included, until the utterance ends. Positions are capture samples.
 */
export interface MicGate {
  /** Whether the frame that starts at `position` may be sent now. Ask before the VAD sees it. */
  passes: (position: number, userTalking: boolean) => boolean
  /**
   * You're talking: send live again. Returns the earliest position not sent yet, for the pre-roll
   * (never audio that went out already), or null if nothing was held back.
   */
  open: () => number | null
  readonly holding: boolean
  /** A new utterance. */
  reset: () => void
}

export function createMicGate(): MicGate {
  let heldFrom: number | null = null
  return {
    passes(position, userTalking) {
      if (heldFrom === null && !userTalking) heldFrom = position
      return heldFrom === null
    },
    open() {
      const from = heldFrom
      heldFrom = null
      return from
    },
    get holding() {
      return heldFrom !== null
    },
    reset() {
      heldFrom = null
    },
  }
}
