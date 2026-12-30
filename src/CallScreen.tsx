// On the phone with an agent: who, since when, who talks now, what was understood and what is being said.
import { useEffect, useState, type ReactNode } from 'react'
import { InboxIcon, MicIcon } from '@aircrew/components/icons'
import { chats, download, invoke, useBack, useFile, type Any } from './core'
import { crew, useNow } from './crew'
import { call, callDo, callOpen, micLevel } from './call'
import type { CallState } from './td'
import { Avatar } from './Avatar'
import type { ChatRow } from './chats'

const clock = (ms: number) => { const s = Math.max(0, Math.floor(ms / 1000)); return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}` }
const WORDS: Record<CallState['state'], string> = { ringing: 'Calling…', listening: 'Listening', hearing: 'Listening', thinking: 'Thinking…', speaking: 'Speaking', hold: 'On hold', ended: 'Call ended' }
const statusOf = (c: CallState) => (c.muted && (c.state === 'listening' || c.state === 'hearing') ? 'You are muted' : WORDS[c.state])

export function CallScreen({ onWaiting }: { onWaiting: () => void }) {
  const c = call.use(), open = callOpen.use()
  if (!c) return null
  return open ? <Big c={c} onWaiting={() => { callOpen.set(false); onWaiting() }} /> : <Bar c={c} />
}

function Timer({ c }: { c: CallState }) {
  const now = useNow(500)
  const [end, setEnd] = useState(0)
  useEffect(() => { if (c.state === 'ended') setEnd(Date.now()) }, [c.state])
  return c.since ? <span className="call-time">{clock((end || now) - c.since)}</span> : null
}

/** the call goes on, the app is free: a bar on top, a tap brings the call back */
function Bar({ c }: { c: CallState }) {
  return <button className={`call-bar ${c.state}`} onClick={() => callOpen.set(true)}>
    <span className="call-dot" /><b>{c.name}</b><span>{statusOf(c)}</span><Timer c={c} /><i>Back to the call</i></button>
}

function Big({ c, onWaiting }: { c: CallState; onWaiting: () => void }) {
  const row = chats.rows.get(c.chatId)
  const level = micLevel.use()
  const waiting = crew.use().asks.length
  const [routes, setRoutes] = useState(false)
  useBack(true, () => callOpen.set(false))
  useBack(routes, () => setRoutes(false))
  const over = c.state === 'ended', at = c.routes.find((r) => r.on) ?? c.routes[0]
  const hears = !c.muted && (c.state === 'listening' || c.state === 'hearing')
  const hint = c.note || (c.state === 'hold' ? 'Tap to go on' : c.state === 'speaking' ? (c.tapOnly ? 'Tap to interrupt (it is too loud here to hear you)' : 'Talk or tap to interrupt') : '')
  const pickRoute = () => {
    if (c.routes.length === 2) callDo('route', c.routes.find((r) => !r.on)?.id)
    else if (c.routes.length > 2) setRoutes(true)
  }
  return <div className={`call-screen ${c.state}`} data-testid="call">
    <div className="call-top">
      <button className="go-icon-btn" onClick={() => callOpen.set(false)} aria-label="Make the call small"><Chevron /></button>
      {waiting > 0 && !over && <button className="go-waitchip" onClick={onWaiting} aria-label={`${waiting} waiting for you`}><InboxIcon size={15} />{waiting}</button>}
    </div>
    <div className="call-mid" onClick={() => { if (c.state === 'speaking' || c.state === 'thinking') callDo('interrupt'); if (c.state === 'hold') callDo('resume') }}>
      <div className="call-face" style={{ ['--level' as string]: hears ? level.toFixed(2) : 0 }}>
        <span className="call-ring" /><span className="call-ring two" />
        {row ? <Face row={row} /> : <div className="avatar" style={{ width: 132, height: 132, fontSize: 50 }}>{c.name[0]}</div>}
      </div>
      <h2>{c.name}</h2>
      <div className="call-state"><span>{statusOf(c)}</span><Timer c={c} /></div>
      <div className="call-words">
        {c.heard && <p className="call-heard"><small>You</small>{c.heard}</p>}
        {c.saying && <p className="call-saying">{c.saying}</p>}
      </div>
      <div className="call-hint">{hint}</div>
    </div>
    <div className="call-buttons">
      <Round on={c.muted} off={over} label={c.muted ? 'Muted' : 'Mute'} onClick={() => callDo(c.muted ? 'unmute' : 'mute')}><MicIcon size={26} />{c.muted && <span className="call-slash" />}</Round>
      <Round red off={over} label="Hang up" onClick={() => callDo('end')}><PhoneIcon size={30} down /></Round>
      <Round off={over || c.routes.length < 2} label={at ? routeName(at) : 'Sound'} onClick={pickRoute}><RouteIcon kind={at?.kind ?? 'speaker'} /></Round>
    </div>
    {routes && <div className="go-sheet-bg" onClick={() => setRoutes(false)}><div className="go-sheet" onClick={(e) => e.stopPropagation()}>
      {c.routes.map((r) => <button key={r.id} className="go-sheet-btn call-route" onClick={() => { callDo('route', r.id); setRoutes(false) }}><RouteIcon kind={r.kind} />{routeName(r)}{r.on && <b>✓</b>}</button>)}
      <button className="go-sheet-btn muted" onClick={() => setRoutes(false)}>Cancel</button>
    </div></div>}
  </div>
}

/** the list's small picture at once, the sharp one as soon as it is here */
function Face({ row }: { row: ChatRow }) {
  const [big, setBig] = useState(0)
  const f = useFile(big)
  useEffect(() => { void invoke<Any>({ '@type': 'getChat', chat_id: row.id }).then((r) => { const id = r?.photo?.big?.id; if (id) { setBig(id); download(id) } }).catch(() => undefined) }, [row.id])
  return <Avatar size={132} row={f?.done && f.path ? { ...row, photoPath: f.path } : row} />
}

function Round({ children, label, onClick, on, red, off }: { children: ReactNode; label: string; onClick: () => void; on?: boolean; red?: boolean; off?: boolean }) {
  return <button className={`call-btn${on ? ' on' : ''}${red ? ' red' : ''}`} disabled={off} onClick={onClick}><span>{children}</span><small>{label}</small></button>
}
type Route = CallState['routes'][number]
const routeName = (r: Route) => r.name || { speaker: 'Speaker', ear: 'At the ear', bluetooth: 'Bluetooth', headset: 'Headset' }[r.kind]

const svg = (size: number, d: ReactNode) => <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round">{d}</svg>
const Chevron = () => svg(24, <polyline points="6 9 12 15 18 9" />)
export function PhoneIcon({ size, down }: { size: number; down?: boolean }) {
  return svg(size, <path transform={down ? 'rotate(135 12 12)' : undefined} d="M22 16.92v3a2 2 0 0 1-2.18 2 19.8 19.8 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.8 19.8 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72c.13.96.36 1.9.7 2.81a2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45c.91.34 1.85.57 2.81.7A2 2 0 0 1 22 16.92z" />)
}
function RouteIcon({ kind }: { kind: Route['kind'] }) {
  return svg(26, kind === 'bluetooth' ? <polyline points="7 7 17 17 12 22 12 2 17 7 7 17" />
    : kind === 'headset' ? <><path d="M4 14v-2a8 8 0 0 1 16 0v2" /><rect x="3" y="14" width="4" height="6" rx="1.5" /><rect x="17" y="14" width="4" height="6" rx="1.5" /></>
    : kind === 'ear' ? <><rect x="7" y="2" width="10" height="20" rx="2.5" /><line x1="11" y1="5.5" x2="13" y2="5.5" /></>
    : <><polygon points="11 5 6 9 3 9 3 15 6 15 11 19 11 5" /><path d="M15.5 8.5a5 5 0 0 1 0 7" /><path d="M18.4 5.6a9 9 0 0 1 0 12.8" /></>)
}
