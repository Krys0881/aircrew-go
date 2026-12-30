// A phone call with an agent (0.7.0). The call itself runs in Android (CallEngine.java and its neighbours), so it goes
// on while this page sleeps; here is only what the screen shows and the buttons.
import { useEffect, useState } from 'react'
import { errText, invoke, live, toast, useUpdates, type Any } from './core'
import { TdJson, type CallState } from './td'
import type { ChatRow } from './chats'
import { diag } from './diag'

export const call = live<CallState | null>(null)
export const micLevel = live(0)
/** the big call screen, or only the bar at the top (to tap Yes on a card while talking) */
export const callOpen = live(false)
let closing = 0

function set(s: CallState | null) {
  if (s && call.get()?.id !== s.id) { window.clearTimeout(closing); callOpen.set(true) }
  if (s?.state === 'ended') {
    micLevel.set(0)
    window.clearTimeout(closing)
    closing = window.setTimeout(() => { if (call.get()?.id === s.id) { call.set(null); callOpen.set(false) } }, s.note ? 4000 : 1200)
  }
  call.set(s)
}
/** Listen to Android. Also picks up a call that was going on before this page started. */
export function wireCalls(): () => void {
  const handles = [TdJson.addListener('call', (e) => set(e.call)), TdJson.addListener('callLevel', (e) => micLevel.set(e.v))]
  const ask = () => { if (!document.hidden) TdJson.callState().then((r) => { if (r.call) set(r.call); else if (call.get() && call.get()?.state !== 'ended') { call.set(null); callOpen.set(false) } }).catch(() => undefined) }
  ask()
  document.addEventListener('visibilitychange', ask)
  return () => { for (const h of handles) void h.then((x) => x.remove()); document.removeEventListener('visibilitychange', ask) }
}

export async function startCall(chat: ChatRow) {
  if (call.get()) { callOpen.set(true); return }
  diag(`call: chat=${chat.id}`)
  try { await TdJson.callStart({ chatId: chat.id, name: shortName(chat.title) }) } catch (e) { toast(errText(e), 5000) }
}
export const callDo = (what: 'end' | 'mute' | 'unmute' | 'interrupt' | 'resume' | 'route', id = 0) => { void TdJson.callDo({ what, id }).catch((e) => toast(errText(e), 4000)) }

/** "Ada - The Architect" → "Ada" */
export const shortName = (title: string) => title.split(' - ')[0]

/** Can this agent take calls? Its bot then has a /call command. */
const known = new Map<number, boolean>()
export function useCallable(chat: ChatRow): boolean {
  const id = chat.kind === 'bot' && chat.ownedBot ? chat.userId : undefined
  const [can, setCan] = useState(() => !!id && !!known.get(id))
  const learn = (info: Any | undefined) => {
    const yes = ((info?.bot_info?.commands ?? []) as Any[]).some((c) => c.command === 'call')
    known.set(id!, yes); setCan(yes)
  }
  // Telegram answers from its memory first; the news comes as an update
  useUpdates((u) => { if (id && u['@type'] === 'updateUserFullInfo' && u.user_id === id) learn(u.user_full_info) })
  useEffect(() => {
    if (!id) return
    let on = true
    invoke<Any>({ '@type': 'getUserFullInfo', user_id: id }).then((r) => { if (on) learn(r) }).catch(() => undefined)
    return () => { on = false }
  }, [id])
  return can
}
