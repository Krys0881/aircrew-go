// One open chat. Mounted per chat (key = chat id), so nothing of one chat can leak into another.
import { memo, useEffect, useLayoutEffect, useRef, useState, type PointerEvent as RPointerEvent } from 'react'
import { MessageMarkdown } from '@aircrew/components/MessageMarkdown'
import { InboxIcon, XIcon } from '@aircrew/components/icons'
import { clearSearchHighlight, highlightSearchIn, revealRange, snippetParts } from '@aircrew/lib/searchHighlight'
import { isCallTraffic, parseWorking } from '@aircrew-shared/crewStatus'
import { chats, connection, errText, invoke, openUrl, pressButton, quietly, swallowClick, toast, useBack, useUpdates, type Any } from './core'
import { buttonsOf, contentOf, msgOf, sendErrOf, snippetOf, type Btn, type Msg } from './messages'
import type { ChatRow } from './chats'
import type { Picked } from './td'
import { Avatar } from './Avatar'
import { MediaView } from './media'
import { Composer, type ComposerApi } from './Composer'
import { WorkBar } from './Waiting'
import { crew } from './crew'
import { startCall, useCallable } from './call'
import { PhoneIcon } from './CallScreen'
import { diag } from './diag'

/** where to open: at a message (from a request, a search result, a notification), maybe replying to it */
export type Target = { messageId: number; reply?: boolean; query?: string }
export type Seed = { text: string; files: Picked[] }
/** The loaded part of the chat, oldest first. atEnd = it includes the newest message. */
type Win = { msgs: Msg[]; atEnd: boolean }
type Scroll = { to: 'end' } | { to: 'msg'; id: number; block: 'start' | 'center'; query?: string } | { to: 'seen'; id: number; part: number }

export const fmtTime = (unix: number) => new Date(unix * 1000).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
const dayOf = (unix: number) => new Date(unix * 1000).toDateString()
export const fmtDay = (unix: number) => {
  const d = new Date(unix * 1000), now = new Date()
  if (d.toDateString() === now.toDateString()) return 'Today'
  if (d.toDateString() === new Date(now.getTime() - 86400_000).toDateString()) return 'Yesterday'
  return d.toLocaleDateString([], { weekday: 'short', day: 'numeric', month: 'short', ...(d.getFullYear() === now.getFullYear() ? {} : { year: 'numeric' }) })
}
const PAGE = 30

async function page(chat: ChatRow, from: number, offset: number, limit: number): Promise<Msg[]> {
  const r = await invoke<Any>({ '@type': 'getChatHistory', chat_id: chat.id, from_message_id: from, offset, limit, only_local: false }, 20000)
  return ((r.messages ?? []) as Any[]).map((m) => msgOf(m, chat)).reverse()
}
async function newest(chat: ChatRow, atLeast: number): Promise<Msg[]> {
  let all: Msg[] = []
  for (let i = 0; i < 5 && all.length < atLeast; i++) {              // the first call often returns a single message
    const ms = await page(chat, all[0]?.id ?? 0, 0, Math.min(100, Math.max(PAGE, atLeast - all.length)))
    if (!ms.length) break
    all = [...ms.filter((m) => m.id < (all[0]?.id ?? Infinity)), ...all]
  }
  return all
}

export function Conversation({ chat, wide, listHidden, onClose, onToggleList, onWaiting, onForward, target, seed }: {
  chat: ChatRow; wide: boolean; listHidden: boolean; onClose: () => void; onToggleList: () => void; onWaiting: () => void
  onForward: (m: Msg) => void; target?: Target; seed?: Seed
}) {
  const [win, setWin] = useState<Win>({ msgs: [], atEnd: true })
  const winRef = useRef(win); winRef.current = win
  const [loaded, setLoaded] = useState(false)
  const [firstUnread, setFirstUnread] = useState(0)
  const [fresh, setFresh] = useState(0)                               // new messages below while I read further up
  const [away, setAway] = useState(false)                             // not at the bottom
  const [replyTo, setReplyTo] = useState<Msg | null>(null)
  const [menu, setMenu] = useState<Msg | null>(null)
  const [selecting, setSelecting] = useState<Msg | null>(null)
  const [flash, setFlash] = useState(0)
  const [quoted, setQuoted] = useState<Record<number, { author: string; text: string }>>({})
  const quotedAsked = useRef(new Set<number>())
  const [search, setSearch] = useState(false)
  const composer = useRef<ComposerApi | null>(null)
  const conn = connection.use()
  const waiting = crew.use().asks.filter((a) => a.chatId !== String(chat.id)).length
  const live = useRef(true)
  const callable = useCallable(chat)

  // ---- scrolling: stay at the end while I am there, never move while I read --------------------------------------
  const box = useRef<HTMLDivElement | null>(null)
  const inner = useRef<HTMLDivElement | null>(null)
  const atBottom = useRef(true)
  const plan = useRef<Scroll | null>(null)
  const pin = useRef<{ scroll: Scroll; until: number } | null>(null)  // hold a jump while pictures and code still settle
  const anchor = useRef<{ id: number; top: number } | null>(null)
  const seen = useRef<{ id: number; part: number } | null>(null)      // the message at the top edge, and how far into it
  const width = useRef(0)
  const paging = useRef({ up: false, down: false, top: false })
  const elOf = (id: number) => document.getElementById(`msg-${id}`)
  function apply(s: Scroll) {
    const el = box.current; if (!el) return
    if (s.to === 'end') { el.scrollTop = el.scrollHeight; return }
    const m = elOf(s.id); if (!m) return
    const top = m.getBoundingClientRect().top - el.getBoundingClientRect().top + el.scrollTop
    if (s.to === 'seen') { el.scrollTop = top + s.part * m.offsetHeight; return }
    if (s.query) {
      const hit = highlightSearchIn(m, s.query)[0]
      if (hit) { revealRange(el, hit); return }
    }
    el.scrollTop = s.block === 'start' || m.offsetHeight > el.clientHeight - 40 ? top - 34 : top - (el.clientHeight - m.offsetHeight) / 2
  }
  useLayoutEffect(() => {
    const el = box.current; if (!el) return
    const p = plan.current
    if (p && win.msgs.length) {
      plan.current = null; anchor.current = null
      apply(p); atBottom.current = p.to === 'end'
      pin.current = { scroll: p, until: Date.now() + 1500 }
      if (p.to === 'msg' && p.block === 'center') { setFlash(p.id); window.setTimeout(() => setFlash((f) => (f === p.id ? 0 : f)), 1600) }
    } else if (anchor.current) {
      const m = elOf(anchor.current.id)
      if (m) el.scrollTop += m.getBoundingClientRect().top - anchor.current.top
      anchor.current = null
    } else if (atBottom.current && win.atEnd) el.scrollTop = el.scrollHeight
    onScroll()
  }, [win])
  useEffect(() => {                                                   // content grows (pictures, code, edits) or the keyboard opens
    const el = box.current, c = inner.current; if (!el || !c) return
    width.current = el.clientWidth
    const ro = new ResizeObserver(() => {
      if (el.clientWidth !== width.current) {                         // folded or unfolded: every message has a new height
        width.current = el.clientWidth
        if (!atBottom.current && seen.current) {
          pin.current = { scroll: { to: 'seen', ...seen.current }, until: Date.now() + 1200 }
          window.setTimeout(onScroll, 1300)
        }
      }
      if (pin.current && pin.current.scroll.to !== 'end' && Date.now() < pin.current.until) apply(pin.current.scroll)
      else if (atBottom.current && winRef.current.atEnd) el.scrollTop = el.scrollHeight
    })
    ro.observe(el); ro.observe(c)
    return () => ro.disconnect()
  }, [])
  function holdPlace() {                                              // before adding messages above
    const el = box.current; if (!el) return
    const top = el.getBoundingClientRect().top
    for (const m of winRef.current.msgs) {
      const r = elOf(m.id)?.getBoundingClientRect()
      if (r && r.bottom > top) { anchor.current = { id: m.id, top: r.top }; return }
    }
  }
  function onScroll() {
    const el = box.current; if (!el || !winRef.current.msgs.length) return
    const w = winRef.current
    // Unfolding goes through in-between widths where a short rest of the chat already looks like its end: wait for the last one.
    if (el.clientWidth !== width.current && width.current) return
    if (pin.current?.scroll.to === 'seen' && Date.now() < pin.current.until) return
    const bottom = w.atEnd && el.scrollHeight - el.scrollTop - el.clientHeight < 60
    if (bottom && !atBottom.current) markRead(w.msgs.slice(-30))
    atBottom.current = bottom
    setAway(!bottom)
    if (!bottom) {
      const top = el.getBoundingClientRect().top
      let [lo, hi] = [0, w.msgs.length - 1]
      const rect = (i: number) => elOf(w.msgs[i].id)?.getBoundingClientRect()
      while (lo < hi) { const mid = (lo + hi) >> 1; if ((rect(mid)?.bottom ?? 0) > top) hi = mid; else lo = mid + 1 }
      const r = rect(lo)
      if (r?.height) seen.current = { id: w.msgs[lo].id, part: (top - r.top) / r.height }
    }
    if (bottom) setFresh(0)
    if (el.scrollTop < 700) void older()
    if (!w.atEnd && el.scrollHeight - el.scrollTop - el.clientHeight < 700) void newer()
  }

  // ---- loading ----------------------------------------------------------------------------------------------------
  const markRead = (ms: Msg[]) => {
    const ids = ms.filter((m) => !m.out).map((m) => m.id)
    if (ids.length && !document.hidden) quietly({ '@type': 'viewMessages', chat_id: chat.id, message_ids: ids, force_read: true })
  }
  async function older() {
    const p = paging.current, first = winRef.current.msgs[0]
    if (p.up || p.top || !first || !loaded) return
    p.up = true
    try {
      const ms = (await page(chat, first.id, 0, PAGE)).filter((m) => m.id < first.id)
      if (!live.current || winRef.current.msgs[0]?.id !== first.id) return
      if (!ms.length) { p.top = true; return }
      holdPlace()
      setWin((w) => ({ ...w, msgs: [...ms, ...w.msgs] }))
    } catch (e) { diag(`history: ${errText(e)}`) } finally { p.up = false }
  }
  async function newer() {
    const p = paging.current, last = winRef.current.msgs[winRef.current.msgs.length - 1]
    if (p.down || !last) return
    p.down = true
    try {
      const ms = (await page(chat, last.id, -PAGE, PAGE + 1)).filter((m) => m.id > last.id)
      if (!live.current) return
      holdPlace()
      setWin((w) => ({ msgs: [...w.msgs, ...ms.filter((m) => !w.msgs.some((x) => x.id === m.id))], atEnd: !ms.length }))
    } catch (e) { diag(`history: ${errText(e)}`) } finally { p.down = false }
  }
  useEffect(() => { if (loaded) onScroll() }, [loaded])                // a short page may not fill the screen
  async function toEnd() {
    clearSearchHighlight()
    if (winRef.current.atEnd) { atBottom.current = true; pin.current = null; apply({ to: 'end' }); return }
    const ms = await newest(chat, PAGE)
    if (!live.current) return
    paging.current.top = false; plan.current = { to: 'end' }
    setWin({ msgs: ms, atEnd: true })
  }
  /** Go to any message of this chat, however old. */
  async function jump(id: number, o: { block?: 'start' | 'center'; query?: string } = {}): Promise<Msg | undefined> {
    const s: Scroll = { to: 'msg', id, block: o.block ?? 'center', query: o.query }
    clearSearchHighlight()
    let m = winRef.current.msgs.find((x) => x.id === id)
    if (m) { plan.current = s; setWin((w) => ({ ...w })); return m }
    try {
      const ms = await page(chat, id, -15, PAGE)
      if (!live.current) return
      m = ms.find((x) => x.id === id)
      if (!m) { toast('This message was deleted.', 3000); if (!winRef.current.msgs.length) await toEnd(); return }
      paging.current.top = false; plan.current = s
      setWin({ msgs: ms, atEnd: ms[ms.length - 1].id >= (chat.lastMsgId ?? Infinity) })
      return m
    } catch (e) { toast(`Couldn't load it: ${errText(e)}`); return }
  }
  useEffect(() => {
    live.current = true
    quietly({ '@type': 'openChat', chat_id: chat.id })
    void (async () => {
      try {
        if (target) {
          const m = await jump(target.messageId, { query: target.query })
          if (m && target.reply) { setReplyTo(m); composer.current?.focus('reply', true) }
          if (!winRef.current.msgs.length && !plan.current) await toEnd()
        } else {
          const { unread, lastReadId } = chat
          const ms = await newest(chat, Math.min(100, Math.max(PAGE, unread + 8)))
          if (!live.current) return
          const first = unread > 0 ? ms.find((m) => !m.out && m.id > lastReadId) : undefined
          if (first && ms[0]?.id !== first.id) { setFirstUnread(first.id); plan.current = { to: 'msg', id: first.id, block: 'start' } }
          else plan.current = { to: 'end' }
          setWin({ msgs: ms, atEnd: true })
          markRead(ms.slice(-50))
        }
      } catch (e) { toast(`Couldn't load this chat: ${errText(e)}`) } finally { if (live.current) setLoaded(true) }
    })()
    return () => { live.current = false; clearSearchHighlight(); quietly({ '@type': 'closeChat', chat_id: chat.id }) }
  }, [])
  // Back in the app: Telegram told us nothing about this chat while the page slept. Take the newest messages as they
  // are now and keep what was loaded before them (0.5.3: a message being sent must not vanish).
  useEffect(() => {
    const onVis = () => {
      if (document.hidden) { quietly({ '@type': 'closeChat', chat_id: chat.id }); return }   // so its messages notify
      quietly({ '@type': 'openChat', chat_id: chat.id })
      if (!winRef.current.atEnd) return
      void newest(chat, PAGE).then((ms) => {
        if (!live.current || !ms.length) return
        setWin((w) => {
          const have = w.msgs.some((m) => m.id >= ms[0].id)           // no hole between the old part and the new one
          const mine = w.msgs.filter((m) => m.state && !ms.some((x) => x.id === m.id))
          if (!have) paging.current.top = false
          const list = [...(have ? w.msgs.filter((m) => m.id < ms[0].id && !m.state) : []), ...ms, ...mine]
          return { msgs: list, atEnd: true }
        })
        if (atBottom.current) markRead(ms)
      }).catch((e) => diag(`resume: ${errText(e)}`))
    }
    document.addEventListener('visibilitychange', onVis)
    return () => document.removeEventListener('visibilitychange', onVis)
  }, [])

  // ---- live updates ------------------------------------------------------------------------------------------------
  const patch = (id: number, f: (m: Msg) => Msg) => setWin((w) => (w.msgs.some((m) => m.id === id) ? { ...w, msgs: w.msgs.map((m) => (m.id === id ? f(m) : m)) } : w))
  useUpdates((u) => {
    if ((u.chat_id ?? u.message?.chat_id) !== chat.id || document.hidden) return
    switch (u['@type']) {
      case 'updateNewMessage': {
        const nm = msgOf(u.message, chat)
        const talk = isCallTraffic(nm.plain)                          // a phone call goes on: nothing to see here
        if (nm.out && !talk && !winRef.current.atEnd) { void toEnd(); return }
        if (nm.out && !talk) atBottom.current = true
        if (!nm.out && !atBottom.current && !parseWorking(nm.plain) && !talk) setFresh((n) => n + 1)
        if (!winRef.current.atEnd) return
        setWin((w) => (w.msgs.some((x) => x.id === nm.id) ? w : { ...w, msgs: [...w.msgs, nm] }))
        if (atBottom.current) markRead([nm])
        break
      }
      // Agents stream: they send "⏳ working…" and edit it until the answer is there (0.4.1)
      case 'updateMessageContent': patch(u.message_id, (m) => ({ ...m, ...contentOf(u.new_content) })); break
      case 'updateMessageEdited': patch(u.message_id, (m) => ({ ...m, buttons: buttonsOf(u.reply_markup) })); break
      case 'updateDeleteMessages': if (u.is_permanent) {
        const gone = new Set(u.message_ids as number[])
        setWin((w) => (w.msgs.some((m) => gone.has(m.id)) ? { ...w, msgs: w.msgs.filter((m) => !gone.has(m.id)) } : w))
      } break
      case 'updateMessageSendSucceeded': patch(u.old_message_id, () => msgOf(u.message, chat)); break
      case 'updateMessageSendFailed': patch(u.old_message_id, () => ({ ...msgOf(u.message, chat), state: 'failed', err: sendErrOf(u.error ?? u) })); break
    }
  })
  useEffect(() => {                                                   // quotes of messages that aren't loaded
    const have = new Set(win.msgs.map((m) => m.id))
    for (const m of win.msgs) {
      const t = m.replyTo
      if (t === undefined || have.has(t) || quotedAsked.current.has(t)) continue
      quotedAsked.current.add(t)
      void invoke<Any>({ '@type': 'getRepliedMessage', chat_id: chat.id, message_id: m.id }).then((r) => {
        const x = msgOf(r, chat); setQuoted((p) => ({ ...p, [t]: { author: x.author, text: snippetOf(x) } }))
      }).catch(() => undefined)
    }
  }, [win.msgs])

  // ---- what I can do with a message ----------------------------------------------------------------------------------
  const act = useRef<Actions>(null as unknown as Actions)
  act.current = {
    menu: (m) => { swallowClick(); window.getSelection()?.removeAllRanges(); setMenu(m) },
    jump: (id) => { void jump(id) },
    press: async (m, b) => {
      if (b.insert !== undefined) { composer.current?.fill(b.insert); return }
      if (b.url) { openUrl(b.url); return }
      if (b.data) await pressButton(chat.id, m.id, b.data)
    },
    retry: (m) => {
      invoke<Any>({ '@type': 'resendMessages', chat_id: chat.id, message_ids: [m.id] }, 15000).then((r) => {
        const nm = (r?.messages as Any[] | undefined)?.find(Boolean); if (nm) patch(m.id, () => msgOf(nm, chat))
      }).catch((e) => toast(`Couldn't resend: ${errText(e)}`))
    },
  }
  function startReply(m: Msg) { setMenu(null); setReplyTo(m); composer.current?.focus('reply', true) }
  async function copyText(m: Msg) {
    setMenu(null)
    const t = m.plain || m.md
    try { await navigator.clipboard.writeText(t) } catch {
      const ta = document.createElement('textarea'); ta.value = t; document.body.appendChild(ta); ta.select()
      document.execCommand('copy'); ta.remove()
    }
    toast('Copied.', 1500)
  }
  useBack(!!menu, () => setMenu(null))
  useBack(!!selecting, () => setSelecting(null))
  useBack(search, () => setSearch(false))
  useBack(!!replyTo, () => setReplyTo(null))

  const shown = win.msgs.filter((m) => !isCallTraffic(m.plain))
  return (
    <div className="conversation go-conv">
      <div className="conv-head">
        {!wide && <button className="go-icon-btn" onClick={onClose} aria-label="Back">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><polyline points="15 18 9 12 15 6" /></svg></button>}
        {wide && <button className="go-icon-btn" onClick={onToggleList} aria-label={listHidden ? 'Show chats' : 'Hide chats'}>
          <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">
            <rect x="3" y="4" width="18" height="16" rx="3" /><line x1="9" y1="4" x2="9" y2="20" />
            {listHidden ? <polyline points="13 10 15 12 13 14" /> : <polyline points="15 10 13 12 15 14" />}
          </svg></button>}
        <Avatar row={chat} size={28} />
        <span className="conv-title">{chat.title}</span>
        {waiting > 0 && (!wide || listHidden) && <button className="go-waitchip" onClick={onWaiting} aria-label={`${waiting} waiting for you`}><InboxIcon size={15} />{waiting}</button>}
        {callable && <button className="go-icon-btn go-head-search" onClick={() => void startCall(chat)} aria-label={`Call ${chat.title}`}><PhoneIcon size={18} /></button>}
        <button className="go-icon-btn go-head-search" onClick={() => setSearch((s) => !s)} aria-label="Search in this chat"><SearchIcon /></button>
      </div>
      {conn && <div className="go-conn">{conn}</div>}
      {search && <ChatSearch chat={chat} onClose={() => setSearch(false)} onPick={(id, query) => { setSearch(false); void jump(id, { query }) }} />}
      <div className="conv-scroll" ref={box} onScroll={onScroll} onPointerDown={() => { pin.current = null }} onWheel={() => { pin.current = null }}>
        <div className="go-msgs" ref={inner}>
          {!shown.length && loaded && <div className="empty">No messages yet</div>}
          {shown.map((m, i) => {
            const t = m.replyTo === undefined ? undefined : win.msgs.find((x) => x.id === m.replyTo)
            const q = m.replyTo === undefined ? undefined : t ? { author: t.author, text: snippetOf(t) } : quoted[m.replyTo]
            const prev = shown[i - 1]
            return <div key={m.id} className="go-slot">
              {(!prev || dayOf(prev.date) !== dayOf(m.date)) && <div className="go-day"><span>{fmtDay(m.date)}</span></div>}
              {firstUnread === m.id && <div className="go-new"><span>New</span></div>}
              <MsgView m={m} flash={flash === m.id} qAuthor={q?.author} qText={m.quote || q?.text} act={act} />
            </div>
          })}
        </div>
      </div>
      <div className="go-float">
        {away && <button className={`go-down${fresh ? ' some' : ''}`} onClick={() => void toEnd()} aria-label="To the newest message">↓{fresh > 0 && <b>{fresh}</b>}</button>}
      </div>
      <WorkBar chatId={chat.id} onShow={(id) => void jump(id)} />
      <Composer ref={composer} chat={chat} replyTo={replyTo} onReplyDone={() => setReplyTo(null)} onJump={(id) => void jump(id)} seed={seed}
        onSent={() => { atBottom.current = true; void toEnd() }} />
      {menu && <div className="go-sheet-bg" onClick={() => setMenu(null)}>
        <div className="go-sheet" onClick={(e) => e.stopPropagation()}>
          <div className="go-sheet-preview"><span className="go-quote-who">{menu.author}</span><span className="go-quote-text">{snippetOf(menu)}</span></div>
          {!menu.state && <button className="go-sheet-btn" onClick={() => startReply(menu)}>↩&nbsp; Reply</button>}
          {(menu.plain || menu.md) && <button className="go-sheet-btn" onClick={() => void copyText(menu)}>⧉&nbsp; Copy text</button>}
          {menu.md && <button className="go-sheet-btn" onClick={() => { setSelecting(menu); setMenu(null) }}>▤&nbsp; Select a part</button>}
          {!menu.state && <button className="go-sheet-btn" onClick={() => { onForward(menu); setMenu(null) }}>→&nbsp; Forward</button>}
          <DeleteButton key={menu.id} onDelete={() => {
            const id = menu.id; setMenu(null)
            invoke({ '@type': 'deleteMessages', chat_id: chat.id, message_ids: [id], revoke: true }).catch((e) => toast(`Couldn't delete it: ${errText(e)}`))
          }} />
          <button className="go-sheet-btn muted" onClick={() => setMenu(null)}>Cancel</button>
        </div></div>}
      {selecting && <div className="go-select">
        <div className="go-select-head"><span>Select a part</span><button className="go-icon-btn" onClick={() => setSelecting(null)} aria-label="Close"><XIcon size={18} /></button></div>
        <div className="go-select-body"><MessageMarkdown text={selecting.md} /></div>
      </div>}
    </div>)
}

type Actions = { menu: (m: Msg) => void; jump: (id: number) => void; press: (m: Msg, b: Btn) => Promise<void>; retry: (m: Msg) => void }

/** memo: while an agent streams, only its own message is drawn again. */
const MsgView = memo(function MsgView({ m, flash, qAuthor, qText, act }: {
  m: Msg; flash: boolean; qAuthor?: string; qText?: string; act: { readonly current: Actions }
}) {
  const [busy, setBusy] = useState('')
  const hold = useRef(0)
  const at = useRef({ x: 0, y: 0 })
  const end = () => { if (hold.current) { window.clearTimeout(hold.current); hold.current = 0 } }
  useEffect(() => end, [])
  function down(e: RPointerEvent) {
    if (e.pointerType === 'mouse') return                             // mouse: right-click opens the menu
    end(); at.current = { x: e.clientX, y: e.clientY }
    hold.current = window.setTimeout(() => { hold.current = 0; act.current.menu(m) }, 450)
  }
  const move = (e: RPointerEvent) => { if (Math.abs(e.clientX - at.current.x) > 10 || Math.abs(e.clientY - at.current.y) > 10) end() }
  async function press(b: Btn, k: string) {
    if (busy) return
    setBusy(k)
    try { await act.current.press(m, b) } finally { setBusy('') }
  }
  return (
    <div id={`msg-${m.id}`} className={`msg ${m.out ? 'out' : 'in'}${flash ? ' go-flash' : ''}`}
      onContextMenu={(e) => { e.preventDefault(); end(); act.current.menu(m) }}
      onPointerDown={down} onPointerMove={move} onPointerUp={end} onPointerCancel={end}>
      <div className="bubble">
        <div className="msg-head"><span className="author">{m.author}</span><span className="time">{fmtTime(m.date)}</span>
          {m.out && <span className={`go-st${m.state ? ` ${m.state}` : ''}`} title={m.state ?? 'sent'}>{m.state === 'pending' ? '🕓' : m.state === 'failed' ? '⚠️' : '✓'}</span>}</div>
        {m.replyTo !== undefined && <div className="go-quote" onClick={() => act.current.jump(m.replyTo!)}>
          <span className="go-quote-who">{qAuthor ?? 'Reply'}</span><span className="go-quote-text">{qText || '…'}</span></div>}
        {m.media && <MediaView media={m.media} />}
        {m.md && <MessageMarkdown text={m.md} />}
        {m.state === 'failed' && <div className="go-failed">Not sent{m.err ? `: ${m.err}` : ''}
          <button className="go-retry" onClick={() => act.current.retry(m)}>Retry</button></div>}
        {m.buttons && <div className="msg-buttons">{m.buttons.map((row, i) => (
          <div key={i} className="msg-btn-row">{row.map((b, j) => (
            <button key={j} className={`msg-btn${busy === `${i}.${j}` ? ' busy' : ''}`} disabled={!!busy} onClick={() => void press(b, `${i}.${j}`)}>{b.text}</button>))}</div>))}</div>}
      </div>
    </div>)
})

function DeleteButton({ onDelete }: { onDelete: () => void }) {
  const [sure, setSure] = useState(false)
  return <button className="go-sheet-btn danger" onClick={() => (sure ? onDelete() : setSure(true))}>🗑&nbsp; {sure ? 'Delete it for good? Tap again' : 'Delete'}</button>
}

export function SearchIcon() {
  return <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round"><circle cx="11" cy="11" r="7" /><line x1="16.5" y1="16.5" x2="21" y2="21" /></svg>
}

/** the found words, marked */
export function Hit({ text, query }: { text: string; query: string }) {
  return <>{snippetParts(text, query, 90).map((p, i) => (p.hit ? <mark key={i}>{p.text}</mark> : <span key={i}>{p.text}</span>))}</>
}

function ChatSearch({ chat, onPick, onClose }: { chat: ChatRow; onPick: (id: number, query: string) => void; onClose: () => void }) {
  const [q, setQ] = useState('')
  const [found, setFound] = useState<Msg[] | null>(null)
  useEffect(() => {
    const s = q.trim()
    if (s.length < 2) { setFound(null); return }
    let on = true
    const t = window.setTimeout(() => {
      invoke<Any>({ '@type': 'searchChatMessages', chat_id: chat.id, query: s, from_message_id: 0, offset: 0, limit: 50 }, 15000)
        .then((r) => { if (on) setFound(((r?.messages ?? []) as Any[]).map((m) => msgOf(m, chats.rows.get(chat.id)))) })
        .catch((e) => { if (on) toast(`Search didn't work: ${errText(e)}`, 4000) })
    }, 250)
    return () => { on = false; window.clearTimeout(t) }
  }, [q])
  return <div className="go-search">
    <div className="go-search-bar"><input className="search" autoFocus placeholder="Search in this chat…" value={q} onChange={(e) => setQ(e.target.value)} />
      <button className="go-icon-btn" onClick={onClose} aria-label="Close search"><XIcon size={18} /></button></div>
    {found && <div className="go-hits">{!found.length && <div className="empty">Nothing found</div>}
      {found.map((m) => <button key={m.id} className="go-hit" onClick={() => onPick(m.id, q.trim())}>
        <span className="go-hit-head"><b>{m.author}</b><span>{fmtDay(m.date)} {fmtTime(m.date)}</span></span>
        <span className="go-hit-text"><Hit text={plainText(m)} query={q.trim()} /></span></button>)}</div>}
  </div>
}
const plainText = (m: Msg) => (m.plain || snippetOf(m)).replace(/\s+/g, ' ')
