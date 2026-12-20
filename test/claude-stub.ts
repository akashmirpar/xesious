#!/usr/bin/env bun
/**
 * Tier 2 test double for the `claude` CLI. bridge.ts spawns $CLAUDE_BIN with
 *   -p <prompt> --output-format stream-json --verbose [--resume <id>] [--model <m>] …
 * and reads NDJSON `stream-json` events off stdout. This stub emits canned events
 * chosen by the prompt text, so the whole model layer disappears: no API, no token,
 * deterministic output.
 *
 * Scenarios (the first whitespace-delimited word of the prompt):
 *   EMPTY  → init + a successful result with empty text  → bridge reports "no answer"
 *   NORESP → init + a result whose whole text is "No response requested." — the CLI
 *            queue-layer artefact that used to be posted verbatim as the reply
 *   NOTIFIED→ init + an answer and its result, then a second turn (as a background-task
 *            notification starts) whose result is empty — the run answered, then
 *            ended in silence
 *   ERROR  → init + result with is_error:true            → bridge marks the turn failed
 *   LOGGEDOUT → a failed result saying the CLI is signed out → the bridge offers /login
 *   HANG   → init, then sleep past the test's timeout     → exercises the watchdog path
 *   BGPROC → init + a REAL backgrounded child process, then sleeps → exercises whether
 *            interrupting a run stops the tree it built, or orphans it
 *   PARTIAL→ init + a text block, then sleeps forever    → exercises interrupting a run
 *            that has already produced something
 *   LONG   → init + a result past TG_REPLY_FILE_CHARS, with a table in it
 *   TOOLS  → init + two tool_use steps + success
 *   MIDTEXT→ init + a substantive text block + a tool_use + a closing sign-off,
 *            i.e. the shape where the answer is written mid-turn and the bridge
 *            used to deliver only the sign-off
 *   TICKSAY→ like TICKING, saying how far it got first
 *   TICKING→ init + a tool step every 300 ms until stopped → a long run the idle
 *            watchdog leaves alone, for stopping it by hand
 *   MCPTASK <tool> <json args> → starts the bot's own MCP server from --mcp-config,
 *            as Claude Code would, and calls that tool over stdio; the call and its
 *            answer are appended to $XESIOUS_STUB_MCP_LOG
 *   (else) → init + one Bash tool_use + success
 *
 * Every successful result echoes what the stub was invoked with, in letters-only
 * tokens that survive MarkdownV2 escaping, so tests can assert on the reply:
 *   hadResume / noResume   — was --resume passed (session persistence round-trip)
 *   modelSet / modelDefault — was --model passed
 *   modelIs<name>          — which model, when one was passed (letters only)
 *   groupInstr / noGroupInstr — did the system prompt carry a group's own
 *                            instructions from /config
 *   topicInstr / noTopicInstr — …and a topic's own, on top of the group's
 */
import { mkdirSync, writeFileSync, appendFileSync, existsSync, readFileSync, rmSync } from 'node:fs'
import { spawn } from 'node:child_process'
import { join } from 'node:path'

const argv = process.argv.slice(2)
const val = (flag: string): string | undefined => {
  const i = argv.indexOf(flag)
  return i >= 0 ? argv[i + 1] : undefined
}

// `claude auth status --json` and `claude auth login` (the sign-in from Telegram,
// login.ts): the link printed as the real CLI prints it on a terminal, then the code
// read back; stubgoodcode1234#state5678 is the one that works.
if (argv[0] === 'auth' && argv[1] === 'status') {
  console.log(JSON.stringify({ loggedIn: true, authMethod: 'claude.ai', email: 'me@example.com', loginExpiresAt: '2027-01-16T07:56:14.194Z', subscriptionType: 'max' }))
  process.exit(0)
}
if (argv[0] === 'auth' && argv[1] === 'login') {
  const url = 'https://claude.ai/oauth/authorize?z-stubLinkAbc123'
  process.stdout.write(`Opening browser to sign in…\r\nIf the browser didn't open, visit:\r\n\x1b]8;;${url}\x07${url}\x1b]8;;\x07\r\nPaste code here if prompted > `)
  let got = ''
  process.stdin.on('data', d => {
    got += d
    if (!/[\r\n]/.test(got)) return
    if (got.trim() === 'stubgoodcode1234#state5678') { console.log('Login successful.'); process.exit(0) }
    console.log("Couldn't log in: That code wasn't accepted. It may be incomplete, expired, already used, or from an earlier sign-in attempt."); process.exit(1)
  })
  await new Promise(() => {})
}

// Kept-process mode (`-p --input-format stream-json`, as the live call's front desk
// runs claude): each user message on stdin is one turn, run as the stub's ordinary
// one-shot self, its events passed on; it ends when stdin does. Each start is logged
// to XESIOUS_STUB_KEPT_LOG, so a test can tell one process served several turns.
if (argv.includes('--input-format')) {
  if (process.env.XESIOUS_STUB_KEPT_LOG) appendFileSync(process.env.XESIOUS_STUB_KEPT_LOG, JSON.stringify(argv) + '\n')
  const base = argv.filter((a, i) => a !== '-p' && a !== '--input-format' && argv[i - 1] !== '--input-format')
  let buf = ''
  let chain = Promise.resolve()
  process.stdin.setEncoding('utf8')
  process.stdin.on('data', d => {
    buf += d
    let nl: number
    while ((nl = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, nl); buf = buf.slice(nl + 1)
      let m: any; try { m = JSON.parse(line) } catch { continue }
      const text = String(m?.message?.content?.[0]?.text ?? '')
      chain = chain.then(() => new Promise<void>(res => {
        const c = spawn(process.execPath, [process.argv[1], ...base, '-p', text], { stdio: ['ignore', 'pipe', 'inherit'] })
        c.stdout.on('data', x => process.stdout.write(x))
        c.on('close', () => res())
      }))
    }
  })
  process.stdin.on('end', () => { void chain.then(() => process.exit(0)) })
  await new Promise(() => {})
}

const rawPrompt = val('-p') ?? ''
// Tests that need to read exactly what the bridge handed over (the conversation
// block before a mention) point this at a file.
if (process.env.XESIOUS_STUB_LAST_PROMPT) writeFileSync(process.env.XESIOUS_STUB_LAST_PROMPT, rawPrompt)
// …and the whole command line, for what the bridge passes besides the prompt
// (the history tools' --mcp-config, the allowed tools).
if (process.env.XESIOUS_STUB_LAST_ARGS) writeFileSync(process.env.XESIOUS_STUB_LAST_ARGS, JSON.stringify(argv))
// Group memory: whether the CLI was told to read CLAUDE.md from added dirs, and what
// the added dir held while the run was going (a read-only copy is gone afterwards).
if (process.env.XESIOUS_STUB_LAST_ENV) {
  const i = argv.indexOf('--add-dir')
  const dir = i >= 0 ? argv[i + 1] : undefined
  let claudeMd: string | undefined
  try { claudeMd = dir ? readFileSync(dir + '/CLAUDE.md', 'utf8') : undefined } catch {}
  writeFileSync(process.env.XESIOUS_STUB_LAST_ENV, JSON.stringify({
    addDirClaudeMd: process.env.CLAUDE_CODE_ADDITIONAL_DIRECTORIES_CLAUDE_MD ?? null, dir, claudeMd,
    disableCron: process.env.CLAUDE_CODE_DISABLE_CRON ?? null,
  }))
}
// The bridge wraps a user message in an attribution frame whose first line carries
// a per-process nonce. Strip it the way the real CLI's model would look past it,
// or every scenario token below would be shadowed by the marker.
// The marker is not always the FIRST line: a turn that follows a finished
// background task carries a bridge-authored preamble ahead of it. Find the marker
// wherever it is and take everything after it as the user's actual message.
const frameLine = rawPrompt.match(/\[xesious:[0-9a-f]+\] message from [^\n]*\n/)
const framed = Boolean(frameLine)
const carriedBg = /\[xesious:[0-9a-f]+\] a background task/.test(rawPrompt)
const prompt = frameLine
  ? rawPrompt.slice(rawPrompt.indexOf(frameLine[0]) + frameLine[0].length)
  : rawPrompt
const scenario = prompt.trim().split(/\s+/)[0] ?? ''
const resumeId = val('--resume')
const model = val('--model')
const effort = val('--effort')
const forked = argv.includes('--fork-session')
const groupInstr = /Instructions this group set for you/.test(val('--append-system-prompt') ?? '')
const topicInstr = /Instructions for this topic in particular/.test(val('--append-system-prompt') ?? '')
// A stable-ish session id derived from the resume arg: a new turn mints one, a
// resumed turn keeps reporting a session so bridge re-persists it.
//
// A FORK reports a different one, because that is what the real CLI does and it is
// the entire point of --fork-session: the run branches off the transcript it
// resumed. Echoing the parent's id back made every "the fork must not steal the
// topic's binding" assertion vacuous — the stolen id and the right id were the
// same string, so the theft was invisible to the tests that existed to catch it.
const sessionId = forked && resumeId ? `fork-of-${resumeId}` : (resumeId ?? 'sessTESTAAA')

const emit = (o: unknown) => process.stdout.write(JSON.stringify(o) + '\n')
// A session whose transcript is gone (an id starting "gone-"): what the real CLI does,
// checked 2026-11-15 — the line, then an error result echoing the id, exit 1.
if (resumeId?.startsWith('gone-')) {
  process.stdout.write(`No conversation found with session ID: ${resumeId}\n`)
  emit({ type: 'result', subtype: 'error_during_execution', is_error: true, num_turns: 0, session_id: resumeId, errors: [`No conversation found with session ID: ${resumeId}`] })
  process.exit(1)
}
// Like the real CLI, a session has a transcript: <config>/projects/<cwd, every
// non-alphanumeric as ->/<id>.jsonl. The bridge checks it before resuming.
{
  const { mkdirSync, appendFileSync } = require('node:fs') as typeof import('node:fs')
  const { join } = require('node:path') as typeof import('node:path')
  const dir = join(process.env.CLAUDE_CONFIG_DIR || join(require('node:os').homedir(), '.claude'), 'projects', process.cwd().replace(/[^a-zA-Z0-9]/g, '-'))
  try { mkdirSync(dir, { recursive: true }); appendFileSync(join(dir, `${sessionId}.jsonl`), '{}\n') } catch {}
}
const initLine = () => emit({ type: 'system', subtype: 'init', session_id: sessionId, model: model ?? 'claude-opus-5[1m]', claude_code_version: '2.1.219' })
const result = (extra: Record<string, unknown>) =>
  // With what a real result carries, so the bridge's usage ledger has something to keep.
  emit({ type: 'result', subtype: 'success', is_error: false, session_id: sessionId,
    usage: { input_tokens: 1200, output_tokens: 80, cache_read_input_tokens: 300, cache_creation_input_tokens: 20 },
    total_cost_usd: 0.0123, num_turns: 1, duration_ms: 1500, modelUsage: { 'claude-stub': {} }, ...extra })

const tag = `${resumeId ? 'hadResume' : 'noResume'} ${model ? 'modelSet' : 'modelDefault'} ${framed ? 'framed' : 'unframed'} ${effort ? 'effort' + effort : 'effortDefault'} ${forked ? 'forked' : 'notForked'} ${carriedBg ? 'sawBgResult' : 'noBgResult'} ${model ? 'modelIs' + model.replace(/[^A-Za-z]/g, '') : 'modelIsNone'} ${groupInstr ? 'groupInstr' : 'noGroupInstr'} ${topicInstr ? 'topicInstr' : 'noTopicInstr'}`

async function main() {
  // BEFORE initLine, because this call uses --output-format json and the caller does
  // a plain JSON.parse of the whole output. An init line ahead of it makes the parse
  // throw, the bridge falls back to the written text, and the test passes for the one
  // reason it must not: the path under test never ran.
  // The speech normaliser: one line in, one spoken line out. Deterministic, and
  // deliberately NOT a real normalisation — the assertion that matters is that the
  // synthesiser was handed `speak` while the page and index kept `text`, and a marker
  // proves that where a plausible rewrite could be mistaken for the original.
  // Auto mode's judge: its own system prompt, --output-format json, no tools. The
  // verdict comes from tokens in the messages marked new, so a test chooses it; every
  // call is logged so a test can check how the judge was run.
  if (/should speak up now, unprompted/.test(val('--system-prompt') ?? '')) {
    if (process.env.XESIOUS_STUB_JUDGE_LOG) {
      appendFileSync(process.env.XESIOUS_STUB_JUDGE_LOG, JSON.stringify({ model, cwd: process.cwd(), tools: val('--tools'),
        persist: !argv.includes('--no-session-persistence'), prompt: rawPrompt }) + '\n')
    }
    const fresh = rawPrompt.split(/\nNew since [^\n]*\n/)[1] ?? ''
    result({ result: /stubJOIN|stubSILENT/.test(fresh) ? 'JOIN — the stub says so' : 'QUIET' })
    return
  }
  // The recall's query writer (context/query.ts): hands back the message itself, so
  // recall behaves as it would with the message as typed, marked so a test can tell
  // the written words were used; every call is logged.
  if (/You write the search query for a search over a team chat/.test(val('--system-prompt') ?? '')) {
    if (process.env.XESIOUS_STUB_QUERY_LOG) appendFileSync(process.env.XESIOUS_STUB_QUERY_LOG, JSON.stringify({ model, prompt: rawPrompt }) + '\n')
    // As slow as a real writer when the test asks: time to act while the recall is
    // still searching.
    if (process.env.XESIOUS_STUB_QUERY_SLOW && existsSync(process.env.XESIOUS_STUB_QUERY_SLOW)) await new Promise(r => setTimeout(r, 1500))
    const msg = (rawPrompt.match(/<message>\n([\s\S]*?)\n<\/message>/)?.[1] ?? '').replace(/\s+/g, ' ').trim()
    result({ result: `${msg} stubQueryWords` })
    return
  }
  // A watcher's AI filter: the items with stubPASS in them pass; every call is logged.
  if (/You screen items from an automated feed/.test(val('--system-prompt') ?? '')) {
    if (process.env.XESIOUS_STUB_FILTER_LOG) appendFileSync(process.env.XESIOUS_STUB_FILTER_LOG, JSON.stringify({ model, prompt: rawPrompt }) + '\n')
    const pass = [...rawPrompt.matchAll(/^(\d+)\. (.*)$/gm)].filter(m => /stubPASS/.test(m[2])).map(m => ({ n: Number(m[1]), why: 'the stub says so' }))
    result({ result: JSON.stringify({ pass }) })
    return
  }
  if (/Rewrite the line below so a speech synthesiser/.test(rawPrompt)) {
    const line = (rawPrompt.match(/<line>\n([\s\S]*)\n<\/line>/)?.[1] ?? '').trim()
    result({ result: `SPOKEN(${line})` })
    return
  }

  initLine()

  // A turn Auto mode started on its own. stubSILENT in the conversation makes the
  // model decline, the way a real one does when it has nothing to add.
  if (/This topic is in Auto mode/.test(rawPrompt)) {
    result({ result: /stubSILENT/.test(rawPrompt) ? 'NO_REPLY' : `autoJoined ${tag}` })
    return
  }

  // TICKSAY: says how far it got, as a long run does between tools, then ticks.
  if (scenario === 'TICKSAY') {
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: 'Cut 6 of the 11 parts so far; stubSAIDMID' }] } })
    const tick = setInterval(() => emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: 'sleep 1' } }] } }), 300)
    setTimeout(() => { clearInterval(tick); result({ result: 'tickedToTheEnd' }) }, 30_000)
    return
  }
  if (scenario === 'TICKING') {
    const tick = setInterval(() => emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: 'sleep 1' } }] } }), 300)
    setTimeout(() => { clearInterval(tick); result({ result: 'tickedToTheEnd' }) }, 30_000)
    return
  }
  if (scenario === 'MCPTASK') {
    const m = prompt.trim().match(/^MCPTASK\s+(\S+)\s*(\{[^\n]*\})?/)
    const server = JSON.parse(val('--mcp-config') ?? '{}').mcpServers?.xesious
    if (!m || !server) { result({ result: 'mcpNoServer' }); return }
    const r = await callMcpTool(server, m[1], m[2] ? JSON.parse(m[2]) : {})
    if (process.env.XESIOUS_STUB_MCP_LOG) appendFileSync(process.env.XESIOUS_STUB_MCP_LOG, JSON.stringify({ tool: m[1], ...r }) + '\n')
    result({ result: r.isError ? 'mcpToolRefused' : 'mcpToolDone' })
    return
  }
  if (scenario === 'HANG') {
    // Stay genuinely alive (a real timer — a bare pending promise wouldn't keep the
    // event loop up, and Bun would exit immediately) so the bridge's
    // CLAUDE_TIMEOUT_MS is what SIGKILLs us. That is the path under test.
    setTimeout(() => process.exit(0), 60_000)
    return
  }
  // A planning turn: the bridge asks for a split and parses FANOUT lines back.
  if (/Break the following task into at most/.test(prompt)) {
    result({ result: 'Here is a sensible split:\nFANOUT 1 | read | Survey it | Look at everything and report\nFANOUT 2 | write | Change it | Edit the files that need it' })
    return
  }
  if (/You are one part of a task that was split up/.test(prompt)) {
    const part = prompt.match(/Your part: ([^\n]+)/)?.[1] ?? 'unknown'
    result({ result: `PARTDONE ${part}` })
    return
  }
  if (/the parts have finished/i.test(prompt)) {
    result({ result: 'SYNTHESIS: combined answer' })
    return
  }
  if (scenario === 'BGPROC') {
    // Stand in for a tool call that backgrounds work: `nohup collector.py &`
    // returns instantly while the real job keeps running. Killing only this
    // process would leave it behind — which is the bug under test.
    const bg = spawn('sleep', ['300'], { stdio: 'ignore' })
    writeFileSync(join(process.cwd(), 'bgpid.txt'), String(bg.pid ?? 0))
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: 'Started a background job.' }] } })
    setTimeout(() => process.exit(0), 60_000)
    return
  }
  if (scenario === 'PARTIAL') {
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: 'Partway through: the sweep is at 160 of 245.' }] } })
    setTimeout(() => process.exit(0), 60_000)
    return
  }
  // A test that needs one turn to come back empty, and the next to answer, creates
  // this file; the empty turn removes it.
  const once = process.env.XESIOUS_STUB_EMPTY_ONCE
  if (once && existsSync(once)) { rmSync(once); result({ result: '' }); return }
  if (scenario === 'EMPTY') { result({ result: '' }); return }
  if (scenario === 'NOTIFIED') {
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: 'answeredBeforeNotice' }] } })
    result({ result: 'answeredBeforeNotice' })
    result({ result: '' })
    return
  }
  if (scenario === 'NORESP') { result({ result: 'No response requested.' }); return }
  if (scenario === 'ERROR') {
    emit({ type: 'result', subtype: 'error_during_execution', is_error: true, session_id: sessionId, result: 'boom' })
    return
  }
  // The CLI signed out: what a run says then.
  if (scenario === 'LOGGEDOUT') {
    emit({ type: 'result', subtype: 'success', is_error: true, session_id: sessionId, result: 'Invalid API key · Please run /login' })
    return
  }
  if (scenario === 'MIDTEXT') {
    const answer = 'Timing: the sweep has about one minute left, 160 of 245 done. ' +
      'The wallet fetch already finished, 2,874 trades. '.repeat(4)
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: answer }] } })
    emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: 'sleep 0' } }] } })
    const signoff = "I'll report the final ranked sweep when the monitor fires."
    emit({ type: 'assistant', message: { content: [{ type: 'text', text: signoff }] } })
    result({ result: signoff })
    return
  }
  if (scenario === 'SHORTHEADINGS') {
    // Two headings but few enough units that the stub makes ONE chunk, which is the
    // case with no full file to hang an index or a read-along off.
    result({ result: '## One\n\nA sentence.' })
    return
  }
  if (scenario === 'MIXED') {
    // THE PRODUCTION DIAGONAL, and the one combination no test covered when a user
    // lost 70% of an answer: some units need normalising and some do not, and the
    // answer is long enough that most of it arrives AFTER the first chunk's worth.
    //
    // CAPLONG had nothing to normalise, so the normaliser never ran; SYMBOLS had
    // everything to normalise, so `lead` covered every unit and there was no tail.
    // Each missed this from the opposite side. Here the first two sentences carry the
    // symbols and everything after them is plain prose in the tail.
    // Separate paragraphs, not one run of sentences: speechUnits batches sentences
    // into runs, so a single block collapses to a handful of units and there is no
    // tail left to lose — which would make this test pass for the wrong reason.
    const head = ['The pilot cost $100/yr, up from $1.', 'It ran 5-10 days at 2x speed.']
    const body = Array.from({ length: 24 },
      (_, i) => `Paragraph ${i + 1} is ordinary prose that needs no rewriting at all.`)
    result({ result: [...head, ...body, 'ZZ_LAST_WORDS_OF_THE_ANSWER.'].join('\n\n') })
    return
  }
  if (scenario === 'SYMBOLS') {
    // Long enough to be chunked, and every sentence carries something the phonemiser
    // is known to mangle, so the gate must select all of them.
    const line = (i: number) => `Item ${i} cost $100/yr, about 2x the ~5 day estimate.`
    result({ result: Array.from({ length: 12 }, (_, i) => line(i + 1)).join('\n\n') })
    return
  }
  if (scenario === 'CAPLONG') {
    // Well past the old 1400-character speech cap, with a marker at the very END.
    // The cap sliced mid-sentence and silently — a truncated answer synthesises
    // perfectly and sounds fine right up to where it stops — so the only way to see
    // it is to look at what was HANDED to the synthesiser and check the last words
    // of the answer are in it.
    const line = 'The quick brown fox jumps over the lazy dog. '
    result({ result: line.repeat(90) + '\n\nZZ_LAST_WORDS_OF_THE_ANSWER.' })
    return
  }
  if (scenario === 'LONGHEADINGS') {
    // Headed AND past the file threshold, which is the ONLY combination that earns a
    // read-along page: the page is a companion to answer.md/.html, so a structured
    // answer that still sits inline in the chat must not produce one.
    const body = (n: string) => `The ${n} section says a thing that runs on. `.repeat(60)
    result({ result: `## Alpha\n\n${body('first')}\n\n## Beta\n\n${body('second')}\n\n` +
      `## Gamma\n\n${body('third')}` })
    return
  }
  if (scenario === 'HEADINGS') {
    // A structured answer, for the speech path: the section index on the full voice
    // file and the read-along page both key off headings, and an answer without any
    // correctly produces neither.
    result({ result: '## Alpha\n\nThe first section says a thing.\n\n## Beta\n\n' +
      'The second section says another thing.\n\n## Gamma\n\nAnd the third wraps up.' })
    return
  }
  if (scenario === 'LONG') {
    const table = '| item | value |\n|---|---|\n' + Array.from({ length: 40 }, (_, i) => `| row ${i} | ${i * 7} |`).join('\n')
    result({ result: `# Report\n\n${table}\n\n` + 'Body text that pushes this past the file threshold. '.repeat(200) })
    return
  }
  if (scenario === 'TOOLS') {
    emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Read', input: { file_path: '/etc/hosts' } }] } })
    emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: 'echo hi' } }] } })
    result({ result: `ranTools ${tag}` })
    return
  }
  if (scenario === 'OUTBOX') {
    // Simulate Claude staging a file for delivery where the system prompt says to:
    // ./outbox/, or ./outbox/t-NN/ when the topic shares its directory. A model that
    // ignored it and used the shared root would have its file held back, not sent.
    const box = /put it in \.\/(.+?)\/ and it is delivered/.exec(val('--append-system-prompt') ?? '')?.[1] ?? 'outbox'
    mkdirSync(box, { recursive: true })
    writeFileSync(join(box, 'report.txt'), 'generated by the stub\n')
    result({ result: 'wroteOutbox' })
    return
  }
  // default: one tool step, then a success that echoes the invocation facts.
  emit({ type: 'assistant', message: { content: [{ type: 'tool_use', name: 'Bash', input: { command: 'true' } }] } })
  result({ result: `okReply ${tag}` })
}

// One tool of an MCP server, called the way Claude Code calls it: the server started
// as its config says, the handshake, then tools/call, newline-delimited over stdio.
async function callMcpTool(server: { command: string; args?: string[]; env?: Record<string, string> }, name: string, args: unknown): Promise<{ text: string; isError: boolean }> {
  const child = spawn(server.command, server.args ?? [], { env: { ...process.env, ...server.env }, stdio: ['pipe', 'pipe', 'inherit'] })
  const waiting = new Map<number, (m: any) => void>()
  let buf = ''
  child.stdout!.setEncoding('utf8')
  child.stdout!.on('data', (d: string) => {
    buf += d
    let nl: number
    while ((nl = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, nl).trim()
      buf = buf.slice(nl + 1)
      let m: any
      try { m = JSON.parse(line) } catch { continue }
      waiting.get(m.id)?.(m)
    }
  })
  const write = (o: unknown) => child.stdin!.write(JSON.stringify({ jsonrpc: '2.0', ...(o as object) }) + '\n')
  // Each call's time limit goes once it is answered: an armed timer would keep this
  // process, and so the run, alive for its whole length after the result.
  const ask = (id: number, method: string, params: unknown) => new Promise<any>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`no answer to ${method}`)), 10_000)
    waiting.set(id, m => { clearTimeout(timer); resolve(m) })
    write({ id, method, params })
  })
  try {
    await ask(1, 'initialize', { protocolVersion: '2025-11-25', capabilities: {}, clientInfo: { name: 'claude-stub', version: '0' } })
    write({ method: 'notifications/initialized' })
    const r = await ask(2, 'tools/call', { name, arguments: args })
    return { text: (r.result?.content ?? []).map((c: any) => c.text ?? '').join('\n'), isError: !!r.result?.isError || !!r.error }
  } catch (e) {
    return { text: String(e), isError: true }
  } finally {
    child.kill()
  }
}

main()
