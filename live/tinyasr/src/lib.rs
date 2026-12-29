// The hearing itself, for the helper on the server (main.rs) and for the phone (phone.rs,
// built into the Android app). GPL-3.0-or-later, as tinyasr is. How it works and what it
// says is at the top of main.rs.

use std::io::Write;
use std::time::Instant;
use tinyasr::{Event, Models, Options, Session, Word, lid};

pub const SR: usize = 16_000;

pub fn esc(s: &str) -> String {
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

/// Where the JSON lines go: a pipe (the helper), or a buffer (the phone).
pub struct Out<W: Write> {
    pub w: W,
}
impl<W: Write> Out<W> {
    pub fn line(&mut self, s: &str) {
        let _ = self.w.write_all(s.as_bytes());
        let _ = self.w.write_all(b"\n");
        let _ = self.w.flush();
    }
}

/// How hard it works: the beam of its full-context passes (0: tinyasr's own, 1: greedy,
/// fastest), and low_cpu (its end-of-turn head once a pause, re-decodes spaced out).
#[derive(Clone, Copy, Default)]
pub struct Effort {
    pub beam: usize,
    pub low_cpu: bool,
}

pub struct Hearing<'m, W: Write> {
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
    effort: Effort,
    pub out: Out<W>,
    t0: Instant,
    said_at: usize,
}

fn new_session<'m>(m: &'m Models, lang: &str, hot: &[String], effort: Effort, t0: Instant) -> Result<Session<'m>, String> {
    let clock: Box<dyn Fn() -> f64> = Box::new(move || t0.elapsed().as_secs_f64());
    let d = Options::default();
    let mut s = Session::new(m, lang, Options { clock: Some(clock), beam: if effort.beam == 0 { d.beam } else { effort.beam }, low_cpu: effort.low_cpu, ..d })?;
    if !hot.is_empty() {
        let p: Vec<&str> = hot.iter().map(|h| h.as_str()).collect();
        s.set_context_phrases(&p, 0.0);
    }
    Ok(s)
}

impl<'m, W: Write> Hearing<'m, W> {
    /// Starts hearing, in `lang` if the model has it (else the first of `langs` it has), and
    /// says {"t":"ready",…}. Err: none of the languages is in the model.
    pub fn new(m: &'m Models, lid: Option<&'m lid::Model>, langs: Vec<String>, lang: &str, hot: Vec<String>, effort: Effort, w: W) -> Result<Self, String> {
        let have: Vec<String> = m.langs().iter().map(|s| s.to_string()).collect();
        let langs: Vec<String> = langs.into_iter().filter(|l| have.iter().any(|h| h.eq_ignore_ascii_case(l))).collect();
        if langs.is_empty() {
            return Err(format!("none of those languages is in this model: it has {}", have.join(", ")));
        }
        let cur = langs.iter().position(|l| l.eq_ignore_ascii_case(lang)).unwrap_or(0);
        let t0 = Instant::now();
        let s = new_session(m, &langs[cur], &hot, effort, t0)?;
        let mut h = Hearing { m, lid, langs, cur, s, base: 0.0, audio: Vec::new(), kept: 0, total: 0, hot, effort, out: Out { w }, t0, said_at: 0 };
        let langs = h.langs.iter().map(|l| esc(l)).collect::<Vec<_>>().join(",");
        let ready = format!("{{\"t\":\"ready\",\"langs\":[{}],\"lang\":{},\"lid\":{}}}", langs, esc(&h.langs[cur]), h.lid.is_some());
        h.out.line(&ready);
        Ok(h)
    }

    /// The words to listen for, from now on.
    pub fn set_hot(&mut self, hot: Vec<String>) {
        self.hot = hot;
        let p: Vec<&str> = self.hot.iter().map(|x| x.as_str()).collect();
        self.s.set_context_phrases(&p, 0.0);
    }

    /// 16 kHz mono s16le, as it comes.
    pub fn push_s16(&mut self, b: &[u8]) {
        let pcm: Vec<f32> = b.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]]) as f32 / 32768.0).collect();
        self.push(&pcm);
    }

    pub fn push(&mut self, pcm: &[f32]) {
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

    /// Ends the open sentence now.
    pub fn finish(&mut self) {
        let ev = self.s.finish();
        self.events(ev);
        let lang = self.langs[self.cur].clone();
        self.restart(&lang, self.total);
        self.out.line("{\"t\":\"fin\"}");
    }

    // A new live session in `lang`, from sample `from` on (the audio after it is heard again).
    fn restart(&mut self, lang: &str, from: usize) {
        match new_session(self.m, lang, &self.hot, self.effort, self.t0) {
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
            match tinyasr::Transcription::new(self.m, &lang, self.effort.beam) {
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

/// Lines or commas into words: the wake words, the languages.
pub fn list(s: &str, sep: char) -> Vec<String> {
    s.split(sep).map(|x| x.trim().to_string()).filter(|x| !x.is_empty()).collect()
}

/// tinylid with its voice detector, if its file is there.
pub fn load_lid(dir: &str) -> Option<lid::Model> {
    let mut l = lid::Model::from_file(format!("{dir}/tinylid.bin")).ok()?;
    if let Ok(v) = std::fs::read(format!("{dir}/silero_vad.onnx")) {
        let _ = l.set_vad(&v);
    }
    Some(l)
}

pub mod phone;
