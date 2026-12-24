import { describe, expect, test } from 'bun:test'
import { cueText, readNotes, recordingName, SENTENCES } from './micTest'

describe('mic test', () => {
  test('what to do at each point of a recording', () => {
    expect(cueText(undefined)).toBe('Wait…')
    expect(cueText(-1)).toBe('Stay quiet…')
    expect(cueText(-2)).toContain('talking')
    expect(cueText(0)).toBe(SENTENCES[0]!)
    expect(cueText(4)).toBe('Are you still there?')
  })

  test('the saved notes say which mic each recording really used', () => {
    const notes = readNotes(
      JSON.stringify({
        startedAt: 5,
        recordings: [
          { key: 'headphones_now', device: { mic: 'bluetooth' }, rightMic: true, silence: true },
          { key: 'headphones_no_silence', device: { mic: 'bluetooth' }, rightMic: true, silence: false },
          { key: 'phone_now', device: { mic: 'bluetooth' }, rightMic: false },
        ],
      }),
    )
    expect(notes?.recordings).toEqual([
      { key: 'headphones_now', mic: 'bluetooth', rightMic: true, silence: true },
      { key: 'headphones_no_silence', mic: 'bluetooth', rightMic: true, silence: false },
      { key: 'phone_now', mic: 'bluetooth', rightMic: false, silence: null },
    ])
    expect(recordingName('phone_now')).toContain('phone')
    expect(recordingName('headphones_no_silence')).toContain('without the fix')
  })

  test('no notes, or broken ones, are no test', () => {
    expect(readNotes(null)).toBeNull()
    expect(readNotes('{')).toBeNull()
    expect(readNotes('{"startedAt":1}')).toBeNull()
  })
})
