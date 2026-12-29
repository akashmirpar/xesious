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

use std::io::{self, BufWriter, Read};
use std::time::Instant;
use tinyasr::Models;
use xesious_asr::{Effort, Hearing, Out, SR, esc, list, load_lid};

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
    let langs: Vec<String> = arg(&args, "--langs").map(|l| list(&l, ',')).unwrap_or_else(|| list("en,fa", ','));
    let threads: usize = arg(&args, "--threads").and_then(|t| t.parse().ok()).unwrap_or(2);
    let start = arg(&args, "--lang").unwrap_or_else(|| langs.first().cloned().unwrap_or_else(|| "en".into()));
    let hot: Vec<String> = arg(&args, "--hot").map(|h| list(&h, ',')).unwrap_or_default();
    let effort = Effort { beam: arg(&args, "--beam").and_then(|b| b.parse().ok()).unwrap_or(0), low_cpu: args.iter().any(|a| a == "--low-cpu") };
    let fail = |e: String| -> ! {
        Out { w: io::stdout() }.line(&format!("{{\"t\":\"error\",\"msg\":{}}}", esc(&e)));
        std::process::exit(2);
    };

    let mut m = match Models::load_file(&asr, format!("{dir}/silero_vad.onnx")) {
        Ok(m) => m,
        Err(e) => fail(format!("the models did not load: {e}")),
    };
    m.set_threads(threads);
    let lid = load_lid(&dir);
    let mut h = match Hearing::new(&m, lid.as_ref(), langs, &start, hot, effort, BufWriter::new(io::stdout())) {
        Ok(h) => h,
        Err(e) => fail(e),
    };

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
            b'A' => h.push_s16(&buf),
            b'F' => h.finish(),
            b'H' => h.set_hot(list(&String::from_utf8_lossy(&buf), '\n')),
            _ => {}
        }
    }
    h.finish();
}
