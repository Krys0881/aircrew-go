// Everything that goes out: text of any length, photos and files (several at once), voice messages.
import { splitText } from '@aircrew-shared/textSplit'
import { delivered, invoke, type Any } from './core'
import type { Picked } from './td'
import { diag } from './diag'

const limits = { text: 4096, caption: 1024 }
export async function loadLimits() {
  for (const [k, name] of [['text', 'message_text_length_max'], ['caption', 'message_caption_length_max']] as const) {
    const v = Number((await invoke<Any>({ '@type': 'getOption', name }).catch(() => null))?.value ?? 0)
    if (v > 0) limits[k] = v
  }
}
const formatted = (text: string) => ({ '@type': 'formattedText', text })
const replyFields = (id: number) => (id ? { reply_to: { '@type': 'inputMessageReplyToMessage', message_id: id } } : {})
const isPhoto = (f: Picked) => /^image\/(jpeg|png|webp)$/.test(f.mime) && f.size <= 10 * 1024 * 1024

// TDLib (built 2026-10) wraps the file: inputMessagePhoto.photo = inputPhoto, inputMessageDocument.document =
// inputDocument. A bare inputFileLocal there leaves the file null -> "InputFile is not specified" (0.5.6 fix).
function contentOf(f: Picked, caption: string): Any {
  const local = { '@type': 'inputFileLocal', path: f.path }
  return isPhoto(f)
    ? { '@type': 'inputMessagePhoto', caption: formatted(caption), show_caption_above_media: false, has_spoiler: false,
        photo: { '@type': 'inputPhoto', photo: local, added_sticker_file_ids: [], width: 0, height: 0 } }
    : { '@type': 'inputMessageDocument', caption: formatted(caption),
        document: { '@type': 'inputDocument', document: local, disable_content_type_detection: false } }
}
/** Telegram groups photos with photos and files with files, ten at most. */
function groups(files: Picked[]): Picked[][] {
  const out: Picked[][] = []
  for (const kind of [files.filter(isPhoto), files.filter((f) => !isPhoto(f))])
    for (let i = 0; i < kind.length; i += 10) out.push(kind.slice(i, i + 10))
  return out
}

/** Queue one message. TDLib answers at once (delivery is async): 15 s without an answer means the app is stuck. */
async function queue(chatId: number, content: Any, replyTo: number): Promise<number> {
  const r = await invoke<Any>({ '@type': 'sendMessage', chat_id: chatId, input_message_content: content, ...replyFields(replyTo) }, 15000)
  diag(`send: queued chat=${chatId} id=${r?.id} ${content['@type']}`)
  return Number(r?.id)
}

export async function send(chatId: number, text: string, files: Picked[], replyTo = 0): Promise<void> {
  const body = text.trim()
  diag(`send: chat=${chatId} chars=${body.length} files=${files.length}${replyTo ? ` reply=${replyTo}` : ''}`)
  let rest = body
  let reply = replyTo
  if (files.length) {
    // a text too long for a caption follows as its own message, once the files have arrived (agents read in order)
    const fits = body.length <= limits.caption
    let caption = fits ? body : '⬇️ continued below'
    rest = fits ? '' : body
    const ids: number[] = []
    for (const g of groups(files)) {
      if (g.length === 1) ids.push(await queue(chatId, contentOf(g[0], caption), reply))
      else {
        const r = await invoke<Any>({ '@type': 'sendMessageAlbum', chat_id: chatId, ...replyFields(reply),
          input_message_contents: g.map((f, i) => contentOf(f, i ? '' : caption)) }, 15000)
        for (const m of (r?.messages ?? []) as Any[]) if (m) ids.push(Number(m.id))
        diag(`send: queued chat=${chatId} album of ${g.length}`)
      }
      caption = ''; reply = 0
    }
    if (rest) await Promise.all(ids.map((id) => delivered(id, 180_000)))
  }
  for (const part of splitText(rest, limits.text)) {
    await queue(chatId, { '@type': 'inputMessageText', text: formatted(part) }, reply)
    reply = 0
  }
}

export async function sendVoice(chatId: number, path: string, duration: number, replyTo = 0) {
  await queue(chatId, { '@type': 'inputMessageVoiceNote', caption: formatted(''),
    voice_note: { '@type': 'inputVoiceNote', voice_note: { '@type': 'inputFileLocal', path }, duration, waveform: '' } }, replyTo)
}
