// What every screen needs: Telegram requests and updates, downloaded files, the toast line, Android's back button.
import { useEffect, useRef, useSyncExternalStore } from 'react'
import { TdClient, TdJson } from './td'
import { ChatStore } from './chats'
import { fileStateOf, type FileState } from './media'
import { diag } from './diag'

export type Any = Record<string, any>
export const chats = new ChatStore()

/** A value React components can follow. */
export function live<T>(initial: T) {
  let v = initial
  const subs = new Set<() => void>()
  const sub = (cb: () => void) => { subs.add(cb); return () => { subs.delete(cb) } }
  return {
    get: () => v,
    set(next: T) { if (Object.is(next, v)) return; v = next; for (const s of subs) s() },
    use: (): T => useSyncExternalStore(sub, () => v),
  }
}

// ---- TDLib
let td: TdClient | null = null
export const client = () => td
export const setClient = (c: TdClient) => { td = c }
export const errText = (e: unknown) => String((e as Any)?.message ?? e ?? 'error')
export function invoke<T = Any>(req: { '@type': string; [k: string]: unknown }, timeoutMs = 0): Promise<T> {
  return td ? td.invoke<T>(req, timeoutMs) : Promise.reject({ '@type': 'error', message: 'not connected yet' })
}
/** For requests whose failure doesn't matter (read marks and the like). */
export const quietly = (req: { '@type': string; [k: string]: unknown }) => { void invoke(req).catch(() => undefined) }
const updateSubs = new Set<(u: Any) => void>()
export const emitUpdate = (u: Any) => { for (const cb of updateSubs) cb(u) }
export function useUpdates(cb: (u: Any) => void) {
  const ref = useRef(cb)
  useEffect(() => { ref.current = cb })
  useEffect(() => { const f = (u: Any) => ref.current(u); updateSubs.add(f); return () => { updateSubs.delete(f) } }, [])
}
/** Resolves when the message with this temporary id has reached Telegram (true) or failed / took too long (false). */
export function delivered(tempId: number, maxMs: number): Promise<boolean> {
  return new Promise((res) => {
    const done = (ok: boolean) => { updateSubs.delete(f); window.clearTimeout(t); res(ok) }
    const f = (u: Any) => {
      if (u.old_message_id !== tempId) return
      if (u['@type'] === 'updateMessageSendSucceeded') done(true)
      if (u['@type'] === 'updateMessageSendFailed') done(false)
    }
    const t = window.setTimeout(() => done(false), maxMs)
    updateSubs.add(f)
  })
}

// ---- state shared by the screens
export const connection = live('')                     // '' = connected, else what to show
export const onlineSince = live<number | null>(null)   // to tell "agent went quiet" from "we were offline"
export const hwKeyboard = live(false)                  // a Bluetooth keyboard is connected
export const toastText = live('')
let toastTimer = 0
export function toast(text: string, ms = 0) {
  window.clearTimeout(toastTimer)
  toastText.set(text)
  if (ms) toastTimer = window.setTimeout(() => toastText.set(''), ms)
}
export const zoomed = live<string | null>(null)

// ---- files (one state per TDLib file, shared by everything that shows it)
const files = new Map<number, FileState>()
const wanted = new Set<number>()
const fileSubs = new Map<number, Set<() => void>>()
function putFile(st: FileState) { files.set(st.id, st); for (const s of fileSubs.get(st.id) ?? []) s() }
export function seedFiles(fs: Any[]) { for (const f of fs) { const st = fileStateOf(f); if (st && !files.has(st.id)) putFile(st) } }
export function fileUpdate(f: Any) {
  const st = fileStateOf(f)
  if (st && (files.has(st.id) || wanted.has(st.id))) putFile({ ...st, busy: !st.done && wanted.has(st.id) })
}
export function useFile(id: number): FileState | undefined {
  return useSyncExternalStore((cb) => {
    const set = fileSubs.get(id) ?? new Set<() => void>()
    set.add(cb); fileSubs.set(id, set)
    return () => { set.delete(cb); if (!set.size) fileSubs.delete(id) }
  }, () => files.get(id))
}
export function download(id: number, priority = 32) {
  wanted.add(id)
  putFile({ ...(files.get(id) ?? { id, size: 0, got: 0, done: false }), busy: true })
  invoke({ '@type': 'downloadFile', file_id: id, priority, offset: 0, limit: 0, synchronous: false }).then(fileUpdate).catch(() => {
    wanted.delete(id); const f = files.get(id); if (f) putFile({ ...f, busy: false })
  })
}
export const wasWanted = (id: number) => wanted.has(id)
export async function openFile(path: string, mime: string, apk: boolean) {
  try {
    const r = await TdJson.openFile({ path, mime })
    if (r?.needsPermission) toast(apk ? 'Allow “Install unknown apps” for Aircrew Go, then tap the file again.' : 'Permission needed, tap again after allowing it.')
  } catch (e) { toast(errText(e)) }
}
export const openUrl = (url: string) => { TdJson.openUrl({ url }).catch((e) => toast(errText(e), 3000)) }

/** After a long press: lifting the finger also clicks whatever has just opened under it (a menu button!). Drop that click. */
export function swallowClick() {
  const off = () => { document.removeEventListener('click', stop, true); document.removeEventListener('pointerdown', off, true) }
  const stop = (e: Event) => { e.stopPropagation(); e.preventDefault(); off() }
  document.addEventListener('click', stop, true)
  document.addEventListener('pointerdown', off, true)                 // the next touch is a new one
}

// ---- Android's back button closes whatever was opened last
const backStack: Array<{ run: () => void }> = []
export function useBack(active: boolean, run: () => void) {
  const ref = useRef(run)
  useEffect(() => { ref.current = run })
  useEffect(() => {
    if (!active) return
    const entry = { run: () => ref.current() }
    backStack.push(entry)
    return () => { const i = backStack.indexOf(entry); if (i >= 0) backStack.splice(i, 1) }
  }, [active])
}
/** @returns false when there was nothing left to close */
export function goBack(): boolean { const top = backStack[backStack.length - 1]; top?.run(); return !!top }

/** Press an agent's button. Says so when Telegram or the agent didn't take it. */
export async function pressButton(chatId: number, messageId: number, data: string): Promise<boolean> {
  try {
    const r = await invoke<Any>({ '@type': 'getCallbackQueryAnswer', chat_id: chatId, message_id: messageId,
      payload: { '@type': 'callbackQueryPayloadData', data } }, 20000)
    if (r?.text) toast(r.text, 4000)
    if (r?.url) openUrl(r.url)
    return true
  } catch (e) {
    const m = errText(e)
    diag(`button: ${m}`)
    if (/BOT_RESPONSE_TIMEOUT/.test(m)) return true     // the agent has it, it is only slow to confirm
    toast(`The button didn't work: ${m}`)
    return false
  }
}
