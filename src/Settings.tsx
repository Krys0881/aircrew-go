import { useEffect, useState } from 'react'
import { errText, toast, useBack } from './core'
import { TdJson, type NotifyState } from './td'

export const TEXT_SIZES = [['Small', 0.9], ['Normal', 1], ['Large', 1.12], ['Larger', 1.25]] as const
export const textSize = () => Number(localStorage.getItem('ago.text') ?? 1) || 1
export function applyTextSize(z = textSize()) { localStorage.setItem('ago.text', String(z)); document.documentElement.style.setProperty('--go-text', String(z)) }

const SCOPES: Array<[NotifyState['scope'], string, string]> = [
  ['asks', 'Only requests', 'When an agent needs a yes or an answer'],
  ['crew', 'My agents', 'Requests and finished answers'],
  ['all', 'All chats', 'Everything Telegram would notify'],
]

export async function turnOn(scope?: NotifyState['scope']): Promise<NotifyState | null> {
  try {
    const s = await TdJson.notifySet({ on: true, scope })
    if (!s.on) { toast('Android blocks notifications for Aircrew Go. Allow them on the next page, then switch it on again.', 6000); void TdJson.notifySettings() }
    return s
  } catch (e) { toast(errText(e)); return null }
}

export function Settings({ version, onClose, onSendLog }: { version: string; onClose: () => void; onSendLog: () => void }) {
  const [n, setN] = useState<NotifyState | null>(null)
  const [size, setSize] = useState(textSize())
  useBack(true, onClose)
  useEffect(() => {
    const load = () => { if (!document.hidden) TdJson.notifyGet().then(setN).catch(() => undefined) }
    load(); document.addEventListener('visibilitychange', load)
    return () => document.removeEventListener('visibilitychange', load)
  }, [])
  async function toggle() {
    if (!n) return
    if (!n.on) { const s = await turnOn(n.scope); if (s) setN(s); return }
    setN(await TdJson.notifySet({ on: false, scope: n.scope }))
  }
  return (
    <div className="go-sheet-bg" onClick={onClose}><div className="go-sheet go-settings" onClick={(e) => e.stopPropagation()}>
      <h3>Notifications</h3>
      <button className="go-set" onClick={() => void toggle()} role="switch" aria-checked={!!n?.on}>
        <span><b>Notify me on this phone</b><small>Stays connected while the app is closed. Android shows a small “Connected” line for that.</small></span>
        <i className={`go-switch${n?.on ? ' on' : ''}`} /></button>
      {n?.on && <>
        <div className="go-choice">{SCOPES.map(([k, label, what]) => (
          <button key={k} className={n.scope === k ? 'on' : ''} onClick={() => void TdJson.notifySet({ on: true, scope: k }).then(setN)}><b>{label}</b><small>{what}</small></button>))}</div>
        {!n.allowed && <button className="go-warn" onClick={() => void TdJson.notifySettings()}>Android blocks these notifications. Tap to allow them.</button>}
        {!n.battery && <button className="go-warn" onClick={() => void TdJson.batteryAsk().then(setN).catch((e) => toast(errText(e)))}>
          Android may delay them while the phone sleeps. Tap to let Aircrew Go run in the background.</button>}
      </>}
      <h3>Text size</h3>
      <div className="go-sizes">{TEXT_SIZES.map(([label, z]) => (
        <button key={label} className={size === z ? 'on' : ''} onClick={() => { applyTextSize(z); setSize(z) }}>{label}</button>))}</div>
      <h3>Help</h3>
      <button className="go-sheet-btn" onClick={() => { onClose(); onSendLog() }}>Send log to Ada</button>
      <p className="go-version">Aircrew Go {version}</p>
      <button className="go-sheet-btn muted" onClick={onClose}>Close</button>
    </div></div>)
}
