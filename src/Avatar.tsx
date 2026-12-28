import { Capacitor } from '@capacitor/core'
import type { ChatRow } from './chats'

export function initials(t: string) {
  const words = t.split(/\s+/).filter((w) => /\p{L}|\p{N}/u.test(w))
  return words.slice(0, 2).map((w) => ([...w].find((ch) => /\p{L}|\p{N}/u.test(ch)) ?? '').toUpperCase()).join('') || '?'
}
export function Avatar({ row, size }: { row: ChatRow; size?: number }) {
  const style = size ? { width: size, height: size, flexBasis: size, fontSize: Math.round(size * 0.38) } : undefined
  if (row.photoPath) return <img className="avatar avatar-img" style={style} src={Capacitor.convertFileSrc(row.photoPath)} alt="" />
  return <div className="avatar" style={style}>{row.kind === 'self' ? '🔖' : initials(row.title)}</div>
}
