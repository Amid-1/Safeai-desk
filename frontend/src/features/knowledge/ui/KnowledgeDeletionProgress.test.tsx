// frontend/src/features/knowledge/ui/KnowledgeDeletionProgress.test.tsx
import {render, screen} from '@testing-library/react'
import {describe, expect, it} from 'vitest'
import type {KnowledgeDeletionState} from '../../../entities/knowledge/api/knowledgeDocumentDeletionApi'
import {isUnfinishedDeletion} from '../lib/knowledgeDeletionStatus'
import {KnowledgeDeletionProgress} from './KnowledgeDeletionProgress'

const base = {
    operationId: '22222222-2222-4222-8222-222222222222',
    createdAt: '2026-10-29T12:00:00Z', completedAt: null,
}

describe('KnowledgeDeletionProgress', () => {
    it('DELETING не выдаёт псевдопроцент или ложное завершение', () => {
        render(<KnowledgeDeletionProgress operation={{...base, state: 'DELETING'}}/>)
        expect(screen.queryByText('Доставка внешней квитанции не подтверждена.')).not.toBeInTheDocument()
        expect(screen.getByText('Удаление выполняется')).toBeInTheDocument()
        expect(screen.getByRole('progressbar')).not.toHaveAttribute('value')
        expect(screen.queryByText('Удаление в рабочей БД завершено')).not.toBeInTheDocument()
    })
    it('NEEDS_REVIEW не предлагает повторную операцию', () => {
        render(<KnowledgeDeletionProgress operation={{...base, state: 'NEEDS_REVIEW'}}/>)
        expect(screen.getByText('Требуется проверка администратором')).toBeInTheDocument()
        expect(screen.queryByRole('button', {name: /повтор/i})).not.toBeInTheDocument()
    })
    it('BLOCKED_BY_RETENTION не скрывает диагностический код', () => {
        render(<KnowledgeDeletionProgress operation={{...base, state: 'BLOCKED_BY_RETENTION',
            errorCode: 'RETENTION_LOCK'}}/>)
        expect(screen.getByText('Удаление ограничено сроком хранения')).toBeInTheDocument()
        expect(screen.getByText('RETENTION_LOCK')).toBeInTheDocument()
    })
    it.each(['PENDING', 'DELIVERING', 'DELIVERED'] as const)('квитанция %s', receiptState => {
        render(<KnowledgeDeletionProgress operation={{...base, state: 'DELETED', receiptState}}/>)
        expect(screen.getByText(receiptState === 'DELIVERED'
            ? 'Внешняя квитанция доставлена.'
            : 'Ожидается доставка внешней квитанции.')).toBeInTheDocument()
    })
    it('DELETED появляется только из подтверждённого состояния API', () => {
        render(<KnowledgeDeletionProgress operation={{...base, state: 'DELETED',
            completedAt: '2026-10-29T12:02:00Z'}}/>)
        expect(screen.getByText('Доставка внешней квитанции не подтверждена.')).toBeInTheDocument()
        expect(screen.getByText('Удаление в рабочей БД завершено')).toBeInTheDocument()
        expect(screen.queryByRole('progressbar')).not.toBeInTheDocument()
    })
})


describe('isUnfinishedDeletion: защита от ложного DELETED', () => {
    it.each([
        ['DELETING', true],
        ['NEEDS_REVIEW', true],
        ['BLOCKED_BY_RETENTION', true],
        ['DELETED', false],
    ] as const)('%s: состояние незавершённое = %s', (state, expected) => {
        expect(isUnfinishedDeletion(state)).toBe(expected)
    })

    it('не считает неизвестный серверный статус завершённым и не роняет интерфейс', () => {
        // Нарушенный ответ API не должен создавать ложное доказательство удаления.
        const unknown = 'RECOVERY_UNCONFIRMED' as KnowledgeDeletionState
        expect(isUnfinishedDeletion(unknown)).toBe(true)
        render(<KnowledgeDeletionProgress operation={{...base, state: unknown}}/>)
        expect(screen.getByText('Состояние удаления не распознано')).toBeInTheDocument()
        expect(screen.getByText(/Завершение не подтверждено/)).toBeInTheDocument()
        expect(screen.queryByText('Удаление в рабочей БД завершено')).not.toBeInTheDocument()
    })
})
