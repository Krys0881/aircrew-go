// "Waiting for you" and the working bar: same looks and words as the Mac app (WaitingPanel.tsx, WorkBar.tsx).
import { useEffect, useState } from 'react'
import type { CrewAsk } from '@aircrew-crew'
import { fmtAge } from '@aircrew-shared/crewStatus'
import { chats, onlineSince, pressButton, toast, errText } from './core'
import { crew, silentMinutes, useNow, workTime } from './crew'
import { Avatar } from './Avatar'
import { send } from './sending'

export function WaitingList({ onOpen }: { onOpen: (a: CrewAsk, reply: boolean) => void }) {
  const { asks } = crew.use()
  const now = useNow(30_000)
  const [busy, setBusy] = useState<Record<string, string>>({})      // request -> pressed button
  async function press(a: CrewAsk, k: string, text: string, data: string) {
    if (busy[k]) return                                             // one press, one answer
    setBusy((s) => ({ ...s, [k]: text }))
    const ok = await pressButton(Number(a.chatId), Number(a.messageId), data)
    // The card leaves when the agent's message says it is settled. Still here after a while: let me press again.
    window.setTimeout(() => setBusy(({ [k]: _gone, ...rest }) => rest), ok ? 8000 : 0)
  }
  return (
    <div className="waiting-list" data-testid="waiting">
      {!asks.length && <p className="waiting-empty">Nothing waits for you. Agents that need a yes or an answer show up here.</p>}
      {asks.map((a) => {
        const k = `${a.chatId}:${a.messageId}`
        const row = chats.rows.get(Number(a.chatId))
        const flat = a.buttons.flat()
        const yes = flat.find((b) => b.text.startsWith('✅') && b.data)
        const no = flat.find((b) => b.text.startsWith('⏸') && b.data)
        return (
          <div className="wait-card" key={k} data-testid="wait-card">
            <div className="wait-who">
              {row && <Avatar row={row} size={24} />}<b>{row?.title ?? 'Agent'}</b><span className="wait-age">{fmtAge(now / 1000 - a.date)}</span>
            </div>
            <div className="wait-title">{a.title}</div>
            {a.context && <div className="wait-context">{a.context}</div>}
            {a.phrase && <div className="wait-phrase">“{a.phrase}”</div>}
            <div className="wait-btns">
              {yes && <button className="wait-btn yes" disabled={!!busy[k]} onClick={() => void press(a, k, yes.text, yes.data!)}>{busy[k] === yes.text ? 'Sent' : 'Yes'}</button>}
              <button className="wait-btn" onClick={() => onOpen(a, true)}>Reply</button>
              <button className="wait-btn" onClick={() => onOpen(a, false)}>Open</button>
              {no && <button className="wait-btn quiet" disabled={!!busy[k]} onClick={() => void press(a, k, no.text, no.data!)}>Not now</button>}
            </div>
          </div>)
      })}
    </div>)
}

/** Fixed above the message box: what this agent is doing, wherever the conversation is scrolled. */
export function WorkBar({ chatId, onShow }: { chatId: number; onShow: (messageId: number) => void }) {
  const jobs = crew.use().work.filter((w) => w.chatId === String(chatId))
  const since = onlineSince.use()
  const now = useNow()
  const [sure, setSure] = useState(false)                           // Stop asks once: a slip would cost the whole task
  const job = jobs[0]
  useEffect(() => { if (!sure) return; const t = window.setTimeout(() => setSure(false), 4000); return () => window.clearTimeout(t) }, [sure])
  useEffect(() => setSure(false), [job?.messageId])
  if (!job) return null
  const quiet = silentMinutes(job, now, since)
  const also = job.also.length ? job.also : jobs.slice(1).map((w) => ({ title: w.title, elapsed: workTime(w, now) }))
  const stop = () => {
    if (!sure) return setSure(true)
    setSure(false)
    send(chatId, job.side ? '/stop lanes' : '/stop', []).catch((e) => toast(`Couldn't stop it: ${errText(e)}`))
  }
  return (
    <div className={`workbar go-workbar${quiet ? ' quiet' : ''}`} data-testid="workbar">
      <div className="workbar-main">
        <span className="work-dot" />
        <div className="go-work-text" onClick={() => onShow(Number(job.messageId))}>
          <span className="workbar-title">{quiet ? `No sign of life for ${quiet} min` : job.side ? 'Side job' : 'Working'}{job.title ? `: ${job.title}` : quiet ? '' : '…'}</span>
          <span className="workbar-step">{[workTime(job, now), quiet ? '' : job.step].filter(Boolean).join(' · ')}</span>
        </div>
        <button className={`workbar-btn stop${sure ? ' sure' : ''}`} onClick={stop}>{sure ? 'Stop it?' : 'Stop'}</button>
      </div>
      {(also.length > 0 || job.waiting > 0) && <div className="workbar-sub">
        {also.map((a, i) => <span key={i}><b>Side job:</b> {a.title}{a.elapsed ? ` · ${a.elapsed}` : ''}</span>)}
        {job.waiting > 0 && <span><b>{job.waiting}</b> message{job.waiting === 1 ? '' : 's'} of yours waiting</span>}
      </div>}
    </div>)
}
