// live/tinyasr.ts — the live call's hearing on this server, with tinyasr (no cloud).
//
// The other engine beside Soniox (live/soniox.ts), chosen with LIVE_STT or on the page.
// It runs live/tinyasr (xesious-tinyasr, a small Rust program around
// github.com/dkaraush/tinyasr) as a separate process, one per call: the call's audio
// goes to it over stdin, and its words come back as JSON lines. They are handed on
// in Soniox's shape, so the call (TokenTracker, wake words, sending) is the same for both.
//
// What it does not do that Soniox does: tell people apart (every word is speaker "1",
// so everyone is "you"), and more than one language in a sentence (each finished
// sentence is in one language, picked by tinylid).

import type { Hearing, HearingHandlers, SonioxMessage, Token } from './soniox'

export type TinyAsrConfig = {
  bin: string
  models: string
  languages: string[]
  // e.g. ['--threads', '2', '--beam', '1', '--low-cpu']
  args: string[]
  terms?: string[]
}

type Word = { w: string; s: number; e: number; j?: boolean }
export type Line =
  | { t: 'ready'; langs: string[]; lang: string; lid: boolean }
  | { t: 'partial'; lang: string; words: Word[] }
  | { t: 'commit'; lang: string; words: Word[]; lid?: number; redone?: boolean }
  | { t: 'fin' }
  | { t: 'heard'; s: number }
  | { t: 'error'; msg: string; fatal?: boolean }

const MAX_QUEUED_BYTES = 16000 * 2 * 15   // 15 s of audio while it starts again

// A frame on its stdin: [kind][length u32 LE][payload].
export function frame(kind: 'A' | 'F' | 'H', payload: Uint8Array = new Uint8Array(0)): Uint8Array {
  const f = new Uint8Array(5 + payload.byteLength)
  f[0] = kind.charCodeAt(0)
  new DataView(f.buffer).setUint32(1, payload.byteLength, true)
  f.set(payload, 5)
  return f
}

// Its words as Soniox tokens: a space before each word unless it joins the one before.
export function tokens(words: Word[], lang: string, final: boolean): Token[] {
  return words.map(w => ({ text: (w.j ? '' : ' ') + w.w, start_ms: Math.round(w.s * 1000), end_ms: Math.round(w.e * 1000), is_final: final, speaker: '1', language: lang }))
}

// Its lines as the messages the call is made of, whichever runs it: the helper here, or
// the app on the phone (live/phoneasr.ts). `ready` and `error` are left to who runs it.
export class LineReader {
  private heardMs = 0
  private partial: Token[] = []
  private lagSaid = 0
  // sentMs: how much audio it has been given. slow: said when it falls behind that.
  constructor(private h: HearingHandlers, private sentMs: () => number, private slow: (s: string) => string) {}
  reset(): void { this.heardMs = 0; this.partial = [] }
  private msg(toks: Token[]): SonioxMessage { return { tokens: toks, total_audio_proc_ms: Math.max(this.heardMs, ...toks.map(t => t.end_ms ?? 0)) } }

  line(l: Line): void {
    switch (l.t) {
      case 'heard': {
        this.heardMs = Math.round(l.s * 1000)
        // Falling behind the call (what it runs on is busy): said once per 10 s of lag.
        const lag = this.sentMs() - this.heardMs
        if (lag > 5000 && Date.now() - this.lagSaid > 10_000) { this.lagSaid = Date.now(); this.h.status(this.slow((lag / 1000).toFixed(1))) }
        return
      }
      case 'partial':
        this.partial = tokens(l.words, l.lang, false)
        this.h.message(this.msg(this.partial))
        return
      case 'commit': {
        const done = tokens(l.words, l.lang, true)
        const end = done.length ? done[done.length - 1].end_ms! : 0
        // What it still has open after this sentence stays on screen until its next partial.
        this.partial = this.partial.filter(t => (t.start_ms ?? 0) >= end)
        this.h.message(this.msg([...done, ...this.partial]))
        return
      }
      case 'fin':
        this.partial = []
        this.h.message(this.msg([{ text: '<fin>', is_final: true }]))
        return
    }
  }
}

export class TinyAsrStream implements Hearing {
  private proc: ReturnType<typeof Bun.spawn> | null = null
  private ready = false
  private closed = false
  private queue: (Uint8Array | 'F')[] = []
  private queued = 0
  private starts = 0
  private backoff = 1000
  private sentBytes = 0
  private reader: LineReader
  get sentMs(): number { return Math.round(this.sentBytes / 32) }

  constructor(private c: TinyAsrConfig, private h: HearingHandlers) {
    this.reader = new LineReader(h, () => this.sentMs, s => `tinyasr is ${s} s behind the call`)
  }

  setTerms(terms: string[]): void {
    this.c = { ...this.c, terms }
    if (this.proc && !this.closed) this.write(frame('H', new TextEncoder().encode(terms.join('\n'))))
  }

  send(pcm: Uint8Array): void {
    if (this.closed) return
    if (!this.proc) this.start()
    if (this.ready) { this.write(frame('A', pcm)); this.sentBytes += pcm.byteLength; return }
    this.queue.push(pcm); this.queued += pcm.byteLength
    while (this.queued > MAX_QUEUED_BYTES && this.queue.length) { const old = this.queue.shift()!; if (old !== 'F') this.queued -= old.byteLength }
  }
  finalize(): void {
    if (this.closed || !this.proc) return
    if (this.ready) this.write(frame('F'))
    else this.queue.push('F')   // in order after the audio before it
  }
  close(): void {
    this.closed = true
    const p = this.proc
    this.proc = null
    if (!p) return
    try { (p.stdin as import('bun').FileSink).end() } catch {}
    // It ends by itself when its stdin closes; this is in case it doesn't.
    setTimeout(() => { try { p.kill() } catch {} }, 2000).unref?.()
  }

  private write(b: Uint8Array): void {
    try { const s = this.proc!.stdin as import('bun').FileSink; s.write(b); s.flush() } catch {}
  }

  private start(): void {
    let p: ReturnType<typeof Bun.spawn>
    try {
      p = Bun.spawn([this.c.bin, '--models', this.c.models, '--langs', this.c.languages.join(','), ...this.c.args], { stdin: 'pipe', stdout: 'pipe', stderr: 'pipe' })
    } catch (e) {
      this.closed = true
      this.h.fatal(`tinyasr could not start (${this.c.bin}): ${e instanceof Error ? e.message : e}`)
      return
    }
    this.proc = p; this.ready = false; this.sentBytes = 0; this.reader.reset()
    if (this.c.terms?.length) this.write(frame('H', new TextEncoder().encode(this.c.terms.join('\n'))))
    let lastError = ''
    void this.read(p, line => {
      if (line.t === 'error') lastError = line.msg
      this.line(line)
    })
    void new Response(p.stderr as ReadableStream).text().then(t => { if (t.trim()) lastError ||= t.trim().split('\n').pop()! })
    void p.exited.then(code => {
      if (this.proc !== p) return   // closed, or already replaced
      this.proc = null; this.ready = false
      if (this.closed) return
      const why = `tinyasr stopped (exit ${code}${lastError ? `: ${lastError}` : ''})`
      // It never got going: the models are missing, or the program is broken. Trying again won't help.
      if (!this.starts && (code === 2 || code === 127)) { this.closed = true; this.h.fatal(why); return }
      this.h.status(`${why}, starting again in ${this.backoff / 1000} s`)
      const wait = this.backoff
      this.backoff = Math.min(this.backoff * 2, 30_000)
      setTimeout(() => { if (!this.closed && !this.proc) this.start() }, wait)
    })
  }

  private async read(p: ReturnType<typeof Bun.spawn>, on: (l: Line) => void): Promise<void> {
    const r = (p.stdout as ReadableStream<Uint8Array>).getReader()
    const dec = new TextDecoder()
    let buf = ''
    for (;;) {
      let chunk: Uint8Array | undefined
      try { const c = await r.read(); if (c.done) return; chunk = c.value } catch { return }
      buf += dec.decode(chunk, { stream: true })
      let i: number
      while ((i = buf.indexOf('\n')) >= 0) {
        const s = buf.slice(0, i); buf = buf.slice(i + 1)
        if (!s.trim()) continue
        let l: Line
        try { l = JSON.parse(s) } catch { continue }
        if (this.proc === p) on(l)
      }
    }
  }

  private line(l: Line): void {
    if (l.t === 'ready') {
      this.ready = true; this.starts++; this.backoff = 1000
      this.h.connected(this.starts)
      for (const q of this.queue) {
        if (q === 'F') this.write(frame('F'))
        else { this.write(frame('A', q)); this.sentBytes += q.byteLength }
      }
      this.queue = []; this.queued = 0
    } else if (l.t === 'error') this.h.status(`tinyasr: ${l.msg}`)
    else this.reader.line(l)
  }
}
