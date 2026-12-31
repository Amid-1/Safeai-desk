// frontend/src/features/erasure/api/executionLog.ts
import { apiRequest } from '../../../shared/api/http'
import {
    contractError, expectEnum, expectInstant, expectNonNegativeInteger,
    expectRecord, expectString, expectUuid,
} from '../../../shared/api/runtime'

export const resources = { CHAT: 'Чат', DOCUMENT: 'Документ', BASE: 'База знаний' }
export const states = {
    ERASING: 'В работе', DELETING: 'В работе', NEEDS_REVIEW: 'Требует проверки',
    BLOCKED_BY_RETENTION: 'Блокировка по правилам хранения', ERASED: 'Завершено',
    DELETED: 'Завершено', CANCELLED: 'Отменено',
}
export const filters = {
    ALL: 'Все операции', ACTIVE: 'В работе', BLOCKED_BY_RETENTION: 'Блокировка по правилам хранения',
    NEEDS_REVIEW: 'Требует проверки', DONE: 'Завершено', CANCELLED: 'Отменено',
}
export const deliveryLabels = {
    PENDING: 'Ожидает публикации', DELIVERING: 'Публикуется', DELIVERED: 'Опубликовано',
}
export type Scope = 'PLATFORM' | 'TENANT'

function invalid(): never { throw contractError('Некорректный ответ журнала исполнения.') }

async function readPage<T extends { resource: string; operationId: string }>(
    endpoint: 'executions' | 'receipts', scope: Scope, query: string, signal: AbortSignal,
    parse: (row: Record<string, unknown>) => T,
) {
    const params = new URLSearchParams(query)
    const resource = params.get('resource')
    const operationId = params.get('operationId')
    const data = expectRecord(await apiRequest('/api/admin/erasure/' + endpoint + '?' + query,
        { method: 'GET', signal }), endpoint)
    if (data.scope !== scope || !Array.isArray(data.items) || data.items.length > 25 ||
        typeof data.hasNext !== 'boolean' || (data.hasNext && data.items.length !== 25)) invalid()
    const seen = new Set<string>()
    const items = data.items.map((value: unknown) => {
        const row = parse(expectRecord(value, 'operation'))
        const key = row.resource + row.operationId
        if (seen.has(key) || (resource && resource !== 'ALL' && resource !== row.resource)
            || (operationId && row.operationId !== operationId)) invalid()
        seen.add(key)
        return row
    })
    return { items, hasNext: data.hasNext }
}

function identity(row: Record<string, unknown>) {
    return {
        operationId: expectUuid(row.operationId, 'operationId'),
        organization: expectString(row.organization, 'organization'),
        resource: expectEnum(row.resource, 'resource', ['CHAT', 'DOCUMENT', 'BASE'] as const),
    }
}

export function executions(scope: Scope, query: string, signal: AbortSignal) {
    const filter = new URLSearchParams(query).get('state')
    return readPage('executions', scope, query, signal, row => {
        const ref = identity(row)
        const state = expectEnum(row.state, 'state', Object.keys(states) as (keyof typeof states)[])
        const done = state === 'DELETED' || state === 'ERASED'
        const active = state === 'ERASING' || state === 'DELETING'
        if (ref.resource === 'CHAT' ? state === 'DELETING' || state === 'DELETED'
            : state === 'ERASING' || state === 'ERASED' || state === 'CANCELLED') invalid()
        if (filter && filter !== 'ALL' && filter !== (done ? 'DONE' : active ? 'ACTIVE' : state)) invalid()
        if (done !== (row.completedAt != null)) invalid()
        return {
            ...ref, state, attempts: expectNonNegativeInteger(row.attempts, 'attempts'),
            updated: expectInstant(row.updatedAt, 'updatedAt'),
            completed: done ? expectInstant(row.completedAt, 'completedAt') : null,
        }
    })
}

export function receipts(scope: Scope, query: string, signal: AbortSignal) {
    return readPage('receipts', scope, query, signal, row => {
        const ref = identity(row)
        const chat = ref.resource === 'CHAT'
        if (row.evidence !== (chat ? 'CHAT_SESSION' : 'KNOWLEDGE_COMMIT')) invalid()
        if (chat && row.delivery !== null) invalid()
        const delivery = chat ? null : expectEnum(row.delivery, 'delivery',
            ['PENDING', 'DELIVERING', 'DELIVERED'] as const)
        if ((delivery === 'DELIVERED') !== (row.deliveredAt !== null)) invalid()
        return {
            ...ref, delivery, completed: expectInstant(row.completedAt, 'completedAt'),
            recorded: expectInstant(row.recordedAt, 'recordedAt'),
            delivered: delivery === 'DELIVERED' ? expectInstant(row.deliveredAt, 'deliveredAt') : null,
        }
    })
}

export type Receipt = Awaited<ReturnType<typeof receipts>>['items'][number]
