import AsyncStorage from '@react-native-async-storage/async-storage'
import { useSyncExternalStore } from 'react'
import { ACTION_GROUPS, defaultActionGroups, type ActionGroups } from '@/actions/groups'
import { defaultSwitches, SENSE_GROUPS, type SenseSwitches } from '@/senses/groups'
import { checkPlaces, type Place } from '@/senses/places'
import { defaultServerUrl } from './defaults'

/**
 * Phone-side settings. Versioned so later phases can add fields: `migrate` fills new fields with
 * their defaults and never drops what's already stored.
 */
export interface PhoneSettings {
  version: 1
  serverUrl: string
  /** Setup was finished or skipped once; it no longer opens by itself. */
  setupSeen: boolean
  /** ISO time of the last open chat connection. */
  lastConnectedAt: string | null
  /** Phase 5: a voice call keeps going when you leave the app or lock the screen. */
  keepListeningInBackground: boolean
  /** Which mic a call listens with: Android's pairing, this phone's own, or the headset's. */
  callMic: CallMic
  /** Phase 5: the one-time battery prompt after the first background call was shown. */
  batteryPromptShown: boolean
  /** Phase 6: which phone senses she gets (Settings → Phone senses). Kept on logout. */
  senses: SenseSwitches
  /** Phase 6: named places, on the phone only (coordinates never leave it). Kept on logout. */
  places: Place[]
  /** Phase 7: "Let Jophiel act on this phone" (open Maps, give her position for one lookup). Kept on logout. */
  actionsEnabled: boolean
  /** Phase 8: one switch per group of actions under the master switch (Media, Messages, Alarms & timers, Opening apps). */
  actionGroups: ActionGroups
}

export const CALL_MICS = ['auto', 'phone', 'headset'] as const
export type CallMic = (typeof CALL_MICS)[number]

const KEY = 'jophiel.settings'

export function defaults(): PhoneSettings {
  return {
    version: 1,
    serverUrl: defaultServerUrl(),
    setupSeen: false,
    lastConnectedAt: null,
    keepListeningInBackground: true,
    callMic: 'auto',
    batteryPromptShown: false,
    senses: defaultSwitches(),
    places: [],
    actionsEnabled: true,
    actionGroups: defaultActionGroups(),
  }
}

/** Stored switches over the defaults: a group added later starts on, a non-boolean is ignored. */
function migrateSwitches(raw: unknown): SenseSwitches {
  const switches = defaultSwitches()
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return switches
  const stored = raw as Record<string, unknown>
  for (const group of SENSE_GROUPS) {
    const value = stored[group]
    if (typeof value === 'boolean') switches[group] = value
  }
  return switches
}

function migrateActionGroups(raw: unknown): ActionGroups {
  const groups = defaultActionGroups()
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return groups
  const stored = raw as Record<string, unknown>
  for (const group of ACTION_GROUPS) {
    const value = stored[group]
    if (typeof value === 'boolean') groups[group] = value
  }
  return groups
}

export function migrate(raw: unknown): PhoneSettings {
  const base = defaults()
  if (!raw || typeof raw !== 'object') return base
  const stored = raw as Record<string, unknown>
  const kept: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(stored)) {
    if (!(key in base) || key === 'version') continue
    // Objects and arrays are checked field by field; only primitives are kept by type below.
    if (key === 'senses') {
      kept.senses = migrateSwitches(value)
      continue
    }
    if (key === 'actionGroups') {
      kept.actionGroups = migrateActionGroups(value)
      continue
    }
    if (key === 'places') {
      kept.places = checkPlaces(value)
      continue
    }
    if (key === 'callMic') {
      kept.callMic = CALL_MICS.find((mic) => mic === value) ?? base.callMic
      continue
    }
    const expected = base[key as keyof PhoneSettings]
    const nullable = key === 'lastConnectedAt'
    if (typeof value === typeof expected || (nullable && (value === null || typeof value === 'string'))) {
      kept[key] = value
    }
  }
  return { ...base, ...kept, version: 1 }
}

let current: PhoneSettings = defaults()
let loaded = false
const listeners = new Set<() => void>()

export async function loadSettings(): Promise<PhoneSettings> {
  if (loaded) return current
  try {
    const raw = await AsyncStorage.getItem(KEY)
    current = migrate(raw ? JSON.parse(raw) : null)
  } catch {
    current = defaults()
  }
  loaded = true
  listeners.forEach((listener) => listener())
  return current
}

export function getSettings(): PhoneSettings {
  return current
}

export function updateSettings(patch: Partial<Omit<PhoneSettings, 'version'>>): PhoneSettings {
  current = { ...current, ...patch }
  listeners.forEach((listener) => listener())
  AsyncStorage.setItem(KEY, JSON.stringify(current)).catch(() => {})
  return current
}

function subscribe(listener: () => void) {
  listeners.add(listener)
  return () => listeners.delete(listener)
}

export function useSettings(): PhoneSettings {
  return useSyncExternalStore(subscribe, getSettings)
}
