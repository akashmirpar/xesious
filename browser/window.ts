#!/usr/bin/env bun
// browser/window.ts — size the bot's browser window, or open a page in it, over its
// DevTools port. The view (browser/view.sh) uses it: for a phone the window is made
// phone-sized and only that corner of the screen is shown, so a login page is
// readable without zooming; afterwards the window gets the whole screen back.
//
//   bun browser/window.ts size 500x900
//   bun browser/window.ts open https://example.com/login
//   bun browser/window.ts tabs
const PORT = Number(process.env.BROWSER_CDP_PORT || 9223)
const BASE = `http://127.0.0.1:${PORT}`

export function parseSize(s: string): { width: number; height: number } | null {
  const m = /^(\d{3,4})x(\d{3,4})$/.exec(s.trim())
  if (!m) return null
  const width = Number(m[1]), height = Number(m[2])
  // Chromium does not make a window narrower than 500.
  return width >= 500 && height >= 300 ? { width, height } : null
}

type Target = { targetId: string; type: string; url: string; title: string }

// One DevTools command on the browser's own socket.
async function cdp<T>(calls: (send: (method: string, params?: object) => Promise<any>) => Promise<T>): Promise<T> {
  const v: any = await (await fetch(`${BASE}/json/version`, { signal: AbortSignal.timeout(5000) })).json()
  const ws = new WebSocket(v.webSocketDebuggerUrl)
  const waiting = new Map<number, { ok: (r: any) => void; no: (e: Error) => void }>()
  let id = 0
  ws.onmessage = e => {
    const m = JSON.parse(String(e.data))
    const w = waiting.get(m.id)
    if (!w) return
    waiting.delete(m.id)
    m.error ? w.no(new Error(m.error.message)) : w.ok(m.result)
  }
  await new Promise<void>((ok, no) => { ws.onopen = () => ok(); ws.onerror = () => no(new Error('could not open the DevTools socket')) })
  const send = (method: string, params: object = {}) => new Promise<any>((ok, no) => {
    const n = ++id
    waiting.set(n, { ok, no })
    ws.send(JSON.stringify({ id: n, method, params }))
    setTimeout(() => { if (waiting.delete(n)) no(new Error(`${method}: no answer in 5 s`)) }, 5000)
  })
  try { return await calls(send) } finally { ws.close() }
}

const pages = async (send: (m: string, p?: object) => Promise<any>): Promise<Target[]> =>
  ((await send('Target.getTargets')).targetInfos as Target[]).filter(t => t.type === 'page')

async function main() {
  const [cmd, arg] = process.argv.slice(2)
  if (cmd === 'size') {
    const size = parseSize(arg ?? '')
    if (!size) { console.error('usage: window.ts size <width>x<height>   (at least 500x300)'); process.exit(2) }
    await cdp(async send => {
      const [page] = await pages(send)
      if (!page) throw new Error('the browser has no window')
      const { windowId } = await send('Browser.getWindowForTarget', { targetId: page.targetId })
      // A maximized or minimized window ignores bounds until it is normal again.
      await send('Browser.setWindowBounds', { windowId, bounds: { windowState: 'normal' } })
      await send('Browser.setWindowBounds', { windowId, bounds: { left: 0, top: 0, ...size } })
    })
    console.log(`window: ${size.width}x${size.height}`)
  } else if (cmd === 'open') {
    let url: URL
    try { url = new URL(arg ?? '') } catch { console.error('usage: window.ts open <http(s) url>'); process.exit(2) }
    if (url.protocol !== 'https:' && url.protocol !== 'http:') { console.error('only http and https pages'); process.exit(2) }
    // A new tab in the window there is, in front.
    await cdp(send => send('Target.createTarget', { url: url.href }))
    console.log(`opened: ${url.href}`)
  } else if (cmd === 'tabs') {
    for (const t of await cdp(pages)) console.log(`${t.title.slice(0, 60) || '(untitled)'}  ${t.url.slice(0, 120)}`)
  } else {
    console.error('usage: window.ts size <WxH> | open <url> | tabs'); process.exit(2)
  }
}

if (import.meta.main) main().catch(e => { console.error(`[browser] ${e instanceof Error ? e.message : e}`); process.exit(1) })
