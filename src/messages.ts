// TDLib messages -> what the conversation shows.
import { chats, seedFiles, type Any } from './core'
import { ftToMarkdown, type FT } from './tdmd'
import { mediaOf, type Media } from './media'
import type { ChatRow } from './chats'

/** data = callback · insert = "✏️ Edit" text for the message box · url = link */
export type Btn = { text: string; data?: string; insert?: string; url?: string }
export type Msg = { id: number; out: boolean; md: string; plain: string; author: string; date: number; media?: Media; buttons?: Btn[][]
  state?: 'pending' | 'failed'; err?: string     // outgoing delivery state (0.5.3)
  replyTo?: number; quote?: string }              // this message replies to message `replyTo` (same chat)

function mdOf(c: Any = {}): string {
  if (c['@type'] === 'messageText') return ftToMarkdown(c.text as FT)
  if (mediaOf(c).media) return c.caption ? ftToMarkdown(c.caption as FT) : ''   // the media itself is rendered
  if (c['@type'] === 'messageSticker') return c.sticker?.emoji ?? ''
  return c.caption ? ftToMarkdown(c.caption as FT) : `_[${String(c['@type'] ?? '?').replace('message', '')}]_`
}
export const plainOf = (c: Any | undefined): string => String(c?.text?.text ?? c?.caption?.text ?? '')
/** the parts of a message that change when it is edited */
export function contentOf(c: Any): Pick<Msg, 'md' | 'plain' | 'media'> {
  const { media, files } = mediaOf(c)
  if (files.length) seedFiles(files)
  return { md: mdOf(c), plain: plainOf(c), media }
}
export function buttonsOf(rm: Any | undefined): Msg['buttons'] {
  return rm?.['@type'] === 'replyMarkupInlineKeyboard'
    ? (rm.rows as Any[][]).map((row) => row.map((b): Btn => {
        const t = b.type ?? {}
        // "✏️ Edit" is a switch_inline_query_current_chat button: its text goes into the message box (0.5.8)
        if (t['@type'] === 'inlineKeyboardButtonTypeSwitchInline') return { text: b.text, insert: String(t.query ?? '') }
        if (t['@type'] === 'inlineKeyboardButtonTypeUrl') return { text: b.text, url: String(t.url ?? '') }
        return { text: b.text, data: t.data }
      })) : undefined
}
const MEDIA_LABEL: Record<string, string> = { photo: '📷 Photo', sticker: 'Sticker', animation: 'GIF', audio: '🎵 Audio', video: '🎬 Video', file: '📎 File' }
/** one-line preview (reply bar, quotes, long-press menu) */
export function snippetOf(m: Pick<Msg, 'plain' | 'md' | 'media'>): string {
  const t = (m.plain || m.md).replace(/\s+/g, ' ').trim()
  const label = m.media ? (m.media.kind === 'audio' && m.media.voice ? '🎤 Voice message' : MEDIA_LABEL[m.media.kind] ?? '📎 File') : ''
  const s = t || label || '…'
  return s.length > 90 ? `${s.slice(0, 89)}…` : s
}
export const sendErrOf = (e: Any | undefined) => String(e?.message ?? e?.error_message ?? '') || 'Telegram refused it'
export function msgOf(m: Any, chat?: ChatRow): Msg {
  const ss = m.sending_state
  const st = ss?.['@type'] === 'messageSendingStatePending' ? 'pending' : ss?.['@type'] === 'messageSendingStateFailed' ? 'failed' : undefined
  const rt = m.reply_to?.['@type'] === 'messageReplyToMessage' && (!m.reply_to.chat_id || m.reply_to.chat_id === m.chat_id) ? m.reply_to : undefined
  return { id: m.id, out: !!m.is_outgoing, ...contentOf(m.content), author: chats.authorOf(m, chat), date: m.date ?? 0,
    buttons: buttonsOf(m.reply_markup), state: st, err: st === 'failed' ? sendErrOf(ss.error ?? ss) : undefined,
    replyTo: rt ? Number(rt.message_id) : undefined, quote: rt?.quote?.text?.text || undefined }
}
