import { expect, test } from 'bun:test'
import { openingOf } from './replyClip'

test('the opening of a reply ends at its pause, not mid-word', () => {
  const rate = 1000
  const pcm = new Int16Array(5 * rate).fill(8000)
  pcm.fill(0, 1700, 1900)
  const cut = openingOf(pcm, rate).length
  expect(cut).toBeGreaterThan(1700)
  expect(cut).toBeLessThanOrEqual(1900)
})

test('a reply shorter than that is kept whole', () => {
  expect(openingOf(new Int16Array(900).fill(5), 1000)).toHaveLength(900)
})
