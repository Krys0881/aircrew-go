import { useEffect, useRef, useState } from 'react'
import { App as CapApp } from '@capacitor/app'
import { Filesystem, Directory, Encoding } from '@capacitor/filesystem'
import { TdClient, TdJson } from './td'
import { CREDS } from './creds'
import type { ChatRow } from './chats'
import { chats, client, connection, emitUpdate, errText, fileUpdate, goBack, hwKeyboard, invoke, onlineSince, quietly, setClient, toast, toastText,
  useBack, zoomed, type Any } from './core'
import { crewUpdate, scanCrew } from './crew'
import { ChatList, ChatPicker, type Scope } from './ChatList'
import { Conversation, type Seed, type Target } from './Conversation'
import { Settings, applyTextSize, turnOn } from './Settings'
import { loadLimits } from './sending'
import { wireCalls } from './call'
import { CallScreen } from './CallScreen'
import type { Msg } from './messages'
import { diag, diagText } from './diag'
import { isPhysicalTypingKey } from './keys'
import 'katex/dist/katex.min.css'
import '@aircrew/styles.css'   // the Mac app's own stylesheet — one design for both apps
import './app.css'

const APP_VERSION = '0.7.1'
type Auth = 'loading' | 'phone' | 'code' | 'password' | 'ready' | 'other'
/** the open chat; `n` makes opening the same chat at another message start afresh */
type Open = { chat: ChatRow; n: number; target?: Target; seed?: Seed }
const wantedPhotos = new Set<number>()
let opened = 0
applyTextSize()

function useWide(): boolean {
  const mq = '(min-width: 720px)'
  const [w, setW] = useState(() => window.matchMedia(mq).matches)
  useEffect(() => { const m = window.matchMedia(mq); const f = () => setW(m.matches); m.addEventListener('change', f); return () => m.removeEventListener('change', f) }, [])
  return w
}
const TD_PARAMS = {
  '@type': 'setTdlibParameters', use_test_dc: false, database_encryption_key: '', use_file_database: true, use_chat_info_database: true,
  use_message_database: true, use_secret_chats: false, api_id: CREDS.apiId, api_hash: CREDS.apiHash,
  system_language_code: 'en', device_model: 'Aircrew Go (Android)', system_version: '', application_version: APP_VERSION,
}   // the folders are filled in by TdCore.java, which also starts TDLib when there is no page
const CONN: Record<string, string> = { connectionStateReady: '', connectionStateWaitingForNetwork: 'Waiting for network…', connectionStateUpdating: 'Updating…' }

export default function App() {
  const [auth, setAuth] = useState<Auth>('loading')
  const [authHint, setAuthHint] = useState('')
  const [input, setInput] = useState('')
  const [err, setErr] = useState('')
  const [rows, setRows] = useState<ChatRow[]>([])
  const wide = useWide()
  const [open, setOpen] = useState<Open | null>(null)
  const [scope, setScopeState] = useState<Scope>(() => (localStorage.getItem('ago.scope') === 'all' ? 'all' : 'crew'))
  const [listHidden, setListHidden] = useState(() => localStorage.getItem('ago.listHidden') === '1')
  const [settings, setSettings] = useState(false)
  const [forward, setForward] = useState<{ from: number; m: Msg } | null>(null)
  const [share, setShare] = useState<Seed | null>(null)
  const [offer, setOffer] = useState(false)                            // "Get notified?", asked once
  const conn = connection.use()
  const notice = toastText.use()
  const zoom = zoomed.use()
  const hiddenAt = useRef(0)
  const authKnown = useRef('')                                         // the last login state heard from TDLib
  const [slow, setSlow] = useState(false)
  const wanted = useRef<{ chatId: number; messageId: number } | null>(null)   // tapped a notification before the chats were there

  const setScope = (s: Scope) => { if (s !== 'waiting') localStorage.setItem('ago.scope', s); setScopeState(s); if (s === 'waiting') void scanCrew(60_000) }
  const toggleList = () => setListHidden((h) => { localStorage.setItem('ago.listHidden', h ? '0' : '1'); return !h })
  const show = (chat: ChatRow, target?: Target, seed?: Seed) => {
    if (!target && !seed && open?.chat.id === chat.id) return
    setOpen({ chat, target, seed, n: ++opened })
  }
  function showAt(chatId: number, target: Target) {
    const row = chats.rows.get(chatId)
    if (row) { show(row, target.messageId ? target : undefined); return true }
    return false
  }
  function showWaiting() { setScope('waiting'); if (wide) { if (listHidden) toggleList() } else setOpen(null) }

  // ---- start: attach to TDLib ----------------------------------------------------------------------------------------
  useEffect(() => {
    let alive = true
    const setConn = (state: string) => {
      const text = CONN[state] ?? 'Connecting…'
      connection.set(text); onlineSince.set(text ? null : onlineSince.get() ?? Date.now())
    }
    void (async () => {
      diag(`app: start Aircrew Go ${APP_VERSION}`)
      const c = await TdClient.create(TD_PARAMS); if (!alive) return
      setClient(c)
      if (c.connection) setConn(c.connection)
      c.on('update', (u: Any) => {
        chats.handle(u)
        switch (u['@type']) {
          case 'updateConnectionState': diag(`conn: ${String(u.state?.['@type']).replace('connectionState', '')}`); setConn(String(u.state?.['@type'])); break
          case 'updateFile': fileUpdate(u.file); break
          case 'updateAuthorizationState': onAuth(u.authorization_state); break
          case 'updateMessageSendSucceeded': diag(`send: delivered chat=${u.message?.chat_id} id=${u.message?.id}`); break
          case 'updateMessageSendFailed': diag(`send: FAILED chat=${u.message?.chat_id} code=${u.error?.code ?? '?'} ${errText(u.error)}`); break
        }
        crewUpdate(u)
        emitUpdate(u)
      })
      // A reused TDLib client (page restarted, or the background service was first) won't repeat its login state: ask,
      // and keep asking until the app knows where it stands (0.6.1).
      for (let i = 0; alive && !authKnown.current; i++) {
        await invoke<Any>({ '@type': 'getAuthorizationState' }, 4000).then(onAuth).catch((e) => diag(`auth: getAuthorizationState failed: ${errText(e)}`))
        if (authKnown.current) break
        await new Promise((ok) => window.setTimeout(ok, i < 5 ? 400 : 3000))
      }
    })().catch((e) => setErr(errText(e)))
    const late = window.setTimeout(() => { if (!authKnown.current) { diag('app: still starting after 10 s'); setSlow(true) } }, 10_000)
    return () => { alive = false; window.clearTimeout(late) }
  }, [])
  useEffect(() => chats.onChange(() => {
    setRows(chats.sorted())
    for (const r of chats.rows.values()) {                             // fetch avatars lazily, once each
      if (r.photoFileId && !r.photoPath && !wantedPhotos.has(r.photoFileId)) {
        wantedPhotos.add(r.photoFileId)
        quietly({ '@type': 'downloadFile', file_id: r.photoFileId, priority: 1, offset: 0, limit: 0, synchronous: false })
      }
    }
    const w = wanted.current
    if (w && showAt(w.chatId, { messageId: w.messageId })) wanted.current = null
  }), [])

  function onAuth(s: Any) {
    const same = authKnown.current === s['@type']
    if (s['@type'] !== 'authorizationStateWaitTdlibParameters') authKnown.current = s['@type']
    if (same && s['@type'] === 'authorizationStateReady') return       // told twice: once by the update, once by the answer
    diag(`auth: ${String(s['@type']).replace('authorizationState', '')}`)
    switch (s['@type']) {
      case 'authorizationStateClosed':     // client is gone for good — start a fresh one on the next page load
        void TdJson.create({ fresh: true }).then(() => location.reload()); break
      case 'authorizationStateWaitTdlibParameters': break              // answered by TdCore.java
      case 'authorizationStateWaitPhoneNumber': setAuth('phone'); break
      case 'authorizationStateWaitCode': setAuth('code'); setAuthHint(s.code_info?.type?.['@type'] ?? ''); break
      case 'authorizationStateWaitPassword': setAuth('password'); setAuthHint(s.password_hint ?? ''); break
      case 'authorizationStateReady': setAuth('ready'); void loadChats(); break
      default: setAuth('other'); setAuthHint(s['@type'])
    }
  }
  async function submit() {
    setErr('')
    try {
      if (auth === 'phone') await invoke({ '@type': 'setAuthenticationPhoneNumber', phone_number: input.trim() })
      if (auth === 'code') await invoke({ '@type': 'checkAuthenticationCode', code: input.trim() })
      if (auth === 'password') await invoke({ '@type': 'checkAuthenticationPassword', password: input })
      setInput('')
    } catch (e) { setErr(errText(e)) }
  }

  const loading = useRef(false)
  async function loadChats() {
    if (loading.current) return
    loading.current = true
    const me = await invoke<Any>({ '@type': 'getMe' }).catch(() => null)
    if (me) chats.myId = me.id
    // A client that ran before this page won't stream updateNewChat again for what it already told: ask for those.
    const fill = async () => {
      if (!client()?.reused) return
      const r = await invoke<Any>({ '@type': 'getChats', chat_list: { '@type': 'chatListMain' }, limit: 500 }).catch(() => null)
      const ids = ((r?.chat_ids ?? []) as number[]).filter((id) => !chats.rows.has(id))
      await Promise.all(ids.map(async (id) => {
        const chat = await invoke<Any>({ '@type': 'getChat', chat_id: id }).catch(() => null); if (!chat) return
        if (chat.type?.['@type'] === 'chatTypePrivate') {
          const u = await invoke<Any>({ '@type': 'getUser', user_id: chat.type.user_id }).catch(() => null)
          if (u) chats.handle({ '@type': 'updateUser', user: u })
        }
        chats.handle({ '@type': 'updateNewChat', chat })
      }))
      diag(`chats: rebuilt ${ids.length} from the reused client`)
    }
    await fill()
    // TDLib streams updateNewChat for every chat it loads; loadChats returns 404 once all are in.
    for (let i = 0; i < 6; i++) {
      const ok = await invoke({ '@type': 'loadChats', chat_list: { '@type': 'chatListMain' }, limit: 100 }).then(() => true).catch(() => false)
      if (!ok) break
    }
    await fill()
    setRows(chats.sorted())
    loading.current = false
    void loadLimits()
    void scanCrew()
    if (!localStorage.getItem('ago.notifyAsked')) TdJson.notifyGet().then((n) => setOffer(!n.on)).catch(() => undefined)
  }

  // ---- back in the app, network ----------------------------------------------------------------------------------------
  useEffect(() => {
    const onVis = () => {
      diag(`app: ${document.visibilityState}`)
      if (document.visibilityState !== 'visible') { hiddenAt.current = Date.now(); return }
      // 0.5.4 (Chris: "Connecting…" for a while after EVERY app switch, on his Samsung): without the background
      // service Android cuts a hidden app's connection. Measured (emulator, 26 switches): TDLib reconnects by itself in
      // ~1.8 s, but ~1/3 of the time it gets stuck; a nudge lands ~1.3 s later. A nudge BEFORE ~2.5 s restarts a healthy
      // reconnect (median 4.3 s). So: leave it alone; if still not connected after 3 s, force a reopen; then every 4 s,
      // max 3 times.
      const away = hiddenAt.current ? Math.round((Date.now() - hiddenAt.current) / 1000) : 0
      let tries = 0
      const rescue = () => {
        if (!connection.get() || document.visibilityState !== 'visible' || tries >= 3) return
        tries++
        void nudgeNetwork(`resume after ${away} s away: still "${connection.get()}" (try ${tries})`)
        window.setTimeout(rescue, 4000)
      }
      window.setTimeout(rescue, 3000)
      void healthCheck()
      window.setTimeout(() => void scanCrew(3 * 60_000), 2500)
    }
    document.addEventListener('visibilitychange', onVis)
    return () => document.removeEventListener('visibilitychange', onVis)
  }, [])
  useEffect(() => { const t = window.setInterval(() => { if (!document.hidden) void scanCrew(9 * 60_000) }, 60_000); return () => window.clearInterval(t) }, [])

  // TDLib: "setNetworkType … forces all network connections to reopen … must be called whenever the network is
  // changed, even if the network type remains the same" — the official clients do this; Go never did (≤0.5.3).
  async function nudgeNetwork(reason: string) {
    const nt = String((navigator as Any).connection?.type ?? '')
    const type = !navigator.onLine || nt === 'none' ? 'networkTypeNone' : nt === 'wifi' ? 'networkTypeWiFi'
      : nt === 'cellular' ? 'networkTypeMobile' : 'networkTypeOther'
    diag(`net: setNetworkType ${type.replace('networkType', '')} (${reason})`)
    await invoke({ '@type': 'setNetworkType', type: { '@type': type } }, 5000).catch((e) => diag(`net: setNetworkType failed: ${errText(e)}`))
  }
  // Resume self-heal: if TDLib doesn't answer a trivial request, the page lost its bridge — reload re-attaches
  // to the SAME TDLib client (native keeps it) instead of leaving a deaf UI.
  async function healthCheck() {
    if (!client()) return
    try { await invoke({ '@type': 'getOption', name: 'version' }, 6000) }
    catch { diag('health: TDLib not answering on resume -> reloading the page'); location.reload() }
  }

  // ---- Android: keyboard, back button, notifications, "Share" --------------------------------------------------------
  useEffect(() => {
    const set = (on: boolean, why: string) => {
      if (on !== hwKeyboard.get()) diag(`kbd: hardware keyboard ${on ? 'connected' : 'disconnected'} (${why})`)
      hwKeyboard.set(on)
    }
    TdJson.keyboard().then((r) => set(!!r.hardware, 'start')).catch(() => undefined)
    const handles = [
      TdJson.addListener('keyboard', (e) => set(!!e.hardware, 'Android')),
      TdJson.addListener('open', (e) => {
        diag('open: from a notification')
        setSettings(false); setShare(null); setForward(null); zoomed.set(null)
        if (!showAt(e.chatId, { messageId: e.messageId })) wanted.current = e
      }),
      TdJson.addListener('share', (e) => { diag(`share: ${e.files.length} files, ${e.text.length} chars`); if (e.files.length || e.text) setShare({ text: e.text, files: e.files }); else toast("Couldn't read what was shared.") }),
      CapApp.addListener('backButton', () => { if (!goBack()) void CapApp.minimizeApp() }),   // never exit: TDLib stays connected
    ]
    // Typing that starts outside the message box (after tapping a message, a button…) goes into it. A physical key
    // also proves a keyboard is there, in case Android didn't report it.
    const onKey = (e: KeyboardEvent) => {
      if (!isPhysicalTypingKey(e)) return
      if (!hwKeyboard.get()) set(true, 'key pressed')
      const t = e.target as HTMLElement | null
      if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
      document.querySelector<HTMLTextAreaElement>('.composer-input')?.focus({ preventScroll: true })   // no preventDefault: the key lands in the box
    }
    document.addEventListener('keydown', onKey, true)
    return () => { for (const h of handles) void h.then((x) => x.remove()); document.removeEventListener('keydown', onKey, true) }
  }, [])
  useEffect(() => wireCalls(), [])
  useBack(scope === 'waiting' && !(open && !wide), () => setScope('crew'))
  useBack(!!open, () => { if (wide && listHidden) toggleList(); else setOpen(null) })
  useBack(!!zoom, () => zoomed.set(null))
  useBack(!!notice, () => toastText.set(''))

  // "Send log to Ada": the diagnostics ring (events only, no message text) as a .txt into Ada's chat.
  async function sendDiag() {
    const c = client(); if (!c) return
    const ada = [...chats.rows.values()].find((r) => r.kind === 'bot' && /^ada\b/i.test(r.title))
    if (!ada) { toast("Couldn't find Ada's chat."); return }
    try {
      const head = [`Aircrew Go ${APP_VERSION} diagnostics`, `client ${c.id}${c.reused ? ' (reused)' : ''} · connection: ${conn || 'ready'}`,
        `UA: ${navigator.userAgent}`, `sent: ${new Date().toISOString()}`, '---'].join('\n')
      const w = await Filesystem.writeFile({ path: `diag/aircrew-go-diag-${Date.now()}.txt`, data: `${head}\n${diagText()}\n`,
        directory: Directory.Cache, recursive: true, encoding: Encoding.UTF8 })
      const path = decodeURIComponent(w.uri.replace(/^file:\/\//, ''))
      await invoke({ '@type': 'sendMessage', chat_id: ada.id, input_message_content: { '@type': 'inputMessageDocument',
        document: { '@type': 'inputDocument', document: { '@type': 'inputFileLocal', path }, disable_content_type_detection: true },
        caption: { '@type': 'formattedText', text: `Aircrew Go ${APP_VERSION} diagnostics` } } }, 15000)
      diag('diag: sent to Ada')
      toast('Diagnostics sent to Ada.', 4000)
    } catch (e) { toast(`Couldn't send diagnostics: ${errText(e)}`) }
  }
  function doForward(to: ChatRow) {
    const f = forward; setForward(null); if (!f) return
    invoke({ '@type': 'forwardMessages', chat_id: to.id, from_chat_id: f.from, message_ids: [f.m.id], send_copy: false, remove_caption: false }, 15000)
      .then(() => { toast(`Forwarded to ${to.title}.`, 3000); show(to) }).catch((e) => toast(`Not forwarded: ${errText(e)}`))
  }
  const answerOffer = (yes: boolean) => { localStorage.setItem('ago.notifyAsked', '1'); setOffer(false); if (yes) void turnOn('crew').then((s) => { if (s?.on) setSettings(true) }) }

  if (auth !== 'ready') return (
    <div className="go-auth">
      <div className="go-auth-brand"><img className="go-logo big" src="/logo.png" alt="" /><div className="go-brand">Aircrew <span className="go-word">Go</span></div></div>
      <p className="go-hint">{auth === 'loading' ? 'Starting…' : auth === 'phone' ? 'Your Telegram phone number (+971…)'
        : auth === 'code' ? `Login code (${authHint.replace('authenticationCodeType', '')})`
        : auth === 'password' ? `2FA password${authHint ? `, hint: ${authHint}` : ''}` : authHint}</p>
      {['phone', 'code', 'password'].includes(auth) && <>
        <input className="search" value={input} onChange={(e) => setInput(e.target.value)} type={auth === 'password' ? 'password' : 'text'}
          inputMode={auth === 'password' ? 'text' : 'tel'} autoFocus onKeyDown={(e) => e.key === 'Enter' && void submit()} />
        <button className="composer-send go-wide-btn" onClick={() => void submit()}>Continue</button></>}
      {auth === 'loading' && slow && <><p className="go-hint">This takes longer than usual.</p>
        <button className="composer-send go-wide-btn" onClick={() => location.reload()}>Try again</button></>}
      {err && <p className="go-err">{err}</p>}
    </div>)

  const banner = <>
    {conn && <div className="go-conn">{conn}</div>}
    {offer && <div className="go-offer"><b>Get notified when an agent needs you?</b><span>With Yes and Reply right in the notification, also while the app is closed.</span>
      <div><button className="wait-btn yes" onClick={() => answerOffer(true)}>Turn on</button><button className="wait-btn quiet" onClick={() => answerOffer(false)}>Not now</button></div></div>}
  </>
  const list = <ChatList rows={rows} selected={wide ? open?.chat.id : undefined} scope={scope} onScope={setScope} onOpen={(r) => show(r)}
    onOpenAt={(chatId, messageId, o) => { if (!showAt(chatId, { messageId, ...o })) toast('This chat is not loaded yet.', 3000) }} onSettings={() => setSettings(true)} banner={banner} hidden={!!open && (!wide || listHidden)} />
  const conv = open ? <Conversation key={`${open.chat.id}:${open.n}`} chat={open.chat} wide={wide} listHidden={listHidden} onClose={() => setOpen(null)}
    onToggleList={toggleList} onWaiting={showWaiting} onForward={(m) => setForward({ from: open.chat.id, m })} target={open.target} seed={open.seed} />
    : <div className="conversation empty-pane"><img className="go-logo big" src="/logo.png" alt="" /><div>Pick a chat from your crew</div></div>
  const what = share ? [share.files.length ? `${share.files.length} file${share.files.length > 1 ? 's' : ''}: ${share.files.map((f) => f.name).join(', ')}` : '', share.text].filter(Boolean).join(' · ') : ''

  return <>
    {/* One tree for both screens: unfolding the phone keeps the open chat, its place, its attachments and the list's search. */}
    <div className={wide ? `split${listHidden && open ? ' hidden' : ''}` : 'go-single'}>{list}{(wide || open) && conv}</div>
    <CallScreen onWaiting={showWaiting} />
    {zoom && <div className="go-zoom" onClick={() => zoomed.set(null)}><img src={zoom} alt="" /></div>}
    {settings && <Settings version={APP_VERSION} onClose={() => setSettings(false)} onSendLog={() => void sendDiag()} />}
    {forward && <ChatPicker title="Forward to…" detail={forward.m.plain || 'Message'} rows={rows} onPick={doForward} onClose={() => setForward(null)} />}
    {share && <ChatPicker title="Send to…" detail={what} rows={rows} onPick={(r) => { const s = share; setShare(null); show(r, undefined, s) }} onClose={() => setShare(null)} />}
    {notice && <div className="go-notice" onClick={() => toastText.set('')}>{notice}</div>}
  </>
}
