// frontend/src/features/chat/lib/chatHistoryDisplay.ts
import type {Chat} from '../api/chatApi'

export function historyDate(value: string) {
    const date = new Date(value)
    return Number.isNaN(date.getTime()) ? 'Дата неизвестна' : date.toLocaleDateString('ru-RU', {
        day: 'numeric', month: 'short', year: 'numeric',
    })
}

export function historyTime(value: string) {
    const date = new Date(value)
    return Number.isNaN(date.getTime()) ? '—' : date.toLocaleTimeString('ru-RU', {
        hour: '2-digit', minute: '2-digit',
    })
}

export function groupHistory(chats: Chat[], query: string, now: number) {
    const search = query.trim().toLocaleLowerCase('ru-RU')
    const today = historyDate(new Date(now).toISOString())
    const yesterday = new Date(now)
    yesterday.setDate(yesterday.getDate() - 1)
    const prior = historyDate(yesterday.toISOString())
    const groups = new Map<string, Chat[]>()
    // Preserve the server-provided order within each date and never mutate the loaded list.
    for (const chat of chats) {
        if (!chat.title.toLocaleLowerCase('ru-RU').includes(search)) continue
        const date = historyDate(chat.updatedAt)
        const label = date === today ? 'Сегодня' : date === prior ? 'Вчера' : date
        const group = groups.get(label)
        if (group) group.push(chat)
        else groups.set(label, [chat])
    }
    return [...groups].map(([label, items]) => ({label, items}))
}
