import { useLocalSearchParams, useRouter } from 'expo-router'
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ActivityIndicator, Alert, FlatList, StyleSheet, View } from 'react-native'
import { useReanimatedKeyboardAnimation } from 'react-native-keyboard-controller'
import Animated, { useAnimatedStyle } from 'react-native-reanimated'
import { useSafeAreaInsets } from 'react-native-safe-area-context'
import { getToken } from '@/auth/token'
import { useChat } from '@/chat/ChatProvider'
import { toRows, type ChatRow } from '@/chat/format'
import type { QueuedPhoto } from '@/chat/model'
import { AppText } from '@/components/AppText'
import { Bubble } from '@/components/Bubble'
import { ChatChibi } from '@/components/PhoneChibi'
import { ActivityLine, Composer, ConnectionBanner, DateDivider, ThinkingRow, TripEntry } from '@/components/ChatParts'
import { IconButton } from '@/components/Controls'
import { JophielMark } from '@/components/Marks'
import { Snackbar } from '@/components/Snackbar'
import { PhotoViewer } from '@/components/PhotoViewer'
import { VoicePanel, voiceLabel } from '@/components/VoicePanel'
import { openAppSettings } from '@/setup/permissions'
import { space, useColors } from '@/theme'
import { useVoice } from '@/voice/VoiceProvider'

type ListEntry = { kind: 'row'; row: ChatRow } | { kind: 'thinking' }

function useBearer() {
  const [token, setToken] = useState<string | null>(null)
  useEffect(() => {
    void getToken().then(setToken)
  }, [])
  return token
}

export default function ChatScreen() {
  const colors = useColors()
  const insets = useSafeAreaInsets()
  const router = useRouter()
  const chat = useChat()
  const voice = useVoice()
  const { session } = voice
  const token = useBearer()
  const { messageId } = useLocalSearchParams<{ messageId?: string }>()
  const list = useRef<FlatList<ListEntry>>(null)
  const [highlight, setHighlight] = useState<string | null>(null)
  const [snack, setSnack] = useState<string | null>(null)
  /** Something is off in the app's settings (microphone, camera). */
  const [micSnack, setMicSnack] = useState<string | null>(null)
  const [photo, setPhoto] = useState<string | null>(null)

  // Newest first, for the inverted list (it keeps the conversation anchored to the composer).
  const entries = useMemo<ListEntry[]>(() => {
    const rows = toRows(chat.items).map((row): ListEntry => ({ kind: 'row', row }))
    if (chat.thinking) rows.push({ kind: 'thinking' })
    return rows.reverse()
  }, [chat.items, chat.thinking])

  // Opened from a notification: scroll to that message and flash it.
  useEffect(() => {
    if (!messageId || !chat.state.historyLoaded) return
    const index = entries.findIndex((e) => e.kind === 'row' && e.row.item.id === messageId)
    if (index < 0) return
    list.current?.scrollToIndex({ index, viewPosition: 0.5, animated: true })
    setHighlight(messageId)
    router.setParams({ messageId: undefined })
  }, [messageId, entries, chat.state.historyLoaded, router])

  const { height: keyboardHeight } = useReanimatedKeyboardAnimation()
  const bottomInset = insets.bottom
  const keyboardStyle = useAnimatedStyle(() => ({
    paddingBottom: Math.max(bottomInset, -keyboardHeight.value),
  }))

  const status = voice.live
    ? voiceLabel(session)
    : chat.replying
    ? 'writing…'
    : chat.thinking
      ? 'thinking…'
      : chat.phase === 'unreachable'
        ? 'offline'
        : chat.phase !== 'connected'
          ? 'connecting…'
          : null

  // Call button: mic permission first (Android's prompt), then the call. Never starts by itself.
  const startCall = useCallback(() => {
    void voice.start().then((outcome) => {
      if (outcome === 'blocked') setMicSnack('Microphone is off for Jophiel. Turn it on in the app settings.')
      else if (outcome === 'denied') setMicSnack('A voice call needs the microphone.')
    })
  }, [voice])
  const callDisabled = voice.starting || !chat.voiceReady || (!voice.live && (chat.replying || chat.thinking))
  const dismissMicSnack = useCallback(() => setMicSnack(null), [])
  // Voice errors share the chat's snackbar; one already shown there isn't repeated.
  const voiceError = session.error && session.error !== chat.state.error ? session.error : null

  const onSend = useCallback(
    (text: string, photos: QueuedPhoto[]) => {
      // Typing while a call is on: the mic mutes and her spoken reply is dropped (as on the web).
      if (voice.live) session.pauseForText()
      chat.send(text, photos)
    },
    [voice.live, session, chat],
  )
  const onStop = useCallback(() => {
    const speaking = voice.live && voice.busy
    if (speaking) session.interrupt()
    // Muted, the interrupt only quiets her: a reply to something typed is stopped as a chat reply.
    if (!speaking || session.muted) chat.stop()
  }, [voice.live, voice.busy, session, chat])

  const onNotice = useCallback((text: string, settings?: boolean) => (settings ? setMicSnack : setSnack)(text), [])
  const closePhoto = useCallback(() => setPhoto(null), [])
  const onCopied = useCallback(() => setSnack('Copied'), [])
  const dismissSnack = useCallback(() => setSnack(null), [])
  const { retryMessage, deleteMessage } = chat
  const queue = chat.state.queue
  const onFailedPress = useCallback(
    (turnId: string) => {
      const reason = queue.find((q) => q.turnId === turnId)?.error
      Alert.alert('Not sent', reason ?? "The server didn't accept this message.", [
        { text: 'Delete', style: 'destructive', onPress: () => deleteMessage(turnId) },
        { text: 'Cancel', style: 'cancel' },
        { text: 'Try again', onPress: () => retryMessage(turnId) },
      ])
    },
    [retryMessage, deleteMessage, queue],
  )

  const renderItem = useCallback(
    ({ item }: { item: ListEntry }) => {
      if (item.kind === 'thinking') return <ThinkingRow />
      const { row } = item
      return (
        <View>
          {row.dayDivider ? <DateDivider label={row.dayDivider} /> : null}
          {row.item.activity ? (
            <ActivityLine text={row.item.text} at={row.item.at} />
          ) : row.item.trip ? (
            <TripEntry text={row.item.text} at={row.item.at} trip={row.item.trip} />
          ) : (
            <Bubble row={row} token={token} highlighted={highlight === row.item.id} onCopied={onCopied} onFailedPress={onFailedPress} onPhotoPress={setPhoto} />
          )}
        </View>
      )
    },
    [token, highlight, onCopied, onFailedPress],
  )

  const empty = chat.state.historyLoaded && chat.items.length === 0
  const loading = !chat.state.historyLoaded && chat.items.length === 0

  return (
    <Animated.View style={[styles.screen, { backgroundColor: colors.background }, keyboardStyle]}>
      <View style={[styles.appBar, { paddingTop: insets.top, backgroundColor: colors.surface, borderBottomColor: colors.outlineVariant }]}>
        <View style={styles.identity} accessible accessibilityRole="header" accessibilityLabel={`Jophiel${status ? `, ${status}` : ''}`}>
          <JophielMark size={40} breathing={chat.thinking} />
          <View>
            <AppText role="titleMedium">Jophiel</AppText>
            {status ? (
              <AppText role="bodySmall" color={chat.replying || chat.thinking ? 'primary' : 'onSurfaceVariant'}>
                {status}
              </AppText>
            ) : null}
          </View>
        </View>
        {voice.available || voice.live ? (
          voice.live ? (
            <IconButton icon="phone-hangup" label="End voice call" color={colors.error} onPress={session.disable} />
          ) : (
            <IconButton icon="phone" label="Start a voice call" onPress={startCall} disabled={callDisabled} />
          )
        ) : null}
        <IconButton icon="cog-outline" label="Settings" onPress={() => router.push('/settings')} />
      </View>

      <ConnectionBanner phase={chat.phase} onRetry={chat.retryNow} />

      {voice.live ? <VoicePanel session={session} busy={voice.busy} /> : <ChatChibi thinking={chat.thinking} />}

      <View style={styles.thread}>
        {empty ? (
          <View style={styles.center}>
            <JophielMark size={56} />
            <AppText role="bodyLarge" color="onSurfaceVariant" style={styles.centerText}>
              Nothing here yet. Say hi.
            </AppText>
          </View>
        ) : loading ? (
          <View style={styles.center}>
            {chat.phase === 'connected' ? <ActivityIndicator color={colors.primary} /> : null}
          </View>
        ) : (
          <FlatList
            ref={list}
            inverted
            data={entries}
            keyExtractor={(entry) => (entry.kind === 'thinking' ? 'thinking' : entry.row.item.key)}
            renderItem={renderItem}
            contentContainerStyle={styles.listContent}
            keyboardDismissMode="interactive"
            keyboardShouldPersistTaps="handled"
            onScrollToIndexFailed={({ index, averageItemLength }) => {
              list.current?.scrollToOffset({ offset: index * averageItemLength, animated: false })
              setTimeout(() => list.current?.scrollToIndex({ index, viewPosition: 0.5 }), 120)
            }}
            windowSize={11}
          />
        )}
        <Snackbar message={snack} onDismiss={dismissSnack} />
        <Snackbar
          message={chat.state.error ? `She couldn't finish that reply. ${chat.state.error}` : null}
          onDismiss={chat.dismissError}
          durationMs={6000}
          action={{ label: 'OK', onPress: chat.dismissError }}
        />
        <Snackbar message={voiceError} onDismiss={session.clearError} durationMs={6000} action={{ label: 'OK', onPress: session.clearError }} />
        <Snackbar
          message={micSnack}
          onDismiss={dismissMicSnack}
          durationMs={6000}
          action={{
            label: 'Open settings',
            onPress: () => {
              dismissMicSnack()
              void openAppSettings()
            },
          }}
        />
      </View>

      <Composer
        replying={chat.replying || chat.thinking || voice.busy}
        onSend={onSend}
        onStop={onStop}
        onNotice={onNotice}
        onTyping={(typing) => chat.setActivity(typing ? 'typing' : 'reading')}
      />
      <PhotoViewer uri={photo} token={token} onClose={closePhoto} />
    </Animated.View>
  )
}

const styles = StyleSheet.create({
  screen: { flex: 1 },
  appBar: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingLeft: space.lg,
    paddingRight: space.xs,
    minHeight: 64,
    borderBottomWidth: StyleSheet.hairlineWidth,
  },
  identity: { flexDirection: 'row', alignItems: 'center', gap: space.md, paddingVertical: space.sm, flex: 1 },
  thread: { flex: 1 },
  listContent: { paddingTop: space.md, paddingBottom: space.sm },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center', gap: space.lg, padding: space.xl },
  centerText: { textAlign: 'center' },
})
