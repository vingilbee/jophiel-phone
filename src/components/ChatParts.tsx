import { useEffect, useRef, useState } from 'react'
import { ActivityIndicator, Image, Pressable, ScrollView, StyleSheet, TextInput, View, type TextInputInstance } from 'react-native'
import Animated, { FadeIn, FadeOut } from 'react-native-reanimated'
import { linesLabel, timeLabel } from '@/chat/format'
import { serverTime, type Trip, type TripLine } from '@/chat/frames'
import type { QueuedPhoto } from '@/chat/model'
import { dropPhoto, MAX_PHOTOS, photoFromBefore, pickPhotos, takePhoto, type PickOutcome } from '@/photos/native'
import { bannerText, type ConnectionPhase } from '@/connection/state'
import { radius, space, type, useColors } from '@/theme'
import { heardCut } from '@/voice/heardText'
import { AppText } from './AppText'
import { withAlpha } from './Bubble'
import { Button, Icon, IconButton } from './Controls'
import { JophielMark } from './Marks'

export function DateDivider({ label }: { label: string }) {
  const colors = useColors()
  return (
    <View style={styles.divider} accessibilityRole="header">
      <View style={[styles.dividerPill, { backgroundColor: colors.surfaceContainerHigh }]}>
        <AppText role="labelMedium" color="onSurfaceVariant">
          {label}
        </AppText>
      </View>
    </View>
  )
}

/**
 * Phase 7: something she did on this phone ("Opened Maps → Kemang Village", "Used your location
 * once"). Not a bubble: a quiet centered line, unlike the date's pill, so it reads as a note in
 * the thread rather than something anyone said.
 */
export function ActivityLine({ text, at }: { text: string; at: string }) {
  const colors = useColors()
  const time = timeLabel(at)
  return (
    <View style={styles.activity} accessible accessibilityLabel={`On your phone: ${text}, ${time}`}>
      <Icon name="cellphone-arrow-down" size={14} color={colors.onSurfaceVariant} />
      <AppText role="labelMedium" color="onSurfaceVariant" style={styles.activityText} numberOfLines={2}>
        {text}
      </AppText>
      <AppText role="labelSmall" color="onSurfaceVariant">
        {time}
      </AppText>
    </View>
  )
}

/** She picked your message up and is thinking: her ✦ breathes where her reply will appear. */
/**
 * Live guidance: a trip she guides, one quiet entry where it began. It opens to the lines that
 * reached you; Maps' own instructions are marked as Maps', never as hers.
 */
export function TripEntry({ text, at, trip }: { text: string; at: string; trip: Trip }) {
  const colors = useColors()
  const [open, setOpen] = useState(false)
  const empty = trip.lines.length === 0
  const ended = trip.ended_at ? timeLabel(serverTime(trip.ended_at)) : null
  const time = ended && ended !== timeLabel(at) ? `${timeLabel(at)}–${ended}` : timeLabel(at)
  const summary = `${text} · ${linesLabel(trip)}`
  return (
    <View>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel={`${summary}, ${time}`}
        accessibilityState={{ expanded: open && !empty, disabled: empty }}
        disabled={empty}
        onPress={() => setOpen((was) => !was)}
        android_ripple={{ color: colors.ripple }}
        style={[styles.activity, styles.trip]}
      >
        <Icon name="navigation-variant-outline" size={14} color={trip.on ? colors.primary : colors.onSurfaceVariant} />
        <AppText role="labelMedium" color="onSurfaceVariant" style={styles.activityText} numberOfLines={2}>
          {summary}
        </AppText>
        <AppText role="labelSmall" color="onSurfaceVariant">
          {time}
        </AppText>
        {empty ? null : <Icon name={open ? 'chevron-up' : 'chevron-down'} size={16} color={colors.onSurfaceVariant} />}
      </Pressable>
      {open && !empty ? (
        <View style={[styles.tripLines, { borderLeftColor: colors.outlineVariant }]}>
          {trip.lines.map((line) => (
            <TripLineRow key={line.id} line={line} />
          ))}
        </View>
      ) : null}
    </View>
  )
}

function TripLineRow({ line }: { line: TripLine }) {
  const colors = useColors()
  const cut = line.status === 'cut' ? heardCut(line.text, line.heard_chars ?? 0) : line.text.length
  const notes = [
    line.source === 'maps' ? 'Google Maps' : null,
    line.status === 'notified' ? 'notification' : line.status === 'cut' ? 'cut off' : null,
    timeLabel(serverTime(line.at)),
  ].filter((note) => note !== null)
  return (
    <View accessible accessibilityLabel={`${line.text}, ${notes.join(', ')}`}>
      <AppText role="bodyMedium">
        {line.text.slice(0, cut)}
        {/* Written, but never heard: faded, as in her bubbles. */}
        {cut < line.text.length ? (
          <AppText role="bodyMedium" style={{ color: withAlpha(colors.onSurface, 0.4) }}>
            {line.text.slice(cut)}
          </AppText>
        ) : null}
      </AppText>
      <AppText role="labelSmall" color="onSurfaceVariant">
        {notes.join(' · ')}
      </AppText>
    </View>
  )
}

export function ThinkingRow() {
  return (
    <Animated.View
      entering={FadeIn.duration(250)}
      exiting={FadeOut.duration(150)}
      style={styles.thinking}
      accessible
      accessibilityLiveRegion="polite"
      accessibilityLabel="Jophiel is thinking"
    >
      <JophielMark size={32} breathing />
    </Animated.View>
  )
}

export function ConnectionBanner({ phase, onRetry }: { phase: ConnectionPhase; onRetry: () => void }) {
  const colors = useColors()
  const text = bannerText(phase)
  if (!text) return null
  const hard = phase === 'unreachable'
  return (
    <Animated.View
      entering={FadeIn.duration(250)}
      exiting={FadeOut.duration(150)}
      accessibilityLiveRegion="polite"
      style={[styles.banner, { backgroundColor: hard ? colors.warnContainer : colors.surfaceContainerHigh }]}
    >
      <Icon name={hard ? 'lan-disconnect' : 'sync'} size={18} color={hard ? colors.onWarnContainer : colors.onSurfaceVariant} />
      <AppText role="bodyMedium" style={[styles.bannerText, { color: hard ? colors.onWarnContainer : colors.onSurfaceVariant }]}>
        {text}
      </AppText>
      {hard ? (
        <Pressable
          accessibilityRole="button"
          onPress={onRetry}
          android_ripple={{ color: colors.ripple }}
          hitSlop={8}
          style={styles.bannerAction}
        >
          <AppText role="labelLarge" style={{ color: colors.onWarnContainer }}>
            Try now
          </AppText>
        </Pressable>
      ) : null}
    </Animated.View>
  )
}

interface ComposerProps {
  replying: boolean
  onSend: (text: string, photos: QueuedPhoto[]) => void
  /** Something about attaching worth saying ("Couldn't open that photo."); `settings`: only fixable there. */
  onNotice: (text: string, settings?: boolean) => void
  onStop: () => void
  onTyping: (typing: boolean) => void
}

export function Composer({ replying, onSend, onStop, onTyping, onNotice }: ComposerProps) {
  const colors = useColors()
  const [text, setText] = useState('')
  const input = useRef<TextInputInstance>(null)
  const [photos, setPhotos] = useState<QueuedPhoto[]>([])
  const [choosing, setChoosing] = useState(false)
  /** The picker or camera is open, or what came back is being copied. */
  const [adding, setAdding] = useState(false)
  const room = MAX_PHOTOS - photos.length
  const canSend = (text.trim().length > 0 || photos.length > 0) && !adding
  // While she replies and you haven't typed, the button stops her. Once you type, it sends
  // (sending also interrupts her reply, server-side).
  const mode: 'send' | 'stop' = replying && !canSend ? 'stop' : 'send'

  const submit = () => {
    if (!canSend) return
    onSend(text, photos)
    setText('')
    setPhotos([])
    setChoosing(false)
    onTyping(false)
  }

  const attach = async (open: () => Promise<PickOutcome | null>) => {
    if (adding) return
    setAdding(true)
    setChoosing(false)
    try {
      const outcome = await open()
      if (outcome === 'denied') onNotice('Taking a photo needs the camera.')
      else if (outcome === 'blocked') onNotice('The camera is off for Jophiel. Turn it on in the app settings.', true)
      else if (outcome) {
        setPhotos((current) => [...current, ...outcome.photos].slice(0, MAX_PHOTOS))
        if (outcome.unreadable) onNotice(outcome.unreadable === 1 ? "Couldn't open that photo." : `Couldn't open ${outcome.unreadable} photos.`)
      }
    } catch {
      onNotice("Couldn't open that.")
    } finally {
      setAdding(false)
    }
  }
  const attachRef = useRef(attach)
  useEffect(() => {
    void attachRef.current(photoFromBefore)
  }, [])

  const remove = (photo: QueuedPhoto) => {
    setPhotos((current) => current.filter((p) => p.key !== photo.key))
    dropPhoto(photo)
  }

  return (
    <View style={{ backgroundColor: colors.background }}>
      {choosing ? (
        <Animated.View entering={FadeIn.duration(150)} style={styles.choices}>
          <Button label="Photos" icon="image-multiple-outline" variant="tonal" onPress={() => void attach(() => pickPhotos(room))} />
          <Button label="Camera" icon="camera-outline" variant="tonal" onPress={() => void attach(takePhoto)} />
        </Animated.View>
      ) : null}
      {photos.length > 0 ? (
        <ScrollView horizontal keyboardShouldPersistTaps="handled" showsHorizontalScrollIndicator={false} contentContainerStyle={styles.previews}>
          {photos.map((photo, index) => (
            <View key={photo.key}>
              <Image
                source={{ uri: photo.uri }}
                accessibilityLabel={`Photo ${index + 1} of ${photos.length}`}
                accessibilityIgnoresInvertColors
                style={[styles.preview, { backgroundColor: colors.surfaceContainerHigh }]}
              />
              <Pressable
                accessibilityRole="button"
                accessibilityLabel={`Remove photo ${index + 1}`}
                onPress={() => remove(photo)}
                hitSlop={10}
                style={[styles.removePreview, { backgroundColor: colors.surface }]}
              >
                <Icon name="close" size={16} color={colors.onSurface} />
              </Pressable>
            </View>
          ))}
        </ScrollView>
      ) : null}
      <View style={styles.composer}>
        {adding ? (
          <View style={styles.attachBusy}>
            <ActivityIndicator color={colors.primary} size="small" />
          </View>
        ) : (
          <IconButton
            icon={choosing ? 'close' : 'plus'}
            label={choosing ? 'Close' : room > 0 ? 'Attach a photo' : `${MAX_PHOTOS} photos is the most for one message`}
            disabled={room <= 0}
            onPress={() => setChoosing((open) => !open)}
          />
        )}
        <View style={[styles.inputWrap, { backgroundColor: colors.surfaceContainer, borderColor: colors.outlineVariant }]}>
          <TextInput
            ref={input}
            value={text}
            onChangeText={(value) => {
              setText(value)
              onTyping(value.length > 0)
            }}
            placeholder="Message"
            placeholderTextColor={colors.onSurfaceVariant}
            selectionColor={colors.primary}
            cursorColor={colors.primary}
            multiline
            maxLength={8000}
            accessibilityLabel="Message to Jophiel"
            style={[styles.input, type.bodyLarge, { color: colors.onSurface }]}
          />
        </View>
        <Pressable
          accessibilityRole="button"
          accessibilityLabel={mode === 'stop' ? 'Stop her reply' : 'Send'}
          accessibilityState={{ disabled: mode === 'send' && !canSend }}
          onPress={mode === 'stop' ? onStop : submit}
          disabled={mode === 'send' && !canSend}
          android_ripple={{ color: colors.ripple, borderless: false }}
          style={[
            styles.sendButton,
            {
              backgroundColor:
                mode === 'stop' ? colors.surfaceContainerHigh : canSend ? colors.primary : colors.surfaceContainerHigh,
            },
          ]}
        >
          <Icon
            name={mode === 'stop' ? 'stop' : 'send'}
            size={22}
            color={mode === 'stop' ? colors.onSurface : canSend ? colors.onPrimary : colors.onSurfaceVariant}
          />
        </Pressable>
      </View>
    </View>
  )
}

const styles = StyleSheet.create({
  divider: { alignItems: 'center', paddingTop: space.lg, paddingBottom: space.xs },
  dividerPill: { borderRadius: radius.pill, paddingHorizontal: space.md, paddingVertical: 4 },
  activity: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: space.xs,
    paddingHorizontal: space.xl,
    paddingVertical: space.sm,
  },
  activityText: { flexShrink: 1, textAlign: 'center' },
  trip: { minHeight: 48 },
  tripLines: { marginHorizontal: space.xl, marginBottom: space.sm, paddingLeft: space.md, borderLeftWidth: 1, gap: space.sm },
  thinking: { paddingHorizontal: space.sm, paddingTop: space.md, flexDirection: 'row' },
  banner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: space.sm,
    paddingHorizontal: space.lg,
    paddingVertical: space.sm,
    minHeight: 40,
  },
  bannerText: { flex: 1 },
  bannerAction: { minHeight: 40, justifyContent: 'center', paddingHorizontal: space.sm },
  composer: {
    flexDirection: 'row',
    alignItems: 'flex-end',
    gap: space.sm,
    paddingHorizontal: space.sm,
    paddingTop: space.sm,
    paddingBottom: space.sm,
  },
  choices: { flexDirection: 'row', gap: space.sm, paddingHorizontal: space.md, paddingTop: space.sm },
  previews: { gap: space.sm, paddingHorizontal: space.md, paddingTop: space.sm },
  preview: { width: 72, height: 72, borderRadius: radius.field },
  removePreview: {
    position: 'absolute', top: 4, right: 4, width: 24, height: 24, borderRadius: 12, alignItems: 'center', justifyContent: 'center',
  },
  attachBusy: { width: 48, height: 48, alignItems: 'center', justifyContent: 'center' },
  inputWrap: {
    flex: 1,
    minHeight: 48,
    maxHeight: 160,
    borderRadius: 24,
    borderWidth: StyleSheet.hairlineWidth * 2,
    justifyContent: 'center',
  },
  input: { paddingHorizontal: space.lg, paddingTop: 12, paddingBottom: 12, textAlignVertical: 'center' },
  sendButton: { width: 48, height: 48, borderRadius: 24, alignItems: 'center', justifyContent: 'center', overflow: 'hidden' },
})
