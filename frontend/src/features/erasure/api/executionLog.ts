// frontend/src/features/erasure/api/executionLog.ts
import { apiRequest } from '../../../shared/api/http'
import { expectRecord, contractError } from '../../../shared/api/runtime'

export const resources = { CHAT: 'Чат', DOCUMENT: 'Документ', BASE: 'База знаний' }
export const states = {
    ERASING: 'В работе', DELETING: 'В работе', NEEDS_REVIEW: 'Требует проверки',
    BLOCKED_BY_RETENTION: 'Заблокировано хранением', ERASED: 'Завершено',
    DELETED: 'Завершено', CANCELLED: 'Отменено',
}
function invalid(): never { throw contractError('Некорректный ответ журнала исполнения.') }
function timestamp(value: unknown) {
    if (typeof value !== 'string' || !Number.isFinite(Date.parse(value))) invalid()
    return new Date(value).toLocaleString('ru-RU')
}
export async function executions(scope: 'PLATFORM' | 'TENANT', query: string, signal: AbortSignal) {
    const data = expectRecord(await apiRequest('/api/admin/erasure/executions?' + query, { method: 'GET', signal }), 'executions')
    if (data.scope !== scope || !Array.isArray(data.items) || data.items.length > 25 ||
        typeof data.hasNext !== 'boolean' || (data.hasNext && data.items.length !== 25)) invalid()
    const items = data.items.map((value: unknown) => {
        const row = expectRecord(value, 'operation')
        const { operationId, organization, resource, state, attempts, updatedAt, completedAt } = row
        if (typeof operationId !== 'string' || !operationId || typeof organization !== 'string' ||
            typeof attempts !== 'number' || !Number.isSafeInteger(attempts) || attempts < 0 ||
            typeof resource !== 'string' || !Object.hasOwn(resources, resource) ||
            typeof state !== 'string' || !Object.hasOwn(states, state)) invalid()
        const done = state === 'DELETED' || state === 'ERASED'
        if (done !== (completedAt != null)) invalid()
        return { operationId, organization, attempts, resource: resource as keyof typeof resources,
            state: state as keyof typeof states, updated: timestamp(updatedAt), completed: done ? timestamp(completedAt) : null }
    })
    return { items, hasNext: data.hasNext }
}
