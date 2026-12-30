// frontend/src/features/chat/lib/chatHistoryDisplay.test.ts
import {describe, expect, it} from 'vitest'
import {groupHistory, historyTime} from './chatHistoryDisplay'
import type {Chat} from '../api/chatApi'

function item(id: string, title: string, date: Date): Chat {
    return {id, title, createdAt: date.toISOString(), updatedAt: date.toISOString()}
}
describe('Chat history display', () => {
    it('uses the local calendar and preserves order', () => {
        const now = new Date(2026, 11, 30, 12)
        const rows = [
            item('a', 'Отчёт', now),
            item('b', 'Вопрос', new Date(2026, 11, 30, 8)),
            item('c', 'Старый отчёт', new Date(2026, 11, 29, 23)),
        ]
        expect(groupHistory(rows, '', +now).map(g => [g.label, g.items.map(i => i.id)]))
            .toEqual([['Сегодня', ['a', 'b']], ['Вчера', ['c']]])
        expect(groupHistory(rows, ' ОТЧЁТ ', +now).flatMap(g => g.items.map(i => i.id))).toEqual(['a', 'c'])
        expect(rows.map(i => i.id)).toEqual(['a', 'b', 'c'])
        expect(historyTime(now.toISOString())).toBe('12:00')
    })
    it('does not throw on an unknown date', () => {
        expect(historyTime('invalid')).toBe('—')
    })
})
