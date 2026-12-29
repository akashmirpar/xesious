// live/phoneasr.ts — the call heard on the caller's own phone, by the Android app.
//
// The app has the same tinyasr built in (android/, live/tinyasr/src/phone.rs). The mic's
// audio never comes here: the page hands it to the app, and passes the app's lines on
// ({type:'asr', text}: the same JSON lines the helper prints) with what a server that
// hears the audio would have measured itself ({type:'voice', …}: is anyone speaking).
// This side tells the page what to do with {type:'asr', op}:
//   start  the languages and the words to expect; the app begins afresh, from 0 ms
//   end    end the piece now (a finalize); {"t":"fin"} comes back after its words
//   terms  other words to expect
//   stop   another engine hears the call after all
// Nothing is recorded for such a call but its trace: there is no audio here to keep.

import type { Hearing, HearingHandlers } from './soniox'
import { LineReader, type Line } from './tinyasr'

export type PhoneConfig = { languages: string[]; terms?: string[] }
export type Voice = { speaking: boolean; quiet?: number; floor?: number }

const SLOW_START_MS = 20_000
// The page says how it goes at least every second while the mic is on: without a word
// for longer than this, nobody is speaking as far as we know.
const VOICE_STALE_MS = 3000

const num = (v: unknown): v is number => typeof v === 'number' && Number.isFinite(v) && v >= 0

// One line from the page, if it is one: it comes from a phone, not from our own program.
export function parseLine(s: string): Line | null {
  let l: any
  try { l = JSON.parse(s) } catch { return null }
  switch (l?.t) {
    case 'ready': case 'fin': return l
    case 'heard': return num(l.s) ? { t: 'heard', s: l.s } : null
    case 'error': return { t: 'error', msg: String(l.msg ?? '').slice(0, 300), fatal: l.fatal === true }
    case 'partial': case 'commit': {
      if (!Array.isArray(l.words) || l.words.length > 2000) return null
      const words = []
      for (const w of l.words) {
        if (typeof w?.w !== 'string' || !num(w.s) || !num(w.e)) return null
        words.push({ w: w.w.slice(0, 100), s: w.s, e: w.e, j: w.j === true })
      }
      return { t: l.t, lang: String(l.lang ?? '').slice(0, 10), words }
    }
  }
  return null
}

export class PhoneStream implements Hearing {
  private reader: LineReader
  private closed = false
  private starts = 0
  private slow?: ReturnType<typeof setTimeout>
  private at = 0          // how far into its audio the phone is, and when it said so
  private saidAt = 0
  private running = false  // the mic is on: its audio goes on by itself
  private speakingNow = false

  constructor(private c: PhoneConfig, private h: HearingHandlers, private tell: (m: Record<string, unknown>) => void) {
    this.reader = new LineReader(h, () => this.sentMs, s => `the phone's hearing is ${s} s behind the call`)
  }

  start(): void {
    this.tell({ op: 'start', languages: this.c.languages, terms: this.c.terms ?? [] })
    this.slow = setTimeout(() => this.h.status('the hearing on this phone has not started yet'), SLOW_START_MS)
  }

  // Where the audio is by now: it runs at the speed of time, so what the page has not said
  // yet (at most a second) is counted in.
  get sentMs(): number { return Math.round(this.at + (this.running ? Math.min(1000, Date.now() - this.saidAt) : 0)) }
  speaking(): boolean { return this.speakingNow && Date.now() - this.saidAt < VOICE_STALE_MS }

  // on: false when the mic has gone off (nobody is speaking then, and the audio stands still).
  voice(m: { speaking?: unknown; on?: unknown; ms?: unknown; quiet?: unknown; floor?: unknown }): Voice {
    if (num(m.ms)) { this.at = m.ms; this.saidAt = Date.now() }
    this.running = m.on !== false
    this.speakingNow = m.speaking === true
    return { speaking: this.speakingNow, ...(num(m.quiet) ? { quiet: Math.round(m.quiet) } : {}), ...(num(m.floor) ? { floor: Math.round(m.floor) } : {}) }
  }

  lines(text: string): void {
    for (const s of text.split('\n')) {
      if (this.closed || !s.trim()) continue
      const l = parseLine(s)
      if (!l) continue
      if (l.t === 'ready') { clearTimeout(this.slow); this.reader.reset(); this.h.connected(++this.starts) }
      else if (l.t === 'error') { clearTimeout(this.slow); if (l.fatal) { this.closed = true; this.h.fatal(l.msg) } else this.h.status(l.msg) }
      else this.reader.line(l)
    }
  }

  send(): void {}   // the audio stays on the phone
  finalize(): void { if (!this.closed) this.tell({ op: 'end' }) }
  setTerms(terms: string[]): void { this.c = { ...this.c, terms }; if (!this.closed) this.tell({ op: 'terms', terms }) }
  close(): void { clearTimeout(this.slow); if (!this.closed) this.tell({ op: 'stop' }); this.closed = true }
}
