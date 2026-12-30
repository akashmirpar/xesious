// The browser's window sizes (browser/window.ts), as the view asks for them.
import { test, expect } from 'bun:test'
import { parseSize } from '../browser/window'

test('a size is WIDTHxHEIGHT, no narrower than Chromium makes a window', () => {
  expect(parseSize('500x900')).toEqual({ width: 500, height: 900 })
  expect(parseSize(' 1280x900 ')).toEqual({ width: 1280, height: 900 })
  expect(parseSize('499x900')).toBeNull()      // Chromium's narrowest window is 500
  expect(parseSize('500x200')).toBeNull()
  expect(parseSize('500x900+0+0')).toBeNull()  // a clip, not a size
  expect(parseSize('50000x900')).toBeNull()
  expect(parseSize('')).toBeNull()
  expect(parseSize('500; rm -rf /')).toBeNull()
})
