import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import type { CrewAsk } from '@aircrew-crew'
import { BotIcon, InboxIcon, MuteIcon, PinIcon, SettingsIcon } from '@aircrew/components/icons'
import { fmtAge } from '@aircrew-shared/crewStatus'
import { chats, invoke, onlineSince, quietly, swallowClick, useBack, type Any } from './core'
import { crew, silentMinutes, useNow, workTime } from './crew'
import type { ChatRow } from './chats'
import { Avatar } from './Avatar'
import { WaitingList } from './Waiting'
import { Hit, fmtDay } from './Conversation'
import { plainOf } from './messages'

// Same markup + class names as the Mac app's ChatList (ai-gram/src/renderer/components/ChatList.tsx),
// styled by the Mac app's own styles.css.
export type Scope = 'crew' | 'all' | 'waiting'

/** Second line of a row: what the agent is doing, else what it is waiting for, else the last message. */
function RowLine({ c, now }: { c: ChatRow; now: number }) {
  const { work, asks } = crew.use()
  const since = onlineSince.use()
  const w = c.ownedBot ? work.find((x) => x.chatId === String(c.id)) : undefined
  if (w) {
    const quiet = silentMinutes(w, now, since)
    return <div className={`line2 row-work${quiet ? ' quiet' : ''}`}><span className="work-dot" />
      {quiet ? `No sign of life for ${quiet} min` : [w.title || 'Working…', workTime(w, now)].filter(Boolean).join(' · ')}</div>
  }
  const mine = c.ownedBot ? asks.filter((a) => a.chatId === String(c.id)) : []
  if (mine.length) return <div className="line2 row-ask"><span className="work-dot" />
    {mine.length > 1 ? `${mine.length} things need you` : mine[0].kind === 'yes' ? 'Needs your yes' : 'Needs your answer'} · {fmtAge(now / 1000 - mine[0].date)}</div>
  return <div className="line2">{c.lastOut ? 'You: ' : ''}{c.lastText || '—'}</div>
}

export function ChatList({ rows, selected, scope, onScope, onOpen, onOpenAt, onSettings, banner, hidden }: {
  rows: ChatRow[]; selected?: number; scope: Scope; onScope: (s: Scope) => void; onOpen: (r: ChatRow) => void
  onOpenAt: (chatId: number, messageId: number, o: { reply?: boolean; query?: string }) => void; onSettings: () => void; banner?: ReactNode; hidden?: boolean
}) {
  const crewCount = rows.filter((r) => r.ownedBot).length
  const waiting = crew.use().asks.length
  const now = useNow(20_000)
  const [q, setQ] = useState('')
  const [hits, setHits] = useState<Any[] | null>(null)
  const [sheet, setSheet] = useState<ChatRow | null>(null)
  const query = q.trim()
  useBack(!!query, () => setQ(''))
  useBack(!!sheet, () => setSheet(null))
  const shown = useMemo(() => {
    const s = query.toLowerCase()
    if (s) return rows.filter((r) => r.title.toLowerCase().includes(s))
    return scope === 'crew' ? rows.filter((r) => r.ownedBot) : rows
  }, [rows, scope, query])
  useEffect(() => {                                                   // messages of all chats
    setHits(null)
    if (query.length < 3) return
    let on = true
    const t = window.setTimeout(() => {
      invoke<Any>({ '@type': 'searchMessages', query, offset: '', limit: 30, min_date: 0, max_date: 0 }, 15000)
        .then((r) => { if (on) setHits((r?.messages ?? []) as Any[]) }).catch(() => { if (on) setHits([]) })
    }, 350)
    return () => { on = false; window.clearTimeout(t) }
  }, [query])
  const hold = useRef(0)
  const release = () => { window.clearTimeout(hold.current); hold.current = 0 }
  const more = (c: ChatRow) => { release(); swallowClick(); setSheet(c) }

  return (
    <div className="chatlist go-list" hidden={hidden}>
      <div className="go-top">
        <img className="go-logo" src="/logo.png" alt="" />
        <span className="go-brand">Aircrew <span className="go-word">Go</span></span>
        <button className="go-icon-btn go-gear" onClick={onSettings} aria-label="Settings"><SettingsIcon size={19} /></button>
      </div>
      {banner}
      <div className="toolbar"><input className="search" placeholder="Search chats and messages…" value={q} onChange={(e) => setQ(e.target.value)} /></div>
      {!query && <div className="chatfilter"><div className="seg cf-seg">
        <button className={`seg-btn${scope === 'all' ? ' active' : ''}`} onClick={() => onScope('all')}>All</button>
        <button className={`seg-btn cf-crew-btn${scope === 'crew' ? ' active' : ''}`} onClick={() => onScope('crew')}><BotIcon size={13} /> My crew</button>
        <button className={`seg-btn go-waitseg${waiting ? ' some' : ''}${scope === 'waiting' ? ' active' : ''}`} onClick={() => onScope('waiting')}>
          <InboxIcon size={13} /> Waiting{waiting ? ` · ${waiting}` : ''}</button>
      </div></div>}
      {scope === 'waiting' && !query ? <div className="rows go-waiting"><WaitingList onOpen={(a: CrewAsk, reply) => onOpenAt(Number(a.chatId), Number(a.messageId), { reply })} /></div>
        : <div className="rows">
          {!rows.length && <div className="empty">Loading your chats…</div>}
          {rows.length > 0 && !shown.length && !query && <div className="empty">No bots you own yet.</div>}
          {shown.map((c) => (
            <div key={c.id} className={`row${selected === c.id ? ' active' : ''}`} onClick={() => onOpen(c)}
              onContextMenu={(e) => { e.preventDefault(); more(c) }}
              onPointerDown={(e) => { if (e.pointerType === 'mouse') return; release(); hold.current = window.setTimeout(() => more(c), 450) }}
              onPointerMove={(e) => { if (Math.abs(e.movementX) + Math.abs(e.movementY) > 6) release() }} onPointerUp={release} onPointerCancel={release}>
              <Avatar row={c} />
              <div className="meta">
                <div className="line1">
                  {c.pinned && <span className="chip-ico chip-pin"><PinIcon size={12} /></span>}
                  <span className="title">{c.title}</span>
                  {c.muted && <span className="chip-ico"><MuteIcon size={13} /></span>}
                  {c.kind === 'bot' && <span className="badge">BOT</span>}
                  {c.kind === 'group' && <span className="badge badge-group">GROUP</span>}
                </div>
                <RowLine c={c} now={now} />
              </div>
              {c.unread > 0 ? <div className={`unread${c.muted ? ' muted' : ''}`}>{c.unread > 99 ? '99+' : c.unread}</div>
                : c.markedUnread && <div className={`unread dot${c.muted ? ' muted' : ''}`} />}
            </div>))}
          {hits && hits.length > 0 && <div className="gr-header">Messages</div>}
          {hits?.map((m) => (
            <button key={`${m.chat_id}:${m.id}`} className="go-hit" onClick={() => onOpenAt(m.chat_id, m.id, { query })}>
              <span className="go-hit-head"><b>{chats.rows.get(m.chat_id)?.title ?? 'Chat'}</b><span>{fmtDay(m.date)}</span></span>
              <span className="go-hit-text">{m.is_outgoing ? 'You: ' : ''}<Hit text={plainOf(m.content).replace(/\s+/g, ' ')} query={query} /></span>
            </button>))}
          {query && !shown.length && hits && !hits.length && <div className="empty">Nothing found</div>}
        </div>}
      {!query && scope !== 'waiting' && <div className="statusbar">{scope === 'crew' ? `${crewCount} agents` : `${rows.length} chats`}</div>}
      {sheet && <div className="go-sheet-bg" onClick={() => setSheet(null)}><div className="go-sheet" onClick={(e) => e.stopPropagation()}>
        <div className="go-sheet-preview"><span className="go-quote-who">{sheet.title}</span></div>
        <button className="go-sheet-btn" onClick={() => {
          quietly({ '@type': 'setChatNotificationSettings', chat_id: sheet.id, notification_settings: { '@type': 'chatNotificationSettings',
            use_default_mute_for: false, mute_for: sheet.muted ? 0 : 946080000, use_default_sound: true, use_default_show_preview: true, use_default_mute_stories: true,
            use_default_story_sound: true, use_default_show_story_poster: true, use_default_disable_pinned_message_notifications: true, use_default_disable_mention_notifications: true } })
          setSheet(null) }}>{sheet.muted ? 'Sound on again' : 'Mute'}</button>
        <button className="go-sheet-btn" onClick={() => {
          quietly({ '@type': 'toggleChatIsPinned', chat_list: { '@type': 'chatListMain' }, chat_id: sheet.id, is_pinned: !sheet.pinned }); setSheet(null) }}>{sheet.pinned ? 'Unpin' : 'Pin to the top'}</button>
        <button className="go-sheet-btn" onClick={() => {
          if (sheet.unread > 0 && sheet.lastMsgId) quietly({ '@type': 'viewMessages', chat_id: sheet.id, message_ids: [sheet.lastMsgId], source: { '@type': 'messageSourceChatList' }, force_read: true })
          else quietly({ '@type': 'toggleChatIsMarkedAsUnread', chat_id: sheet.id, is_marked_as_unread: !sheet.markedUnread })
          setSheet(null) }}>{sheet.unread > 0 || sheet.markedUnread ? 'Mark as read' : 'Mark as unread'}</button>
        <button className="go-sheet-btn muted" onClick={() => setSheet(null)}>Cancel</button>
      </div></div>}
    </div>)
}

/** Choose who gets it: for Forward, and for what another app shares. Agents first. */
export function ChatPicker({ title, detail, rows, onPick, onClose }: { title: string; detail: string; rows: ChatRow[]; onPick: (r: ChatRow) => void; onClose: () => void }) {
  const [q, setQ] = useState('')
  useBack(true, onClose)
  const s = q.trim().toLowerCase()
  const list = [...rows.filter((r) => r.ownedBot), ...rows.filter((r) => !r.ownedBot)].filter((r) => !s || r.title.toLowerCase().includes(s)).slice(0, 60)
  return (
    <div className="go-picker chatlist">
      <div className="go-top"><span className="go-brand">{title}</span><button className="go-icon-btn go-gear" onClick={onClose}>Cancel</button></div>
      <div className="go-picker-detail">{detail}</div>
      <div className="toolbar"><input className="search" placeholder="Search chats…" value={q} onChange={(e) => setQ(e.target.value)} /></div>
      <div className="rows">{list.map((c) => <div key={c.id} className="row" onClick={() => onPick(c)}><Avatar row={c} />
        <div className="meta"><div className="line1"><span className="title">{c.title}</span>{c.kind === 'bot' && <span className="badge">BOT</span>}</div></div></div>)}</div>
    </div>)
}
