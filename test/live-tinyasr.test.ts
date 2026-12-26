// Hearing with tinyasr (live/tinyasr.ts) instead of Soniox: its words in Soniox's shape,
// and, end to end, the real server with LIVE_STT=tinyasr and a stand-in helper the
// test drives (the real one needs the models, see live/tinyasr/setup.sh), switched to
// Soniox and back from the page.
import { test, expect, beforeAll, afterAll, describe } from 'bun:test'
import { mkdtempSync, writeFileSync, readFileSync, chmodSync, existsSync, appendFileSync, mkdirSync } from 'node:fs'
import { spawn, type ChildProcess } from 'node:child_process'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { ServerWebSocket } from 'bun'
import { TinyAsrStream, frame, tokens } from '../live/tinyasr'
import { TokenTracker, type SonioxMessage } from '../live/soniox'

const TMP = mkdtempSync(join(tmpdir(), 'xesious-tinyasr-'))
const MODELS = join(TMP, 'models')
mkdirSync(MODELS)

// The stand-in helper: says it is ready, logs every frame it gets (and how it was
// started), prints whatever the test appends to its control file, and on 'F' commits
// the last partial it printed, then {"t":"fin"}, as the real one does.
// --fail: it fails as the real one does without its models. --log/--ctl: its files
// (else FAKE_LOG/FAKE_CTL, as the server passes its environment on).
const FAKE = join(TMP, 'xesious-tinyasr')
writeFileSync(FAKE, `#!${process.execPath}
const fs = require('fs')
const argv = process.argv.slice(2), opt = n => argv.includes(n) ? argv[argv.indexOf(n) + 1] : undefined
const LOG = opt('--log') ?? process.env.FAKE_LOG, CTL = opt('--ctl') ?? process.env.FAKE_CTL
const say = o => process.stdout.write((typeof o === 'string' ? o : JSON.stringify(o)) + '\\n')
const log = o => fs.appendFileSync(LOG, JSON.stringify(o) + '\\n')
log({ args: process.argv.slice(2), pid: process.pid })
if (argv.includes('--fail')) { say({ t: 'error', msg: 'the models did not load: no such file' }); process.exit(2) }
say({ t: 'ready', langs: ['en', 'fa'], lang: 'en', lid: true })
let last = null, seen = fs.existsSync(CTL) ? fs.readFileSync(CTL, 'utf8').length : 0
setInterval(() => {
  if (!fs.existsSync(CTL)) return
  const all = fs.readFileSync(CTL, 'utf8'); const fresh = all.slice(seen); seen = all.length
  for (const l of fresh.split('\\n').filter(Boolean)) { const o = JSON.parse(l); if (o.t === 'partial') last = o; say(o) }
}, 20)
let buf = Buffer.alloc(0)
process.stdin.on('data', d => {
  buf = Buffer.concat([buf, d])
  while (buf.length >= 5 && buf.length >= 5 + buf.readUInt32LE(1)) {
    const k = String.fromCharCode(buf[0]), n = buf.readUInt32LE(1), p = buf.subarray(5, 5 + n); buf = buf.subarray(5 + n)
    log(k === 'H' ? { k, words: p.toString('utf8').split('\\n') } : { k, n })
    if (k === 'F') { if (last) say({ t: 'commit', lang: last.lang, words: last.words, lid: 0.9 }); last = null; say({ t: 'fin' }) }
  }
})
process.stdin.on('end', () => { log({ end: true }); process.exit(0) })
`)
chmodSync(FAKE, 0o755)

const frames = (log: string) => existsSync(log) ? readFileSync(log, 'utf8').trim().split('\n').filter(Boolean).map(l => JSON.parse(l)) : []
const until = async (ok: () => boolean, ms = 4000) => { for (let i = 0; i < ms / 25 && !ok(); i++) await Bun.sleep(25); return ok() }

describe('the adapter', () => {
  test('a frame is its kind, its length (u32 LE) and its bytes', () => {
    expect([...frame('A', new Uint8Array([1, 2, 3]))]).toEqual([65, 3, 0, 0, 0, 1, 2, 3])
    expect([...frame('F')]).toEqual([70, 0, 0, 0, 0])
  })

  test('its words become Soniox tokens: ms, a space unless joined, all speaker 1', () => {
    expect(tokens([{ w: 'Hello', s: 0.5, e: 0.9 }, { w: ',', s: 0.9, e: 0.95, j: true }, { w: 'Lucy', s: 1.0, e: 1.4 }], 'en', true)).toEqual([
      { text: ' Hello', start_ms: 500, end_ms: 900, is_final: true, speaker: '1', language: 'en' },
      { text: ',', start_ms: 900, end_ms: 950, is_final: true, speaker: '1', language: 'en' },
      { text: ' Lucy', start_ms: 1000, end_ms: 1400, is_final: true, speaker: '1', language: 'en' },
    ])
  })

  test('audio before it is ready waits, in order with a finalize; the words come back as pieces', async () => {
    const LOG = join(TMP, 'a.log'), CTL = join(TMP, 'a.ctl')
    const got: SonioxMessage[] = [], tr = new TokenTracker(), done: unknown[] = []
    let connected = 0
    const s = new TinyAsrStream({ bin: FAKE, models: MODELS, languages: ['en', 'fa'], args: ['--threads', '2', '--log', LOG, '--ctl', CTL], terms: ['Lucy', 'Hey Lucy'] }, {
      connected: n => { connected = n }, status: () => {}, fatal: () => {},
      message: m => { got.push(m); const r = tr.push(m); if (r.done) done.push(r.done) },
    })
    s.send(new Uint8Array(3200)); s.finalize(); s.send(new Uint8Array(640))
    expect(await until(() => frames(LOG).filter(f => f.k).length >= 4)).toBe(true)
    const f = frames(LOG)
    expect(f[0].args).toEqual(['--models', MODELS, '--langs', 'en,fa', '--threads', '2', '--log', LOG, '--ctl', CTL])
    expect(f.filter(x => x.k).map(x => x.k === 'H' ? x.words : `${x.k}${x.n}`)).toEqual([['Lucy', 'Hey Lucy'], 'A3200', 'F0', 'A640'])
    expect(connected).toBe(1)
    expect(s.sentMs).toBe(120)
    // a sentence, said and committed
    appendFileSync(CTL, JSON.stringify({ t: 'partial', lang: 'fa', words: [{ w: 'سلام', s: 0.1, e: 0.5 }] }) + '\n')
    appendFileSync(CTL, JSON.stringify({ t: 'heard', s: 2 }) + '\n')
    // the finalize sent before it was ready was answered first, with nothing in it
    expect(got[0]).toEqual({ tokens: [{ text: '<fin>', is_final: true }], total_audio_proc_ms: 0 })
    expect(await until(() => got.length >= 2)).toBe(true)
    expect(got[1]).toEqual({ tokens: [{ text: ' سلام', start_ms: 100, end_ms: 500, is_final: false, speaker: '1', language: 'fa' }], total_audio_proc_ms: 500 })
    s.setTerms(['Lucie'])
    s.finalize()
    expect(await until(() => done.length === 2)).toBe(true)
    expect(done).toEqual([[], [{ speaker: '1', text: 'سلام', language: 'fa' }]])
    expect(got.at(-1)!.total_audio_proc_ms).toBe(2000)
    expect(frames(LOG).filter(x => x.k === 'H').at(-1).words).toEqual(['Lucie'])
    s.close()
    expect(await until(() => frames(LOG).some(x => x.end))).toBe(true)
  })

  test('without its models it stops for good and says why', async () => {
    let fatal = ''
    const statuses: string[] = []
    const s = new TinyAsrStream({ bin: FAKE, models: MODELS, languages: ['en'], args: ['--fail', '--log', join(TMP, 'b.log')] }, { connected: () => {}, status: x => { statuses.push(x) }, fatal: x => { fatal = x }, message: () => {} })
    s.send(new Uint8Array(320))
    expect(await until(() => !!fatal)).toBe(true)
    expect(fatal).toContain('the models did not load')
    expect(statuses.join('\n')).not.toContain('starting again')
    s.close()
  })

  test('a program that is not there stops it at once', () => {
    let fatal = ''
    const s = new TinyAsrStream({ bin: join(TMP, 'nope'), models: MODELS, languages: ['en'], args: [] }, { connected: () => {}, status: () => {}, fatal: x => { fatal = x }, message: () => {} })
    s.send(new Uint8Array(320))
    expect(fatal).toContain('tinyasr could not start')
  })
})

// --- end to end ---
const LINKS = join(TMP, 'live-links.json'), CALLS = join(TMP, 'calls'), PROMPTS = join(TMP, 'prompts.jsonl')
const LOG = join(TMP, 'e2e.log'), CTL = join(TMP, 'e2e.ctl')
const UUID = '7f1c2a9e-0000-4000-8000-0000000000aa', DEV = 'device-tiny-aaaaaaaaaaaaaaaa'
const STUB = join(TMP, 'claude')
writeFileSync(STUB, `#!${process.execPath}
const a = process.argv.slice(2), p = a[a.indexOf('-p') + 1]
require('fs').appendFileSync(${JSON.stringify(PROMPTS)}, JSON.stringify({ prompt: p }) + '\\n')
const emit = o => process.stdout.write(JSON.stringify(o) + '\\n')
emit({ type: 'system', subtype: 'init', session_id: 'sess-1' })
emit({ type: 'assistant', message: { content: [{ type: 'text', text: 'Answer one.' }] } }); emit({ type: 'result', session_id: 'sess-1', result: 'Answer one.' })
`)
chmodSync(STUB, 0o755)
let sonioxBytes = 0, sonioxSock: ServerWebSocket<unknown> | null = null
const soniox = Bun.serve({
  port: 0, hostname: '127.0.0.1',
  fetch(req, srv) { return srv.upgrade(req) ? undefined : new Response('no', { status: 400 }) },
  websocket: { open(ws) { sonioxSock = ws }, message(_ws, m) { if (typeof m !== 'string') sonioxBytes += m.byteLength } },
})
type Client = { ws: WebSocket; got: any[]; wait: (pred: (m: any) => boolean, ms?: number) => Promise<any> }
let port = 0
async function client(): Promise<Client> {
  const ws = new WebSocket(`ws://127.0.0.1:${port}/ws`)
  const got: any[] = []
  const waiters: { pred: (m: any) => boolean; res: (m: any) => void }[] = []
  ws.onmessage = e => {
    if (typeof e.data !== 'string') return
    const m = JSON.parse(e.data); got.push(m)
    for (const w of [...waiters]) if (w.pred(m)) { waiters.splice(waiters.indexOf(w), 1); w.res(m) }
  }
  const wait = (pred: (m: any) => boolean, t = 8000) => new Promise<any>((res, rej) => {
    const hit = got.find(pred); if (hit) return res(hit)
    waiters.push({ pred, res }); setTimeout(() => rej(new Error(`timed out; got ${JSON.stringify(got.map(m => m.type))}`)), t)
  })
  await new Promise(r => (ws.onopen = r))
  ws.send(JSON.stringify({ type: 'auth', uuid: UUID, device: DEV }))
  return { ws, got, wait }
}
const prompts = () => existsSync(PROMPTS) ? readFileSync(PROMPTS, 'utf8').trim().split('\n').map(l => JSON.parse(l)) : []

let server: ChildProcess
beforeAll(async () => {
  writeFileSync(LINKS, JSON.stringify({ [UUID]: { key: 'chat:topic', cwd: TMP, created: new Date().toISOString(), permission: ['--permission-mode', 'auto'] } }))
  server = spawn(process.execPath, ['run', join(import.meta.dir, '..', 'live', 'server.ts')], {
    env: { ...process.env, LIVE_PORT: '0', LIVE_TTS: 'off', LIVE_LINKS_FILE: LINKS, LIVE_CALLS_DIR: CALLS, CLAUDE_BIN: STUB, LIVE_QUIET_MS: '150', LIVE_MAX_WAIT_MS: '1500',
      SONIOX_API_KEY: 'test-key', LIVE_SONIOX_URL: `ws://127.0.0.1:${soniox.port}`, LIVE_STT: 'tinyasr', LIVE_TINYASR_BIN: FAKE, LIVE_TINYASR_MODELS: MODELS,
      FAKE_LOG: LOG, FAKE_CTL: CTL, OPENROUTER_API_KEY: '', LIVE_KWS_DIR: join(TMP, 'no-kws') },
    stdio: ['ignore', 'pipe', 'pipe'],
  })
  port = await new Promise<number>((res, rej) => {
    let buf = ''
    server.stdout!.on('data', d => { buf += d; const m = buf.match(/127\.0\.0\.1:(\d+)/); if (m) res(Number(m[1])) })
    setTimeout(() => rej(new Error(`server did not start: ${buf}`)), 10000)
  })
})
afterAll(() => { server?.kill('SIGKILL'); soniox.stop(true) })

describe('a call heard with tinyasr (LIVE_STT=tinyasr)', () => {
  let A: Client
  test('the page is told tinyasr hears it, and that Soniox could', async () => {
    A = await client()
    expect(await A.wait(m => m.type === 'ready')).toMatchObject({ stt: 'tinyasr', engines: ['soniox', 'tinyasr'] })
  })

  test('the mic goes to the helper, not to Soniox; it is told the wake words and languages', async () => {
    A.ws.send(new Uint8Array(3200))
    expect(await until(() => frames(LOG).some(f => f.k === 'A'))).toBe(true)
    const f = frames(LOG)
    expect(f[0].args.slice(0, 4)).toEqual(['--models', MODELS, '--langs', 'en,fa'])
    expect(f[0].args).toContain('--low-cpu')
    expect(f.find(x => x.k === 'H').words).toEqual(['Lucy', 'Hey Lucy', 'Lucie', 'Hey Lucie', 'لوسی'])
    expect(f.filter(x => x.k === 'A').reduce((n, x) => n + x.n, 0)).toBe(3200)
    expect(sonioxBytes).toBe(0)
  })

  test('a sentence said with the button held goes to Claude when it is let go; the one voice is you', async () => {
    A.ws.send(JSON.stringify({ type: 'hold', on: true }))
    appendFileSync(CTL, JSON.stringify({ t: 'partial', lang: 'en', words: [{ w: 'What', s: 0.1, e: 0.3 }, { w: 'time', s: 0.35, e: 0.6 }, { w: 'is', s: 0.65, e: 0.7 }, { w: 'it?', s: 0.75, e: 1.0 }] }) + '\n')
    expect((await A.wait(m => m.type === 'live' && m.turns.length)).turns[0]).toMatchObject({ speaker: '1', text: 'What time is it?', role: 'me' })
    await Bun.sleep(100)
    A.ws.send(JSON.stringify({ type: 'hold', on: false }))
    expect(await until(() => frames(LOG).some(f => f.k === 'F'))).toBe(true)
    expect((await A.wait(m => m.type === 'lines')).lines[0]).toMatchObject({ speaker: '1', role: 'me', text: 'What time is it?' })
    await A.wait(m => m.type === 'bot')
    expect(prompts()[0].prompt).toBe('What time is it?')
  })

  test('switched to Soniox from the page: kept for the next call, and the audio goes there', async () => {
    A.ws.send(JSON.stringify({ type: 'engine', name: 'soniox' }))
    expect(await A.wait(m => m.type === 'engine')).toEqual({ type: 'engine', name: 'soniox', engines: ['soniox', 'tinyasr'] })
    expect(await until(() => frames(LOG).some(f => f.end))).toBe(true)   // the helper was let go
    A.ws.send(new Uint8Array(640))
    expect(await until(() => sonioxBytes === 640)).toBe(true)
    expect(JSON.parse(readFileSync(join(TMP, 'live-prefs.json'), 'utf8'))[`link:${UUID}`].stt).toBe('soniox')
    A.ws.close(); await until(() => !sonioxSock || sonioxSock.readyState !== 1)
    const B = await client()
    expect(await B.wait(m => m.type === 'ready')).toMatchObject({ stt: 'soniox' })
    // one not set up is refused, and nothing changes
    B.got.length = 0
    B.ws.send(JSON.stringify({ type: 'engine', name: 'whisper' }))
    expect(await B.wait(m => m.type === 'engine')).toMatchObject({ name: 'soniox', error: 'whisper is not set up on this server' })
    // and back
    B.ws.send(JSON.stringify({ type: 'engine', name: 'tinyasr' }))
    expect(await B.wait(m => m.type === 'engine' && !m.error)).toMatchObject({ name: 'tinyasr' })
    const before = frames(LOG).filter(f => f.args).length
    B.ws.send(new Uint8Array(640))
    expect(await until(() => frames(LOG).filter(f => f.args).length === before + 1)).toBe(true)
    B.ws.close()
  })
})
