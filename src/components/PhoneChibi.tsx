import { useFocusEffect } from 'expo-router'
import { useCallback, useEffect, useRef, useState } from 'react'
import { Animated, AppState, Easing, Image, Pressable, View } from 'react-native'
import { useReducedMotion } from 'react-native-reanimated'
import type { VoiceState } from '@/chat/frames'

const sheet = require('../../assets/chibi.png')
const CHAT_SIZE = 80

function useVisible() {
  const [focused, setFocused] = useState(false)
  const [active, setActive] = useState(AppState.currentState === 'active')
  useFocusEffect(useCallback(() => { setFocused(true); return () => setFocused(false) }, []))
  useEffect(() => {
    const sub = AppState.addEventListener('change', state => setActive(state === 'active'))
    return () => sub.remove()
  }, [])
  return focused && active
}

interface Props {
  state: VoiceState
  getLevel?: () => number
  size?: number
  gesture?: 'wave' | 'left' | 'right'
}

export function PhoneChibi({ state, getLevel, size = 120, gesture }: Props) {
  const visible = useVisible()
  const reduced = useReducedMotion()
  const [frame, setFrame] = useState(0)
  const bob = useRef(new Animated.Value(0)).current
  useEffect(() => {
    bob.setValue(0)
    if (!visible || reduced || gesture || state !== 'idle') return
    const half = (toValue: number) => Animated.timing(bob, { toValue, duration: 950, easing: Easing.inOut(Easing.sin), useNativeDriver: true, isInteraction: false })
    const loop = Animated.loop(Animated.sequence([half(-3), half(0)]))
    loop.start()
    return () => loop.stop()
  }, [bob, gesture, reduced, state, visible])

  useEffect(() => {
    if (!visible) return
    const start = Date.now()
    const tick = () => {
      const elapsed = Date.now() - start
      const blink = !reduced && elapsed % 3700 > 3530
      if (gesture === 'left' || gesture === 'right') setFrame((gesture === 'left' ? 8 : 12) + Math.floor(elapsed / 110) % 4)
      else if (gesture === 'wave') setFrame(Math.floor(elapsed / 190) % 2 === 0 ? 6 : 0)
      else if (state === 'speaking') {
        const level = getLevel?.() ?? 0
        setFrame(level < 0.09 ? 0 : level < 0.52 ? 2 : 3)
      } else if (blink) setFrame(1)
      else setFrame(state === 'thinking' ? 5 : state === 'listening' ? 4 : 0)
    }
    tick()
    if (reduced && state !== 'speaking' && !gesture) return
    const timer = setInterval(tick, 80)
    return () => clearInterval(timer)
  }, [getLevel, gesture, reduced, state, visible])
  const cell = state !== 'speaking' && (frame === 2 || frame === 3) ? 0 : frame
  return <Animated.View pointerEvents="none" style={{ width: size, height: size, overflow: 'hidden', transform: [{ translateY: bob }] }}>
    <Image accessible={false} source={sheet} resizeMethod="scale" fadeDuration={0} resizeMode="stretch"
      style={{ position: 'absolute', width: size * 4, height: size * 4, left: -(cell % 4) * size, top: -Math.floor(cell / 4) * size }} />
  </Animated.View>
}

function WalkStrip({ width, thinking }: { width: number; thinking: boolean }) {
  const range = Math.max(0, width - CHAT_SIZE)
  const x = useRef(new Animated.Value(range / 2)).current
  const [gesture, setGesture] = useState<Props['gesture']>()
  const reduced = useReducedMotion()
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined)
  const generation = useRef(0)
  useEffect(() => () => { generation.current++; x.stopAnimation(); clearTimeout(timer.current) }, [x])
  function move(target: number) {
    const id = ++generation.current
    clearTimeout(timer.current)
    x.stopAnimation(from => {
      if (generation.current !== id) return
      const to = Math.max(0, Math.min(target, range))
      if (reduced) { x.setValue(to); setGesture(undefined); return }
      function wave() {
        setGesture('wave')
        timer.current = setTimeout(() => setGesture(undefined), 900)
      }
      if (Math.abs(to - from) < 6) { wave(); return }
      setGesture(to < from ? 'left' : 'right')
      Animated.timing(x, { toValue: to, duration: Math.max(180, Math.abs(to - from) * 5), easing: Easing.linear, useNativeDriver: true, isInteraction: false })
        .start(({ finished }) => { if (finished && generation.current === id) wave() })
    })
  }
  return <Pressable accessibilityRole="button" accessibilityLabel="Move Jophiel" accessibilityHint="Tap a spot to have Jophiel walk there and wave."
    onPress={e => move(e.nativeEvent.locationX - CHAT_SIZE / 2)} style={{ height: CHAT_SIZE, width }}>
    <Animated.View pointerEvents="none" style={{ width: CHAT_SIZE, transform: [{ translateX: x }] }}>
      <PhoneChibi size={CHAT_SIZE} state={thinking ? 'thinking' : 'idle'} gesture={gesture} />
    </Animated.View>
  </Pressable>
}

export function ChatChibi({ thinking }: { thinking: boolean }) {
  const [width, setWidth] = useState(0)
  return <View onLayout={e => setWidth(Math.round(e.nativeEvent.layout.width))} style={{ height: CHAT_SIZE }}>
    {width > 0 && <WalkStrip key={width} width={width} thinking={thinking} />}
  </View>
}
