/**
 * What of the open mic goes to the server while a line of hers plays (./lines).
 *
 * If you were already talking, everything goes on being sent. If you weren't, the only voice there is
 * hers, coming back through the speaker: from the line's start on, nothing is sent until the VAD
 * confirms you're talking. Then the mic's ring buffer fills in from where your speech began, as it
 * does when you talk over her, so your first word is never lost. Positions are capture samples.
 */
export interface MicGate {
  /** Whether the frame that starts at `position` may be sent now. Ask before the VAD sees it. */
  passes: (position: number, linePlaying: boolean, userTalking: boolean) => boolean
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
    passes(position, linePlaying, userTalking) {
      if (heldFrom === null && linePlaying && !userTalking) heldFrom = position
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
