// Who is working on what, and what waits for me — read from the agents' messages by the Mac app's own tracker
// (ai-gram src/main/tdlib/crewTracker.ts, formats in ai-gram docs/AGENT_CONVENTIONS.md §1 and §4).
import { useEffect, useState } from 'react'
import { CrewTracker, type CrewStatus, type CrewWork, type TrackedMessage } from '@aircrew-crew'
import { fmtMinutes, parseAsk, STALE_AFTER_MS } from '@aircrew-shared/crewStatus'
import { chats, invoke, live, type Any } from './core'
import { buttonsOf, plainOf } from './messages'
import { diag } from './diag'

export const crew = live<CrewStatus>({ work: [], asks: [] })
let timer = 0
const publish = () => { if (!timer) timer = window.setTimeout(() => { timer = 0; crew.set(tracker.snapshot()) }, 80) }
const isCrew = (id: string) => !!chats.rows.get(Number(id))?.ownedBot
const tracker = new CrewTracker(isCrew, publish)

const buttons = (rm: Any | undefined) => buttonsOf(rm)?.map((r) => r.map((b) => ({ text: b.text, kind: b.data ? 'callback' : 'other', data: b.data })))
const tracked = (m: Any): TrackedMessage => ({ id: String(m.id), text: plainOf(m.content), date: m.date ?? 0, editDate: m.edit_date ?? 0,
  outgoing: !!m.is_outgoing, buttons: buttons(m.reply_markup) })

export function crewUpdate(u: Any) {
  switch (u['@type']) {
    case 'updateNewMessage': tracker.message(String(u.message.chat_id), tracked(u.message)); break
    case 'updateMessageContent': tracker.content(String(u.chat_id), String(u.message_id), plainOf(u.new_content)); break
    case 'updateMessageEdited': tracker.buttons(String(u.chat_id), String(u.message_id), buttons(u.reply_markup)); break
    case 'updateDeleteMessages': if (u.is_permanent && !u.from_cache) tracker.deleted(String(u.chat_id), (u.message_ids as number[]).map(String)); break
  }
}

let scannedAt = 0
/** Ask Telegram for the truth: at start, back in the app, and now and then. Requests can be older than the last messages. */
export async function scanCrew(maxAgeMs = 0) {
  if (Date.now() - scannedAt < maxAgeMs) return
  scannedAt = Date.now()
  const mine = [...chats.rows.values()].filter((r) => r.ownedBot)
  for (const r of mine) {
    const recent = await invoke<Any>({ '@type': 'getChatHistory', chat_id: r.id, from_message_id: 0, offset: 0, limit: 15, only_local: false }, 20000).catch(() => null)
    const msgs = (recent?.messages ?? []) as Any[]
    if (!msgs.length) continue
    tracker.scannedRecent(String(r.id), msgs.map(tracked))
    await scanAsks(r.id)
  }
  const s = tracker.snapshot()
  diag(`crew: ${mine.length} agents, ${s.work.length} working, ${s.asks.length} waiting for me`)
}

/**
 * Every open request of a chat, however old (same as scanAsks in the Mac app's client.ts). Found by the 🙋 each card
 * starts with: with a sender_id the search finds NOTHING in a private chat, and "Needs your" is in too many messages.
 */
async function scanAsks(chatId: number) {
  const found: Any[] = []
  for (let page = 0, from = 0; page < 4; page++) {
    const res = await invoke<Any>({ '@type': 'searchChatMessages', chat_id: chatId, query: '🙋', from_message_id: from, offset: 0, limit: 100 }, 20000).catch(() => null)
    found.push(...((res?.messages ?? []) as Any[]))
    from = res?.next_from_message_id ?? 0
    if (!from) break
  }
  // the ones we know but did not find: look at the messages themselves
  const have = new Set(found.map((m) => String(m.id)))
  const missed = tracker.asksOf(String(chatId)).map((a) => a.messageId).filter((id) => !have.has(id))
  let gone: string[] = []
  if (missed.length) {
    const res = await invoke<Any>({ '@type': 'getMessages', chat_id: chatId, message_ids: missed.map(Number) }, 20000).catch(() => null)
    if (res?.messages) {
      const there = (res.messages as Array<Any | null>).filter((m): m is Any => !!m)
      found.push(...there)
      gone = missed.filter((id) => !there.some((m) => String(m.id) === id))
    }
  }
  tracker.scannedAsks(String(chatId), found.map(tracked).filter((m) => parseAsk(m.text) || missed.includes(m.id)), gone)
}

export function useNow(everyMs = 10_000): number {
  const [now, setNow] = useState(Date.now())
  useEffect(() => { const t = window.setInterval(() => setNow(Date.now()), everyMs); return () => window.clearInterval(t) }, [everyMs])
  return now
}
/** "12 min"; empty when the agent doesn't say */
export const workTime = (w: CrewWork, now: number) => (w.startedAt === null ? '' : fmtMinutes(Math.floor(Math.max(0, now - w.startedAt) / 60_000)))
/** Minutes without a sign of life, 0 when all is well (or when we haven't been online long enough to know). */
export function silentMinutes(w: CrewWork, now: number, since: number | null): number {
  if (w.startedAt === null || since === null || now - since < 2 * 60_000) return 0
  const quiet = now - w.updatedAt
  return quiet > STALE_AFTER_MS ? Math.floor(quiet / 60_000) : 0
}
