import { Directory, File, Paths, UploadType, type UploadTask } from 'expo-file-system'
import { ImageManipulator, SaveFormat } from 'expo-image-manipulator'
import * as ImagePicker from 'expo-image-picker'
import { baseUrl, notifyUnauthorized } from '@/api/client'
import { getToken } from '@/auth/token'
import type { QueuedMessage, QueuedPhoto } from '@/chat/model'
import { newTurnId } from '@/chat/queue'
import { PhotoLater, PhotoRejected } from './uploader'

/** As many as one message can carry (the backend's limit). */
export const MAX_PHOTOS = 8
/** What leaves the phone: enough to read a page of text, about half a megabyte. */
const LONG_EDGE = 2048
const QUALITY = 0.85
const UPLOAD_TIMEOUT_MS = 60_000

/** The app's own copies of photos waiting to be sent. They outlive the picker's cache and a restart. */
const folder = () => new Directory(Paths.document, 'waiting-photos')

export type PickOutcome = { photos: QueuedPhoto[]; unreadable: number } | 'denied' | 'blocked'

export async function pickPhotos(room: number): Promise<PickOutcome> {
  // Android's own photo picker: no permission, and the app only gets what you choose.
  const result = await ImagePicker.launchImageLibraryAsync({
    mediaTypes: ['images'],
    allowsMultipleSelection: room > 1,
    selectionLimit: room,
    orderedSelection: true,
    quality: 1,
  })
  return keep(result.assets ?? [], room)
}

export async function takePhoto(): Promise<PickOutcome> {
  const permission = await ImagePicker.requestCameraPermissionsAsync()
  if (!permission.granted) return permission.canAskAgain ? 'denied' : 'blocked'
  const result = await ImagePicker.launchCameraAsync({ mediaTypes: ['images'], quality: 1 })
  return keep(result.assets ?? [], 1)
}

/** Android may close the app while the camera is open: the photo taken then is handed over on the next start. */
export async function photoFromBefore(): Promise<PickOutcome | null> {
  const result = await ImagePicker.getPendingResultAsync()
  if (!result || !('assets' in result) || !result.assets?.length) return null
  return keep(result.assets, MAX_PHOTOS)
}

async function keep(assets: ImagePicker.ImagePickerAsset[], room: number): Promise<PickOutcome> {
  const photos: QueuedPhoto[] = []
  let unreadable = 0
  for (const asset of assets.slice(0, room)) {
    try {
      photos.push(await copy(asset))
    } catch {
      unreadable++
    }
  }
  return { photos, unreadable }
}

/** A smaller upright JPEG of it, in the app's own folder. */
async function copy(asset: ImagePicker.ImagePickerAsset): Promise<QueuedPhoto> {
  const context = ImageManipulator.manipulate(asset.uri)
  let image = await context.renderAsync()
  if (Math.max(image.width, image.height) > LONG_EDGE) {
    image = await context.resize(image.width >= image.height ? { width: LONG_EDGE } : { height: LONG_EDGE }).renderAsync()
  }
  const saved = await image.saveAsync({ format: SaveFormat.JPEG, compress: QUALITY })
  folder().create({ intermediates: true, idempotent: true })
  const key = newTurnId()
  const file = new File(folder(), `${key}.jpg`)
  await new File(saved.uri).move(file)
  return { key, uri: file.uri }
}

/** Send one photo to the backend; its id there. */
const running = new Set<UploadTask>()

export async function uploadPhoto(photo: QueuedPhoto): Promise<string> {
  const file = new File(photo.uri)
  if (!file.exists) throw new PhotoRejected('The photo is gone from the phone.')
  const token = await getToken()
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), UPLOAD_TIMEOUT_MS)
  try {
    // Held until it ends: the native task cancels itself once its JS object is collected (sharedObjectDidRelease).
    const task = file.createUploadTask(`${baseUrl()}/api/images?kind=upload`, {
      uploadType: UploadType.MULTIPART,
      fieldName: 'file',
      mimeType: 'image/jpeg',
      headers: { Accept: 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
      signal: controller.signal,
    })
    running.add(task)
    const { status, body } = await task.uploadAsync().finally(() => running.delete(task))
    if (status === 401) notifyUnauthorized()
    if (status === 429) throw new PhotoLater('Too many uploads.')
    if (status === 400 || status === 413 || status === 415 || status === 422) throw new PhotoRejected(`Rejected (${status}).`)
    if (status < 200 || status >= 300) throw new Error(`Server error ${status}`)
    const id = (JSON.parse(body) as { image_id?: unknown }).image_id
    if (typeof id !== 'string') throw new Error('No image id.')
    return id
  } finally {
    clearTimeout(timer)
  }
}

export function dropPhoto(photo: QueuedPhoto) {
  try {
    new File(photo.uri).delete()
  } catch {
    // already gone
  }
}

/** On start: copies no waiting message needs any more (sent, deleted, or never sent). */
export function sweepPhotos(queue: readonly QueuedMessage[]) {
  try {
    const needed = new Set(queue.flatMap((message) => (message.photos ?? []).map((photo) => `${photo.key}.jpg`)))
    const dir = folder()
    if (!dir.exists) return
    for (const entry of dir.list()) if (!needed.has(entry.name)) entry.delete()
  } catch {
    // Tried again on the next start.
  }
}
