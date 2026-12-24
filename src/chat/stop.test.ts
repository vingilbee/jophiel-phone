import { describe, expect, test } from 'bun:test'
import { initialChatState, runningTurn, type ChatItem, type ChatState } from './model'

const item = (turnId: string, fields: Partial<ChatItem> = {}) =>
  ({ key: turnId, turnId, role: 'assistant', streaming: true, unprompted: false, ...fields }) as ChatItem

describe('which turn Stop is about', () => {
  test('the reply being written, not a newer message still waiting for its turn', () => {
    const state: ChatState = { ...initialChatState, live: [item('a')], activeTurns: ['a'] }
    expect(runningTurn(state)).toBe('a')
  })

  test('nothing written yet: the newest message she is on', () => {
    expect(runningTurn({ ...initialChatState, activeTurns: ['a', 'b'] })).toBe('b')
  })

  test('her own message is no turn of yours', () => {
    expect(runningTurn({ ...initialChatState, live: [item('n', { unprompted: true })] })).toBeNull()
  })
})
