// Desktop preview of Aircrew Go with REAL chats, for looking at the design. READ-ONLY: this script plays the Android
// side (window.__goWeb) and only lets reading requests through; everything else is answered here and never sent.
// Uses the Mac app's own Telegram session, so Aircrew must not be running on this Mac.
//   npx vite build && node scripts/preview.mjs <folder for the pictures> [scenario.mjs]
import { createRequire } from 'node:module'
import { createServer } from 'node:http'
import { readFile, mkdir } from 'node:fs/promises'
import { homedir } from 'node:os'
import path from 'node:path'
import { execSync } from 'node:child_process'
import { pathToFileURL, fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('..', import.meta.url)), mac = path.join(root, '../ai-gram/')
const require = createRequire(mac + 'package.json')
const tdl = require('tdl'), { getTdjson } = require('prebuilt-tdlib'), { chromium } = require('playwright')
const out = path.resolve(process.argv[2] ?? '/tmp/go-preview'), data = path.join(homedir(), 'Library/Application Support/Aircrew/tdlib-data')
if (execSync('pgrep -f "Aircrew.app/Contents/MacOS/Aircrew" || true').toString().trim()) { console.error('Quit Aircrew first: only one program may use its session.'); process.exit(1) }

const READ = /^(get(?!CallbackQueryAnswer)[A-Z]\w*|search[A-Z]\w*|loadChats|downloadFile|testCallEmpty)$/
const blocked = []
/** `_` (tdl) <-> `@type` (Go) */
const rename = (v, from, to) => Array.isArray(v) ? v.map((x) => rename(x, from, to))
  : v && typeof v === 'object' ? Object.fromEntries(Object.entries(v).map(([k, x]) => [k === from ? to : k, rename(x, from, to)])) : v
const fromTd = (v) => JSON.stringify(rename(v, '_', '@type'), (_k, x) => typeof x === 'bigint' ? String(x) : x)

tdl.configure({ tdjson: getTdjson(), verbosityLevel: 0 })
const keys = require('./aircrew.keys.json')
const td = tdl.createClient({ apiId: Number(keys.apiId), apiHash: keys.apiHash, databaseDirectory: data + '/db', filesDirectory: data + '/files',
  tdlibParameters: { device_model: 'Mac', application_version: '1.0' } })
td.on('error', (e) => console.log('td error', e.message))

const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.woff2': 'font/woff2' }
const web = createServer(async (q, r) => {                              // dist/ plus TDLib's own files
  const p = decodeURIComponent(new URL(q.url, 'http://x').pathname)
  const f = p.startsWith(data) ? path.normalize(p) : path.join(root, 'dist', path.normalize(p === '/' ? '/index.html' : p))
  if (!f.startsWith(data) && !f.startsWith(path.join(root, 'dist'))) { r.writeHead(403).end(); return }
  try { const b = await readFile(f); r.writeHead(200, { 'content-type': types[path.extname(f)] ?? 'application/octet-stream' }).end(b) } catch { r.writeHead(404).end() }
})
await new Promise((ok) => web.listen(0, '127.0.0.1', ok))
await mkdir(out, { recursive: true })
await td.login()

const browser = await chromium.launch({ channel: 'chrome', headless: true })
/** early: Telegram is quicker than the page (a fast phone, already logged in): "ready" comes at the very start, once. */
export async function open({ width = 412, height = 900, touch = true, storage = {}, early = false } = {}) {
  const ctx = await browser.newContext({ viewport: { width, height }, deviceScaleFactor: 2, hasTouch: touch, isMobile: touch, colorScheme: 'dark' })
  const page = await ctx.newPage()
  page.on('pageerror', (e) => console.log('PAGE ERROR', e.message))
  page.on('console', (m) => { if (m.type() === 'error') console.log('console', m.text().slice(0, 300)) })
  const push = (json) => page.evaluate((j) => window.__goPush?.('td', { json: j }), json).catch(() => undefined)
  const onUpdate = (u) => void push(fromTd(u))
  td.on('update', onUpdate); page.on('close', () => td.off('update', onUpdate))
  await page.exposeFunction('__goSend', async (json) => {
    const { '@extra': extra, ...req } = JSON.parse(json), name = req['@type']
    const answer = (o) => push(JSON.stringify({ ...o, '@extra': extra }))
    if (name === 'getAuthorizationState') return answer(early === 'deaf' ? { '@type': 'authorizationStateWaitTdlibParameters' } : { '@type': 'authorizationStateReady' })
    if (!READ.test(name)) { blocked.push(name); page.__blocked?.(req); return answer({ '@type': 'ok' }) }
    try { await answer(JSON.parse(fromTd(await td.invoke(rename(req, '@type', '_'))))) }
    catch (e) { await answer({ '@type': 'error', code: e.code ?? 500, message: e.message }) }
  })
  await page.addInitScript(([store, early]) => {
    for (const [k, v] of Object.entries(store)) localStorage.setItem(k, v)
    const subs = {}; let n = { on: false, scope: 'crew', allowed: true, battery: false }
    window.__goPush = (ev, d) => { for (const cb of subs[ev] ?? []) cb(d) }
    const none = async () => undefined
    window.__goWeb = { create: async () => {
      if (early) window.__goPush('td', { json: JSON.stringify({ '@type': 'updateAuthorizationState', authorization_state: { '@type': 'authorizationStateReady' }, '@client_id': 1 }) })
      return { clientId: 1, filesDir: '/x', cacheDir: '/x', reused: true, connection: 'connectionStateReady' } }, send: async (o) => { void window.__goSend(o.json) },
      execute: async () => ({ json: null }), openFile: async () => ({}), openUrl: none, keyboard: async () => ({ hardware: false }), pick: async () => ({ files: window.__goPick ?? [] }),
      recordStart: none, recordStop: async () => ({}), notifyGet: async () => n, notifySet: async (o) => (n = { ...n, ...o }), callStart: async (o) => { window.__goCalled = o }, callDo: async (o) => { (window.__goDid ??= []).push(o.what) }, callState: async () => ({}), notifySettings: none, batteryAsk: async () => (n = { ...n, battery: true }),
      addListener: async (ev, cb) => { (subs[ev] ??= []).push(cb); return { remove: async () => { subs[ev] = subs[ev].filter((x) => x !== cb) } } } }
  }, [{ 'ago.notifyAsked': '1', ...storage }, early])
  await page.goto(`http://127.0.0.1:${web.address().port}/`)
  await page.waitForSelector('.chatlist .row', { timeout: early ? 8000 : 30000 })
  return { page, shot: (name) => page.screenshot({ path: path.join(out, name + '.png') }), push: (o) => push(JSON.stringify(o)) }
}
try {
  if (process.argv[3]) await (await import(pathToFileURL(path.resolve(process.argv[3])).href)).default({ open, td, blocked })
  else { const a = await open(); await a.page.waitForTimeout(4000); await a.shot('list') }
} catch (e) { console.log('SCENARIO FAILED', e.stack) }
console.log('not sent to Telegram:', JSON.stringify(blocked.reduce((a, b) => ({ ...a, [b]: (a[b] ?? 0) + 1 }), {})))
await browser.close(); web.close(); await td.close(); process.exit(0)
