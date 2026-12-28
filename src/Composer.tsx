// The message box: a draft per chat (kept until sent), several attachments, voice messages, "/" commands.
import { useEffect, useImperativeHandle, useRef, useState, type Ref } from 'react'
import { Capacitor } from '@capacitor/core'
import { Filesystem, Directory } from '@capacitor/filesystem'
import { MicIcon, PaperclipIcon, XIcon } from '@aircrew/components/icons'
import { errText, hwKeyboard, invoke, toast, useBack, type Any } from './core'
import { TdJson, type Picked } from './td'
import { isHardwareEnterSend } from './keys'
import { send, sendVoice } from './sending'
import { snippetOf, type Msg } from './messages'
import type { ChatRow } from './chats'
import { diag } from './diag'
import { fmtSize } from './media'

export type ComposerApi = { fill(text: string): void; focus(why: string, force?: boolean): void }
const draftKey = (chatId: number) => `ago.draft.${chatId}`
export const draftOf = (chatId: number) => localStorage.getItem(draftKey(chatId)) ?? ''

export function Composer({ chat, replyTo, onReplyDone, onJump, seed, onSent, ref }: {
  chat: ChatRow; replyTo: Msg | null; onReplyDone: () => void; onJump: (id: number) => void
  seed?: { text: string; files: Picked[] }; onSent: () => void; ref: Ref<ComposerApi>
}) {
  const [draft, setDraftState] = useState(() => [draftOf(chat.id), seed?.text].filter(Boolean).join('\n'))
  const [files, setFiles] = useState<Picked[]>(seed?.files ?? [])
  const [busy, setBusy] = useState(false)
  const [sheet, setSheet] = useState(false)
  const [voice, setVoice] = useState<number | null>(null)             // recording since
  const [commands, setCommands] = useState<Array<{ command: string; description: string }> | null>(null)
  const box = useRef<HTMLTextAreaElement | null>(null)
  const hw = hwKeyboard.use()
  useBack(sheet, () => setSheet(false))
  useBack(voice !== null, () => void endVoice(true))

  function setDraft(t: string) {
    setDraftState(t)
    if (t.trim()) localStorage.setItem(draftKey(chat.id), t); else localStorage.removeItem(draftKey(chat.id))
  }
  useEffect(() => { if (seed?.text) setDraft(draft) }, [])
  useEffect(() => { const el = box.current; if (el) { el.style.height = 'auto'; el.style.height = `${Math.min(el.scrollHeight, 160)}px` } }, [draft, voice])
  // 0.5.7: with a hardware keyboard the box stays focused; without one only on purpose (it opens the on-screen keyboard)
  const focus = (why: string, force = false) => window.setTimeout(() => {
    const el = box.current
    if (!el || document.activeElement === el || !(force || hwKeyboard.get())) return
    el.focus({ preventScroll: true }); el.setSelectionRange(el.value.length, el.value.length)
    diag(`focus: message box (${why})`)
  }, 0)
  useImperativeHandle(ref, () => ({ fill: (t) => { setDraft(t); focus('edit suggestion', true) }, focus }))
  useEffect(() => { focus('chat opened') }, [hw])

  async function pick(kind: 'media' | 'file' | 'camera') {
    setSheet(false)
    try { const r = await TdJson.pick({ kind }); if (r.files.length) { setFiles((f) => [...f, ...r.files]); focus('attached') } }
    catch (e) { toast(`Couldn't attach: ${errText(e)}`) }
  }
  async function paste(list: FileList) {                              // a picture from the keyboard or the clipboard
    for (const f of Array.from(list)) {
      try {
        const b64 = await new Promise<string>((res, rej) => {
          const r = new FileReader(); r.onerror = () => rej(r.error); r.onload = () => res(String(r.result).split(',')[1] ?? ''); r.readAsDataURL(f)
        })
        const name = (f.name || 'picture.png').replace(/[^\w.\- ]+/g, '_')
        const w = await Filesystem.writeFile({ path: `outgoing/${Date.now()}_${name}`, data: b64, directory: Directory.Cache, recursive: true })
        setFiles((all) => [...all, { path: decodeURIComponent(w.uri.replace(/^file:\/\//, '')), name, mime: f.type || 'image/png', size: f.size }])
      } catch (e) { toast(`Couldn't attach: ${errText(e)}`) }
    }
  }
  const failed = (e: unknown) => { diag(`send: ERROR ${errText(e)}`); toast(`Not sent: ${errText(e)}. Your text is still in the box, tap Send to try again.`) }
  async function submit() {
    if (busy || (!draft.trim() && !files.length)) return
    setBusy(true)
    const [text, fs] = [draft, files]
    // files plus a text too long for a caption take as long as the upload: don't hold the box for that
    const long = window.setTimeout(() => { setDraft(''); setFiles([]); onReplyDone(); setBusy(false); toast('Uploading, the text follows right after.', 4000) }, 4000)
    try {
      await send(chat.id, text, fs, replyTo && !replyTo.state ? replyTo.id : 0)
      window.clearTimeout(long)
      if (draftOf(chat.id) === text || !draftOf(chat.id)) setDraft('')
      setFiles((now) => now.filter((f) => !fs.includes(f))); onReplyDone(); onSent()
      focus('sent')
    } catch (e) {
      window.clearTimeout(long)
      const newer = draftOf(chat.id)                                  // written while the files were uploading
      setDraft(newer && newer !== text ? `${text}\n${newer}` : text); setFiles(fs); failed(e)
    }
    finally { setBusy(false) }
  }
  async function startVoice() {
    try { await TdJson.recordStart(); setVoice(Date.now()) } catch (e) { toast(errText(e), 4000) }
  }
  async function endVoice(cancel: boolean) {
    setVoice(null)
    try {
      const r = await TdJson.recordStop({ cancel })
      if (cancel) return
      if (!r.path) { toast('Nothing was recorded.', 3000); return }
      await sendVoice(chat.id, r.path, r.duration ?? 1, replyTo && !replyTo.state ? replyTo.id : 0)
      onReplyDone(); onSent()
    } catch (e) { toast(`Voice message not sent: ${errText(e)}`) }
  }
  // "/": the agent's own commands
  const typing = /^\/\w*$/.test(draft) && chat.kind === 'bot'
  useEffect(() => {
    if (!typing || commands || !chat.userId) return
    invoke<Any>({ '@type': 'getUserFullInfo', user_id: chat.userId }).then((r) => setCommands(r?.bot_info?.commands ?? [])).catch(() => setCommands([]))
  }, [typing])
  const shown = typing ? (commands ?? []).filter((c) => c.command.startsWith(draft.slice(1).toLowerCase())) : []

  return <>
    {replyTo && <div className="go-replybar">
      <div className="go-replybar-body" onClick={() => onJump(replyTo.id)}>
        <span className="go-quote-who">↩ {replyTo.author}</span><span className="go-quote-text">{snippetOf(replyTo)}</span></div>
      <button className="attach-chip-x" onClick={onReplyDone} aria-label="Cancel reply"><XIcon size={14} /></button>
    </div>}
    {files.length > 0 && <div className="attach-tray go-tray">{files.map((f) => (
      <div className="attach-chip" key={f.path}>
        {f.mime.startsWith('image/') ? <img className="attach-chip-thumb" src={Capacitor.convertFileSrc(f.path)} alt="" /> : <span className="attach-chip-ico">📎</span>}
        <span className="attach-chip-name">{f.name}{f.size ? ` · ${fmtSize(f.size)}` : ''}</span>
        <button className="attach-chip-x" onClick={() => setFiles((all) => all.filter((x) => x !== f))} aria-label={`Remove ${f.name}`}><XIcon size={14} /></button>
      </div>))}</div>}
    {shown.length > 0 && <div className="go-commands">{shown.map((c) => (
      <button key={c.command} onClick={() => { setDraft(`/${c.command} `); focus('command', true) }}><b>/{c.command}</b><span>{c.description}</span></button>))}</div>}
    <div className="composer">
      {voice !== null ? <Recording since={voice} onCancel={() => void endVoice(true)} /> : <>
        <button className="composer-attach" onClick={() => setSheet(true)} aria-label="Attach"><PaperclipIcon size={18} /></button>
        <textarea ref={box} className="composer-input" rows={1} value={draft} placeholder={files.length ? 'Add a caption…' : 'Message…'}
          onChange={(e) => setDraft(e.target.value)}
          onPaste={(e) => { if (e.clipboardData.files.length) { e.preventDefault(); void paste(e.clipboardData.files) } }}
          onKeyDown={(e) => {
            // hardware (Bluetooth) keyboard: Enter sends, Shift+Enter = new line; on screen Enter stays a new line (0.5.5)
            if (e.key === 'Escape' && replyTo) { e.preventDefault(); onReplyDone(); return }
            if (isHardwareEnterSend({ key: e.key, code: e.code, shiftKey: e.shiftKey, altKey: e.altKey, ctrlKey: e.ctrlKey,
              metaKey: e.metaKey, isComposing: e.nativeEvent.isComposing })) { e.preventDefault(); void submit() }
          }} /></>}
      {voice === null && !draft.trim() && !files.length
        ? <button className="composer-send" onClick={() => void startVoice()} aria-label="Record a voice message"><MicIcon size={18} /></button>
        : <button className="composer-send" disabled={busy} onClick={() => void (voice !== null ? endVoice(false) : submit())} aria-label="Send">
          <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" strokeLinejoin="round"><line x1="22" y1="2" x2="11" y2="13" /><polygon points="22 2 15 22 11 13 2 9 22 2" /></svg>
        </button>}
    </div>
    {sheet && <div className="go-sheet-bg" onClick={() => setSheet(false)}><div className="go-sheet" onClick={(e) => e.stopPropagation()}>
      <button className="go-sheet-btn" onClick={() => void pick('media')}>🖼️&nbsp; Photos and videos</button>
      <button className="go-sheet-btn" onClick={() => void pick('camera')}>📷&nbsp; Take a photo</button>
      <button className="go-sheet-btn" onClick={() => void pick('file')}>📎&nbsp; Files</button>
      <button className="go-sheet-btn muted" onClick={() => setSheet(false)}>Cancel</button>
    </div></div>}
  </>
}

function Recording({ since, onCancel }: { since: number; onCancel: () => void }) {
  const [now, setNow] = useState(Date.now())
  useEffect(() => { const t = window.setInterval(() => setNow(Date.now()), 250); return () => window.clearInterval(t) }, [])
  const s = Math.max(0, Math.floor((now - since) / 1000))
  return <div className="go-rec"><span className="go-rec-dot" /><span>{Math.floor(s / 60)}:{String(s % 60).padStart(2, '0')}</span>
    <button onClick={onCancel}>Cancel</button></div>
}
