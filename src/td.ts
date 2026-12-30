// Minimal tdl-compatible client over the TdJson Capacitor plugin.
// invoke() pairs requests/responses via @extra; on('update') gets everything else.
import { registerPlugin } from '@capacitor/core'
import { diag } from './diag'

type TdObj = { '@type': string; [k: string]: unknown }
export type Picked = { path: string; name: string; mime: string; size: number }
export type NotifyState = { on: boolean; scope: 'asks' | 'crew' | 'all'; allowed: boolean; battery: boolean }
/** a running phone call, as Android tells it (CallEngine.snapshot) */
export type CallState = {
  id: string; chatId: number; name: string; state: 'ringing' | 'listening' | 'hearing' | 'thinking' | 'speaking' | 'hold' | 'ended'
  since: number; heard: string; saying: string; note: string; muted: boolean; tapOnly: boolean
  routes: Array<{ id: number; kind: 'speaker' | 'ear' | 'bluetooth' | 'headset'; name: string; on: boolean }>
}
type Handle = Promise<{ remove: () => void }>
interface TdJsonPlugin {
  create(o?: { fresh?: boolean; params?: string }): Promise<{ clientId: number; filesDir: string; cacheDir: string; reused?: boolean; connection?: string }>
  send(o: { clientId: number; json: string }): Promise<void>
  execute(o: { json: string }): Promise<{ json: string | null }>
  openFile(o: { path: string; mime?: string }): Promise<{ needsPermission?: boolean }>
  openUrl(o: { url: string }): Promise<void>
  keyboard(): Promise<{ hardware: boolean }>
  pick(o: { kind: 'media' | 'file' | 'camera' }): Promise<{ files: Picked[] }>
  recordStart(): Promise<void>
  recordStop(o: { cancel?: boolean }): Promise<{ path?: string; duration?: number }>
  notifyGet(): Promise<NotifyState>
  notifySet(o: { on: boolean; scope?: string }): Promise<NotifyState>
  notifySettings(): Promise<void>
  batteryAsk(): Promise<NotifyState>
  callStart(o: { chatId: number; name: string }): Promise<void>
  callDo(o: { what: string; id?: number }): Promise<void>
  callState(): Promise<{ call?: CallState }>
  addListener(ev: 'call', cb: (e: { call: CallState }) => void): Handle
  addListener(ev: 'callLevel', cb: (e: { v: number }) => void): Handle
  addListener(ev: 'td', cb: (e: { json: string }) => void): Handle
  addListener(ev: 'net', cb: (e: { line: string }) => void): Handle
  addListener(ev: 'keyboard', cb: (e: { hardware: boolean }) => void): Handle
  addListener(ev: 'open', cb: (e: { chatId: number; messageId: number }) => void): Handle
  addListener(ev: 'share', cb: (e: { text: string; files: Picked[] }) => void): Handle
}
// `web`: only for scripts/preview.mjs, which plays the Android side in a desktop browser
export const TdJson = registerPlugin<TdJsonPlugin>('TdJson', { web: () => (window as unknown as { __goWeb: TdJsonPlugin }).__goWeb })

export class TdClient {
  private seq = 0
  private pending = new Map<string, { res: (v: TdObj) => void; rej: (e: TdObj) => void }>()
  private updateCbs: Array<(u: TdObj) => void> = []
  /** updates that came before the first on('update') */
  private held: TdObj[] | null = []
  readonly id: number
  readonly filesDir: string
  /** true when the native side handed back the process' existing TDLib client (JS/WebView restarted). */
  readonly reused: boolean
  /** the connection state at the moment of attaching (a reused client doesn't repeat it) */
  readonly connection: string
  private constructor(id: number, filesDir: string, reused: boolean, connection: string) {
    this.id = id; this.filesDir = filesDir; this.reused = reused; this.connection = connection
  }

  /** params = setTdlibParameters without the folders. The native side answers TDLib with them, also without a page. */
  static async create(params: TdObj): Promise<TdClient> {
    // Listen FIRST (0.6.1): TDLib talks the moment it is started. In 0.6.0 the first events, sometimes even "you are
    // logged in", arrived before anyone listened, and the app stayed at "Starting…".
    let c: TdClient | undefined
    const early: string[] = []
    await TdJson.addListener('td', (e) => { if (c) c.dispatch(e.json); else early.push(e.json) })
    await TdJson.addListener('net', (e) => diag(e.line))      // native network watch (0.5.4)
    const { clientId, filesDir, reused, connection } = await TdJson.create({ params: JSON.stringify(params) })
    c = new TdClient(clientId, filesDir, !!reused, connection ?? '')
    for (const json of early) c.dispatch(json)
    diag(`td: client ${clientId} ${reused ? 'REUSED (JS restarted, TDLib kept)' : 'new'}`)
    return c
  }

  private dispatch(raw: string): void {
    let o: TdObj & { '@client_id'?: number; '@extra'?: string }
    try { o = JSON.parse(raw) } catch { diag('td: unparsable event dropped'); return }
    if (o['@client_id'] !== undefined && o['@client_id'] !== this.id) return
    const extra = o['@extra']
    if (extra && this.pending.has(extra)) {
      const p = this.pending.get(extra)!
      this.pending.delete(extra)
      if (o['@type'] === 'error') p.rej(o)
      else p.res(o)
      return
    }
    if (this.held) this.held.push(o)
    else for (const cb of this.updateCbs) cb(o)
  }

  /** timeoutMs > 0: reject (and forget the request) if TDLib doesn't answer in time — so the UI can never
   *  hang on a lost answer (0.5.2 kept Send greyed forever). Bridge failures reject too (they were swallowed). */
  invoke<T = TdObj>(req: TdObj, timeoutMs = 0): Promise<T> {
    const extra = `r${++this.seq}`
    return new Promise<T>((res, rej) => {
      let to: number | undefined
      const settle = () => { if (to !== undefined) window.clearTimeout(to) }
      this.pending.set(extra, { res: (v) => { settle(); (res as unknown as (v: TdObj) => void)(v) }, rej: (e) => { settle(); rej(e) } })
      if (timeoutMs > 0) to = window.setTimeout(() => {
        if (!this.pending.delete(extra)) return
        diag(`td: TIMEOUT ${req['@type']} — no answer after ${timeoutMs} ms`)
        rej({ '@type': 'error', code: -1, message: `no answer from Telegram after ${Math.round(timeoutMs / 1000)} s` })
      }, timeoutMs)
      TdJson.send({ clientId: this.id, json: JSON.stringify({ ...req, '@extra': extra }) }).catch((e: { message?: string }) => {
        if (!this.pending.delete(extra)) return
        settle()
        diag(`td: bridge send failed for ${req['@type']}: ${e?.message ?? String(e)}`)
        rej({ '@type': 'error', code: -2, message: `app bridge error: ${e?.message ?? String(e)}` })
      })
    })
  }

  on(_ev: 'update', cb: (u: TdObj) => void): void {
    this.updateCbs.push(cb)
    const first = this.held; this.held = null
    for (const u of first ?? []) cb(u)
  }
}
