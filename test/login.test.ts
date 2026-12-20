// The sign-in from Telegram (login.ts), against a stand-in for `claude auth login` that
// prints its link as the real one does (an OSC 8 link on a terminal), then waits for
// the code.
import { test, expect, afterAll } from 'bun:test'
import { mkdtempSync, writeFileSync, chmodSync, rmSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { ClaudeLogin, LOGGED_OUT, looksLikeCode, plain } from '../login'

const dir = mkdtempSync(join(tmpdir(), 'login-test-'))
afterAll(() => rmSync(dir, { recursive: true, force: true }))
const URL = 'https://claude.ai/oauth/authorize?z-AbCdEf0123456789xyz'
const fake = join(dir, 'claude')
writeFileSync(fake, `#!/bin/bash
if [ "$1 $2" = "auth status" ]; then echo '{"loggedIn": true, "email": "me@example.com", "loginExpiresAt": "2027-01-16T07:56:14.194Z", "subscriptionType": "max", "authMethod": "claude.ai"}'; exit 0; fi
[ "$1 $2" = "auth login" ] || exit 2
[ -n "$FAKE_NO_LINK" ] && { echo "Something went wrong"; exit 3; }
printf 'Opening browser to sign in\\xe2\\x80\\xa6\\r\\nIf the browser didn'"'"'t open, visit:\\r\\n\\x1b]8;;${URL}\\x07${URL}\\x1b]8;;\\x07\\r\\n'
printf 'Paste code here if prompted > '
read -r code
code="\${code%$'\\r'}"
echo "Finishing sign-in..."
if [ "$code" = "goodcode1234567890#state12345" ]; then echo "Login successful."; exit 0; fi
echo "Couldn't log in: That code wasn't accepted. It may be incomplete, expired, already used, or from an earlier sign-in attempt."; exit 1
`)
chmodSync(fake, 0o755)

test('the sign-in link comes out of the terminal, whole, without its escapes', async () => {
  const l = new ClaudeLogin(fake)
  const r = await l.start({ user: 1, chat: 1 })
  expect(r).toEqual({ url: URL })
  expect(l.waitingFor(1, 1)).toBe(true)
  expect(l.waitingFor(2, 1)).toBe(false)
  expect(l.waitingFor(1, 5)).toBe(false)
  l.cancel()
  expect(l.waitingFor(1, 1)).toBe(false)
})

test('the right code signs it in; the sign-in is over', async () => {
  const l = new ClaudeLogin(fake)
  await l.start({ user: 1, chat: 1 })
  expect(await l.submit('  goodcode1234567890#state12345 ')).toEqual({ ok: true })
  expect(l.waitingFor(1, 1)).toBe(false)
  expect((await l.submit('goodcode1234567890#state12345')).ok).toBe(false)   // nothing waits now
})

test('a wrong code is refused with what the CLI said', async () => {
  const l = new ClaudeLogin(fake)
  await l.start({ user: 1, chat: 1 })
  const r = await l.submit('wrongcode123456789#nope12345')
  expect(r.ok).toBe(false)
  expect((r as any).error).toStartWith("That code wasn't accepted.")
})

test('no link: the reason, and nothing left waiting', async () => {
  const l = new ClaudeLogin(fake, { env: { FAKE_NO_LINK: '1' } })
  expect(await l.start({ user: 1, chat: 1 })).toEqual({ error: 'Something went wrong' })
  expect(l.waitingFor(1, 1)).toBe(false)
})

test('a sign-in nobody finishes ends by itself; a new one replaces the one waiting', async () => {
  const l = new ClaudeLogin(fake, { waitMs: 300 })
  await l.start({ user: 1, chat: 1 })
  await l.start({ user: 1, chat: 2 })
  expect(l.waitingFor(1, 1)).toBe(false)
  expect(l.waitingFor(1, 2)).toBe(true)
  await Bun.sleep(600)
  expect(l.waitingFor(1, 2)).toBe(false)
})

test('the status is read from the CLI', async () => {
  expect(await new ClaudeLogin(fake).status()).toEqual({ loggedIn: true, email: 'me@example.com', expiresAt: '2027-01-16T07:56:14.194Z', subscription: 'max', method: 'claude.ai' })
  expect(await new ClaudeLogin(join(dir, 'missing')).status()).toBeUndefined()
})

test('what a signed-out run says is known; codes look like codes', () => {
  for (const t of ['Invalid API key · Please run /login', 'OAuth token has expired. Please obtain a new token or refresh your existing token.', 'API Error: 401 {"type":"error","error":{"type":"authentication_error","message":"Invalid bearer token"}}', 'Not logged in · Please run /login'])
    expect(LOGGED_OUT.test(t)).toBe(true)
  expect(LOGGED_OUT.test("You've hit your limit · resets 5pm")).toBe(false)
  expect(LOGGED_OUT.test('Here is the login page you asked for.')).toBe(false)
  expect(looksLikeCode('abcDEF123456789_-xyz#state-abc123')).toBe(true)
  expect(looksLikeCode('hello there')).toBe(false)
  expect(looksLikeCode('ok')).toBe(false)
  expect(plain('\x1b]8;;https://x\x07link\x1b]8;;\x07 \x1b[1mbold\x1b[0m\r\n')).toBe('link bold\n')
})
