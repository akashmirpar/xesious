// Signing the server's Claude Code in again without a terminal: `claude auth login`
// runs on a pseudo-terminal (util-linux `script`), its sign-in link goes to the person
// in Telegram, and the code claude.ai shows after the sign-in is typed back into it.
// Until the code comes, nothing changes: the old sign-in stays as it was (a wrong code
// leaves it too). One sign-in at a time; a new one ends the one waiting.
import { spawn, type ChildProcess } from 'node:child_process'

export type LoginStatus = { loggedIn: boolean; email?: string; expiresAt?: string; subscription?: string; method?: string }
export type Who = { user: number; chat: number; thread?: number }

// What a run says when the CLI has no working sign-in.
export const LOGGED_OUT = /please run \/login|run `?claude (auth )?login|not logged in|oauth token (has )?expired|invalid api key|authentication_error|invalid bearer token|token (has been|was) revoked/i
// The code claude.ai shows: one token, no spaces (it may carry "#" and the state).
export const looksLikeCode = (t: string): boolean => /^[A-Za-z0-9_\-.~#]{16,600}$/.test(t.trim())

const URL_RE = /https:\/\/[^\s\x07\x1b"'<>]*(?:oauth|authorize)[^\s\x07\x1b"'<>]*/
// The terminal's escapes (colours, cursor moves, OSC 8 links) out of what it printed.
export const plain = (s: string): string =>
  s.replace(/\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)/g, '').replace(/\x1b\[[0-9;?]*[ -/]*[@-~]/g, '').replace(/\x1b[()][A-Za-z0-9]/g, '').replace(/\r/g, '')
const shq = (s: string) => `'${s.replace(/'/g, `'\\''`)}'`
const lastLine = (s: string) => plain(s).split('\n').map(l => l.trim()).filter(Boolean).pop() ?? ''

export class ClaudeLogin {
  private child?: ChildProcess
  private out = ''
  private who?: Who
  private timer?: ReturnType<typeof setTimeout>
  private onExit?: (code: number | null) => void

  constructor(private bin: string, private o: { waitMs?: number; linkMs?: number; answerMs?: number; env?: Record<string, string> } = {}) {}

  /** A sign-in is waiting for this person's code (in this chat, if given). */
  waitingFor(user: number, chat?: number): boolean {
    return !!this.child && this.who?.user === user && (chat === undefined || this.who.chat === chat)
  }
  get waiting(): Who | undefined { return this.child ? this.who : undefined }

  /** Starts a sign-in: its link, or why there is none. */
  start(who: Who): Promise<{ url: string } | { error: string }> {
    this.cancel()
    this.out = ''
    this.who = who
    let child: ChildProcess
    try {
      child = spawn('script', ['-qfec', `${shq(this.bin)} auth login`, '/dev/null'], {
        env: { ...process.env, ...this.o.env, BROWSER: '/bin/false', NO_COLOR: '1' },
        stdio: ['pipe', 'pipe', 'pipe'],
      })
    } catch (e) { return Promise.resolve({ error: `could not start it: ${e}` }) }
    this.child = child
    const keep = (d: Buffer) => { this.out = (this.out + d.toString('utf8')).slice(-20_000) }
    child.stdout!.on('data', keep); child.stderr!.on('data', keep)
    child.on('exit', code => {
      if (this.child === child) { this.child = undefined; clearTimeout(this.timer) }
      const f = this.onExit; this.onExit = undefined; f?.(code)
    })
    return new Promise(res => {
      let settled = false
      const settle = (r: { url: string } | { error: string }) => { if (settled) return; settled = true; clearTimeout(t); res(r) }
      const t = setTimeout(() => { settle({ error: `no sign-in link within ${Math.round((this.o.linkMs ?? 30_000) / 1000)} s` }); this.cancel() }, this.o.linkMs ?? 30_000)
      const look = () => {
        const m = plain(this.out).match(URL_RE)
        if (!m) return
        child.stdout!.off('data', look)
        // How long it waits for the code.
        this.timer = setTimeout(() => this.cancel(), this.o.waitMs ?? 10 * 60_000)
        settle({ url: m[0] })
      }
      child.stdout!.on('data', look)
      child.on('error', e => settle({ error: `could not start it: ${e.message}` }))
      child.on('exit', code => settle({ error: lastLine(this.out) || `it ended (exit ${code})` }))
    })
  }

  /** Types the code in. ok: signed in (the CLI said so by its exit). */
  submit(code: string): Promise<{ ok: boolean; error?: string }> {
    const child = this.child
    if (!child) return Promise.resolve({ ok: false, error: 'no sign-in is waiting (it lasts 10 minutes): send /login again' })
    clearTimeout(this.timer)
    const mark = this.out.length
    return new Promise(res => {
      const t = setTimeout(() => { this.onExit = undefined; this.cancel(); res({ ok: false, error: 'the sign-in did not finish within a minute' }) }, this.o.answerMs ?? 60_000)
      this.onExit = exit => {
        clearTimeout(t)
        if (exit === 0) return res({ ok: true })
        const said = plain(this.out.slice(mark)).split('\n').map(l => l.trim()).filter(Boolean)
        const why = said.find(l => /couldn'?t|error|fail|invalid|not accepted|expired/i.test(l)) ?? said.pop()
        res({ ok: false, error: (why ?? `it ended (exit ${exit})`).replace(/^couldn'?t log in:\s*/i, '').slice(0, 300) })
      }
      child.stdin!.write(code.trim() + '\r')
    })
  }

  /** Ends a waiting sign-in; the old sign-in stays as it was. */
  cancel(): void {
    clearTimeout(this.timer)
    const c = this.child
    this.child = undefined
    if (c && c.exitCode === null) { try { c.kill('SIGTERM') } catch {} }
  }

  /** What the CLI says about its sign-in now. */
  status(): Promise<LoginStatus | undefined> {
    return new Promise(res => {
      let out = ''
      let c: ChildProcess
      try { c = spawn(this.bin, ['auth', 'status', '--json'], { env: { ...process.env, ...this.o.env }, stdio: ['ignore', 'pipe', 'ignore'] }) } catch { return res(undefined) }
      const t = setTimeout(() => { try { c.kill() } catch {}; res(undefined) }, 20_000)
      c.stdout!.on('data', d => { out += d })
      c.on('error', () => { clearTimeout(t); res(undefined) })
      c.on('exit', () => {
        clearTimeout(t)
        try {
          const j = JSON.parse(out)
          res({ loggedIn: !!j.loggedIn, email: j.email || undefined, expiresAt: j.loginExpiresAt || undefined, subscription: j.subscriptionType || undefined, method: j.authMethod || undefined })
        } catch { res(undefined) }
      })
    })
  }
}
