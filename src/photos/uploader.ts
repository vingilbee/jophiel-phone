import type { QueuedMessage, QueuedPhoto } from '@/chat/model'

/** The backend won't take this photo, or its file is gone: trying again by itself won't help. */
export class PhotoRejected extends Error {}
/** Too many uploads just now: wait, it isn't a failed try. */
export class PhotoLater extends Error {}

function describe(error: unknown): string {
  return error instanceof Error ? error.message || error.name : String(error)
}

export const MAX_TRIES = 5
const FIRST_DELAY_MS = 3_000
const LATER_MS = 20_000

interface UploaderEvents {
  onUploaded: (turnId: string, photoKey: string, imageId: string) => void
  /** Out of tries, or rejected: the message is marked failed and waits for you. */
  onFailed: (turnId: string, reason: string) => void
}

/** The photos of a waiting message that the backend doesn't have yet. */
export function missingPhotos(message: QueuedMessage): QueuedPhoto[] {
  return (message.photos ?? []).filter((photo) => !photo.imageId)
}

/**
 * Uploads a waiting message's photos, one at a time, before the message itself goes out. Every id is
 * kept on the queue as it arrives, so a restart carries on with the photos still missing.
 */
export class PhotoUploader {
  private busy = false
  /** Cancels the wait for the next try, while there is one. */
  private retry: (() => void) | null = null
  private tries = 0
  private turnId: string | null = null

  constructor(
    private readonly upload: (photo: QueuedPhoto) => Promise<string>,
    private readonly events: UploaderEvents,
    /** Look at the queue again: it calls `ensure` for whatever message is next. */
    private readonly again: () => void,
    /** Run this after so long; returns how to cancel it (the connection's clock: it works in the background). */
    private readonly later: (run: () => void, ms: number) => () => void,
  ) {}

  /** True when every photo of this message is on the backend; otherwise the next one is on its way. */
  ensure(message: QueuedMessage): boolean {
    const [photo] = missingPhotos(message)
    if (!photo) return true
    if (this.turnId !== message.turnId) {
      this.turnId = message.turnId
      this.reset()
    }
    if (!this.busy && this.retry === null) void this.run(message.turnId, photo)
    return false
  }

  /** A new connection: start over at once, with every try back. */
  reset() {
    this.tries = 0
    this.retry?.()
    this.retry = null
  }

  private async run(turnId: string, photo: QueuedPhoto) {
    this.busy = true
    let wait: number | null = null
    try {
      const imageId = await this.upload(photo)
      if (this.turnId === turnId) this.tries = 0
      this.events.onUploaded(turnId, photo.key, imageId)
    } catch (error) {
      if (error instanceof PhotoLater) wait = LATER_MS
      else if (error instanceof PhotoRejected) this.events.onFailed(turnId, `Photo: ${describe(error)}`)
      else if (this.turnId === turnId) {
        this.tries++
        if (this.tries >= MAX_TRIES) {
          this.tries = 0
          this.events.onFailed(turnId, `Photo upload: ${describe(error)}`)
        } else wait = FIRST_DELAY_MS * 2 ** (this.tries - 1)
      }
    } finally {
      this.busy = false
    }
    if (wait !== null) {
      this.retry?.()
      this.retry = this.later(() => {
        this.retry = null
        this.again()
      }, wait)
      return
    }
    this.again()
  }
}
