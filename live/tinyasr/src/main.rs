// xesious-tinyasr: the live call's hearing with tinyasr, on this server (no cloud), for
// live/server.ts (live/tinyasr.ts starts it). GPL-3.0-or-later, as tinyasr is.
//
// tinyasr recognizes in ONE language per session. A call mixes English and Farsi, so
// one live session runs in the language heard last; each finished sentence goes through
// tinylid (language identification), and one in the other language is decoded again in
// that language (the whole sentence, with full context) and the live session goes on in
// it from there.
//
// stdin, frames of [kind: u8][length: u32 LE][payload]:
//   'A'  audio: 16 kHz mono s16le
//   'F'  end the open sentence now (the server heard enough quiet)
//   'H'  words to listen for (the wake words): UTF-8, one per line
// stdout, one JSON object a line (times in s from the start of the audio):
//   {"t":"ready","langs":["en","fa"],"lang":"en"}
//   {"t":"partial","lang":"en","words":[{"w":"Hello,","s":0.52,"e":0.9,"j":false}]}  replaces the last partial
//   {"t":"commit","lang":"fa","words":[...],"lid":0.93,"redone":true}  a finished sentence
//   {"t":"fin"}     after 'F': what was open has been committed
//   {"t":"heard","s":12.3}   about every second: how much audio has been heard
//   {"t":"error","msg":"..."}
//
// --bench <file.wav>: the same, from a 16 kHz mono WAV as fast as it goes, and how fast that was.

use std::io::{self, BufWriter, Read, Write};
use std::time::Instant;
use tinyasr::{Event, Models, Options, Session, Word, lid};

const SR: usize = 16_000;

fn esc(s: &str) -> String {
    let mut o = String::with_capacity(s.len() + 2);
    o.push('"');
    for c in s.chars() {
        match c {
            '"' => o.push_str("\\\""),
            '\\' => o.push_str("\\\\"),
            '\n' => o.push_str("\\n"),
            '\r' => o.push_str("\\r"),
            '\t' => o.push_str("\\t"),
            c if (c as u32) < 0x20 => o.push_str(&format!("\\u{:04x}", c as u32)),
            c => o.push(c),
        }
    }
    o.push('"');
    o
}

fn words_json(ws: &[Word], base: f64) -> String {
    let items: Vec<String> = ws
        .iter()
        .map(|w| format!("{{\"w\":{},\"s\":{:.2},\"e\":{:.2},\"j\":{}}}", esc(&w.text), w.start as f64 + base, w.end as f64 + base, w.join))
        .collect();
    format!("[{}]", items.join(","))
}

struct Out<W: Write> {
    w: BufWriter<W>,
}
impl<W: Write> Out<W> {
    fn line(&mut self, s: &str) {
        let _ = self.w.write_all(s.as_bytes());
        let _ = self.w.write_all(b"\n");
        let _ = self.w.flush();
    }
}

struct Hearing<'m, W: Write> {
    m: &'m Models,
    lid: Option<&'m lid::Model>,
    langs: Vec<String>,
    cur: usize,
    s: Session<'m>,
    base: f64,         // where the session started, s from the start of the audio
    audio: Vec<f32>,   // the audio from `kept` on (for tinylid and decoding a sentence again)
    kept: usize,       // samples dropped from the front of `audio`
    total: usize,      // samples heard
    hot: Vec<String>,
    out: Out<W>,
    t0: Instant,
    said_at: usize,
}

// How hard it works: the beam of its full-context passes (1: greedy, fastest), and low_cpu
// (its end-of-turn head once a pause, re-decodes spaced out).
static BEAM: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
static LOW_CPU: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

fn new_session<'m>(m: &'m Models, lang: &str, hot: &[String], t0: Instant) -> Result<Session<'m>, String> {
    let clock: Box<dyn Fn() -> f64> = Box::new(move || t0.elapsed().as_secs_f64());
    let beam = BEAM.load(std::sync::atomic::Ordering::Relaxed);
    let low_cpu = LOW_CPU.load(std::sync::atomic::Ordering::Relaxed);
    let d = Options::default();
    let mut s = Session::new(m, lang, Options { clock: Some(clock), beam: if beam == 0 { d.beam } else { beam }, low_cpu, ..d })?;
    if !hot.is_empty() {
        let p: Vec<&str> = hot.iter().map(|h| h.as_str()).collect();
        s.set_context_phrases(&p, 0.0);
    }
    Ok(s)
}

impl<'m, W: Write> Hearing<'m, W> {
    fn push(&mut self, pcm: &[f32]) {
        self.audio.extend_from_slice(pcm);
        self.total += pcm.len();
        let ev = self.s.push(pcm);
        self.events(ev);
        // keep the last minute: a sentence is decoded again from it
        if self.audio.len() > 90 * SR {
            let cut = self.audio.len() - 60 * SR;
            self.audio.drain(..cut);
            self.kept += cut;
        }
        if self.total - self.said_at >= SR {
            self.said_at = self.total;
            self.out.line(&format!("{{\"t\":\"heard\",\"s\":{:.2}}}", self.total as f64 / SR as f64));
        }
    }

    fn finish(&mut self) {
        let ev = self.s.finish();
        self.events(ev);
        let lang = self.langs[self.cur].clone();
        self.restart(&lang, self.total);
        self.out.line("{\"t\":\"fin\"}");
    }

    // A new live session in `lang`, from sample `from` on (the audio after it is heard again).
    fn restart(&mut self, lang: &str, from: usize) {
        match new_session(self.m, lang, &self.hot, self.t0) {
            Ok(s) => {
                self.s = s;
                self.base = from as f64 / SR as f64;
                let i = from.saturating_sub(self.kept).min(self.audio.len());
                let rest = self.audio[i..].to_vec();
                if !rest.is_empty() {
                    let ev = self.s.push(&rest);
                    self.events(ev);
                }
            }
            Err(e) => self.out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&e))),
        }
    }

    fn slice(&self, s: f64, e: f64) -> &[f32] {
        let a = ((s.max(0.0) * SR as f64) as usize).saturating_sub(self.kept).min(self.audio.len());
        let b = ((e * SR as f64) as usize).saturating_sub(self.kept).clamp(a, self.audio.len());
        &self.audio[a..b]
    }

    fn events(&mut self, ev: Vec<Event>) {
        for e in ev {
            match e {
                Event::Partial { open, tail } => {
                    let mut ws = open;
                    ws.extend(tail);
                    let j = words_json(&ws, self.base);
                    self.out.line(&format!("{{\"t\":\"partial\",\"lang\":{},\"words\":{}}}", esc(&self.langs[self.cur]), j));
                }
                Event::Commit(ws) => self.commit(ws),
                Event::Replace(_) => {}   // only with tinypar, which is not loaded
                Event::Eou { .. } => {}
            }
        }
    }

    fn commit(&mut self, ws: Vec<Word>) {
        if ws.is_empty() {
            return;
        }
        let (s0, e1) = (ws[0].start as f64 + self.base, ws[ws.len() - 1].end as f64 + self.base);
        let cur = self.langs[self.cur].clone();
        // Which language was it said in?
        let mut heard = (cur.clone(), 1.0f32);
        if self.langs.len() > 1 {
            if let Some(l) = self.lid {
                let cands: Vec<&str> = self.langs.iter().map(|s| s.as_str()).collect();
                if let Some((lang, p)) = l.detect(self.slice(s0 - 0.25, e1 + 0.25), &cands) {
                    heard = (lang, p);
                }
            }
        }
        let other = self.langs.iter().position(|l| l.eq_ignore_ascii_case(&heard.0)).filter(|&k| k != self.cur && heard.1 >= 0.6);
        if let Some(k) = other {
            // Said in the other language: the sentence again, in it, and the live session goes on in it.
            let lang = self.langs[k].clone();
            let from = s0 - 0.3;
            let audio = self.slice(from, e1 + 0.3).to_vec();
            match tinyasr::Transcription::new(self.m, &lang, BEAM.load(std::sync::atomic::Ordering::Relaxed)) {
                Ok(mut f) => {
                    if !self.hot.is_empty() {
                        let p: Vec<&str> = self.hot.iter().map(|h| h.as_str()).collect();
                        f.set_context_phrases(&p, 0.0);
                    }
                    f.push(&audio);
                    f.finish();
                    let again: Vec<Word> = f.flatten().collect();
                    let j = words_json(&again, from.max(0.0));
                    self.out.line(&format!("{{\"t\":\"commit\",\"lang\":{},\"words\":{},\"lid\":{:.2},\"redone\":true}}", esc(&lang), j, heard.1));
                }
                Err(e) => {
                    self.out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&e)));
                    let j = words_json(&ws, self.base);
                    self.out.line(&format!("{{\"t\":\"commit\",\"lang\":{},\"words\":{},\"lid\":{:.2}}}", esc(&cur), j, heard.1));
                }
            }
            self.cur = k;
            let from = ((e1 + 0.05) * SR as f64) as usize;
            self.restart(&lang, from.min(self.total));
        } else {
            let j = words_json(&ws, self.base);
            self.out.line(&format!("{{\"t\":\"commit\",\"lang\":{},\"words\":{},\"lid\":{:.2}}}", esc(&cur), j, heard.1));
        }
    }
}

fn arg(args: &[String], name: &str) -> Option<String> {
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1)).cloned()
}

fn read_wav(path: &str) -> Result<Vec<f32>, String> {
    let b = std::fs::read(path).map_err(|e| format!("{path}: {e}"))?;
    if b.len() < 44 || &b[0..4] != b"RIFF" || &b[8..12] != b"WAVE" {
        return Err("not a WAV file".into());
    }
    let mut i = 12;
    while i + 8 <= b.len() {
        let id = &b[i..i + 4];
        let n = u32::from_le_bytes([b[i + 4], b[i + 5], b[i + 6], b[i + 7]]) as usize;
        if id == b"fmt " {
            let ch = u16::from_le_bytes([b[i + 10], b[i + 11]]);
            let rate = u32::from_le_bytes([b[i + 12], b[i + 13], b[i + 14], b[i + 15]]);
            let bits = u16::from_le_bytes([b[i + 22], b[i + 23]]);
            if ch != 1 || rate != 16_000 || bits != 16 {
                return Err(format!("need 16 kHz mono 16-bit, got {rate} Hz, {ch} channel(s), {bits} bits"));
            }
        }
        if id == b"data" {
            let d = &b[i + 8..(i + 8 + n).min(b.len())];
            return Ok(d.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]]) as f32 / 32768.0).collect());
        }
        i += 8 + n + (n & 1);
    }
    Err("no audio in the WAV file".into())
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dir = arg(&args, "--models").unwrap_or_else(|| "models".into());
    let asr = arg(&args, "--asr").unwrap_or_else(|| format!("{dir}/en-fa.tzf"));
    let langs: Vec<String> = arg(&args, "--langs").unwrap_or_else(|| "en,fa".into()).split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect();
    let threads: usize = arg(&args, "--threads").and_then(|t| t.parse().ok()).unwrap_or(2);
    let start = arg(&args, "--lang").unwrap_or_else(|| langs.first().cloned().unwrap_or_else(|| "en".into()));
    let hot: Vec<String> = arg(&args, "--hot").map(|h| h.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect()).unwrap_or_default();
    let mut out = Out { w: BufWriter::new(io::stdout()) };
    BEAM.store(arg(&args, "--beam").and_then(|b| b.parse().ok()).unwrap_or(0), std::sync::atomic::Ordering::Relaxed);
    LOW_CPU.store(args.iter().any(|a| a == "--low-cpu"), std::sync::atomic::Ordering::Relaxed);

    let mut m = match Models::load_file(&asr, format!("{dir}/silero_vad.onnx")) {
        Ok(m) => m,
        Err(e) => {
            out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&format!("the models did not load: {e}"))));
            std::process::exit(2);
        }
    };
    m.set_threads(threads);
    let m: &'static Models = Box::leak(Box::new(m));
    let lid: Option<&'static lid::Model> = match lid::Model::from_file(format!("{dir}/tinylid.bin")) {
        Ok(mut l) => {
            if let Ok(v) = std::fs::read(format!("{dir}/silero_vad.onnx")) {
                let _ = l.set_vad(&v);
            }
            Some(Box::leak(Box::new(l)))
        }
        Err(_) => None,
    };
    let have: Vec<String> = m.langs().iter().map(|s| s.to_string()).collect();
    let langs: Vec<String> = langs.into_iter().filter(|l| have.iter().any(|h| h.eq_ignore_ascii_case(l))).collect();
    if langs.is_empty() {
        out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&format!("none of those languages is in this model: it has {}", have.join(", ")))));
        std::process::exit(2);
    }
    let cur = langs.iter().position(|l| l.eq_ignore_ascii_case(&start)).unwrap_or(0);
    let t0 = Instant::now();
    let s = match new_session(m, &langs[cur], &hot, t0) {
        Ok(s) => s,
        Err(e) => {
            out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&e)));
            std::process::exit(2);
        }
    };
    let ready = format!(
        "{{\"t\":\"ready\",\"langs\":[{}],\"lang\":{},\"lid\":{}}}",
        langs.iter().map(|l| esc(l)).collect::<Vec<_>>().join(","),
        esc(&langs[cur]),
        lid.is_some()
    );
    out.line(&ready);
    let mut h = Hearing { m, lid, langs, cur, s, base: 0.0, audio: Vec::new(), kept: 0, total: 0, hot, out, t0, said_at: 0 };

    if let Some(path) = arg(&args, "--bench") {
        let pcm = match read_wav(&path) {
            Ok(p) => p,
            Err(e) => {
                h.out.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&e)));
                std::process::exit(2);
            }
        };
        let t = Instant::now();
        for c in pcm.chunks(SR / 10) {
            h.push(c);
        }
        h.finish();
        let secs = pcm.len() as f64 / SR as f64;
        let took = t.elapsed().as_secs_f64();
        h.out.line(&format!("{{\"t\":\"bench\",\"audio_s\":{:.1},\"took_s\":{:.1},\"x_realtime\":{:.1}}}", secs, took, secs / took.max(1e-9)));
        return;
    }

    let mut stdin = io::stdin().lock();
    let mut head = [0u8; 5];
    let mut buf: Vec<u8> = Vec::new();
    loop {
        if stdin.read_exact(&mut head).is_err() {
            break;
        }
        let n = u32::from_le_bytes([head[1], head[2], head[3], head[4]]) as usize;
        if n > 16 * 1024 * 1024 {
            h.out.line("{\"t\":\"error\",\"msg\":\"a frame too big\"}");
            break;
        }
        buf.resize(n, 0);
        if stdin.read_exact(&mut buf).is_err() {
            break;
        }
        match head[0] {
            b'A' => {
                let pcm: Vec<f32> = buf.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]]) as f32 / 32768.0).collect();
                h.push(&pcm);
            }
            b'F' => h.finish(),
            b'H' => {
                h.hot = String::from_utf8_lossy(&buf).lines().map(|l| l.trim().to_string()).filter(|l| !l.is_empty()).collect();
                let p: Vec<&str> = h.hot.iter().map(|x| x.as_str()).collect();
                h.s.set_context_phrases(&p, 0.0);
            }
            _ => {}
        }
    }
    h.finish();
}
