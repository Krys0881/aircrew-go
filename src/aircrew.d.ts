// Parts of the Mac app's repo, imported through the Vite aliases in vite.config.ts. Declared here so this project
// type-checks on its own; keep the signatures in step with ai-gram.
declare module '@aircrew/components/MessageMarkdown' {
  import type { NamedExoticComponent } from 'react'
  export const MessageMarkdown: NamedExoticComponent<{ text: string }>
  export const StreamingMarkdown: NamedExoticComponent<{ text: string }>
}
declare module '@aircrew/components/icons' {
  import type { FC } from 'react'
  type I = FC<{ size?: number; className?: string }>
  export const BotIcon: I
  export const PinIcon: I
  export const MuteIcon: I
  export const MoreIcon: I
  export const PaperclipIcon: I
  export const XIcon: I
  export const InboxIcon: I
  export const MicIcon: I
  export const SettingsIcon: I
}
declare module '@aircrew/lib/searchHighlight' {
  export function clearSearchHighlight(): void
  export function highlightSearchIn(root: Element, query: string): Range[]
  export function revealRange(container: HTMLElement, range: Range): void
  export function snippetParts(text: string, query: string, max?: number): { text: string; hit: boolean }[]
}
declare module '@aircrew-shared/textSplit' {
  export function splitText(text: string, max: number): string[]
}
declare module '@aircrew-shared/crewStatus' {
  export function parseWorking(text: string): { side: boolean; title: string } | null
  export function parseAsk(text: string): { kind: 'yes' | 'words'; title: string } | null
  export function fmtMinutes(min: number): string
  export function fmtAge(seconds: number): string
  export const STALE_AFTER_MS: number
  export function isCallTraffic(text: string): boolean
}
declare module '@aircrew-crew' {
  export interface MessageButton { text: string; kind: string; data?: string }
  export interface CrewWork {
    chatId: string; messageId: string; side: boolean; title: string; startedAt: number | null; updatedAt: number
    step: string; also: Array<{ title: string; elapsed: string }>; waiting: number
  }
  export interface CrewAsk {
    chatId: string; messageId: string; kind: 'yes' | 'words' | 'decision'; title: string; context: string; phrase: string
    date: number; buttons: MessageButton[][]
  }
  export interface CrewStatus { work: CrewWork[]; asks: CrewAsk[] }
  export interface TrackedMessage { id: string; text: string; date: number; editDate: number; outgoing: boolean; buttons?: MessageButton[][] }
  export class CrewTracker {
    constructor(isCrew: (chatId: string) => boolean, changed: () => void, now?: () => number)
    message(chatId: string, m: TrackedMessage): void
    content(chatId: string, id: string, text: string): void
    buttons(chatId: string, id: string, buttons: MessageButton[][] | undefined): void
    deleted(chatId: string, ids: string[]): void
    scannedRecent(chatId: string, messages: TrackedMessage[]): void
    scannedAsks(chatId: string, messages: TrackedMessage[], gone?: string[]): void
    asksOf(chatId: string): CrewAsk[]
    snapshot(): CrewStatus
  }
}
