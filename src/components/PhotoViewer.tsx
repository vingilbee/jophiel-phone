import { Image, Modal, Pressable, StyleSheet, View } from 'react-native'
import { useSafeAreaInsets } from 'react-native-safe-area-context'
import { photoSource } from './Bubble'
import { IconButton } from './Controls'

/** One photo from the chat on the whole screen. Tap anywhere, or go back, to close it. */
export function PhotoViewer({ uri, token, onClose }: { uri: string | null; token: string | null; onClose: () => void }) {
  const insets = useSafeAreaInsets()
  return (
    <Modal visible={uri !== null} transparent animationType="fade" onRequestClose={onClose} statusBarTranslucent navigationBarTranslucent>
      <View style={styles.backdrop}>
        <Pressable style={StyleSheet.absoluteFill} onPress={onClose} accessible={false}>
          {uri ? (
            <Image
              source={photoSource(uri, token)}
              style={styles.photo}
              resizeMode="contain"
              accessible
              accessibilityLabel="Photo"
              accessibilityIgnoresInvertColors
            />
          ) : null}
        </Pressable>
        <View style={[styles.close, { top: insets.top }]}>
          <IconButton icon="close" label="Close" color="#FFFFFF" onPress={onClose} />
        </View>
      </View>
    </Modal>
  )
}

const styles = StyleSheet.create({
  backdrop: { flex: 1, backgroundColor: '#000000' },
  photo: { width: '100%', height: '100%' },
  close: { position: 'absolute', right: 4 },
})
