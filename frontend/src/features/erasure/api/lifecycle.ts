// frontend/src/features/erasure/api/lifecycle.ts
import { apiRequest } from '../../../shared/api/http'
import {
    contractError, expectBoolean, expectEnum, expectInstant, expectNonNegativeInteger as count,
    expectRecord, expectString, expectUuid,
} from '../../../shared/api/runtime'
import type { Scope } from './executionLog'

function invalid(): never {
    throw contractError('Данные не соответствуют области доступа или условиям отбора.')
}

async function read(path: string, scope: Scope, signal: AbortSignal) {
    const data = expectRecord(await apiRequest('/api/admin/erasure/' + path, { method: 'GET', signal }), path)
    if (data.scope !== scope || !Array.isArray(data.items) || data.items.length > 25) invalid()
    return { data, rows: data.items.map((row: unknown) => expectRecord(row, 'item')) }
}

function more(value: unknown, length: number) {
    if (typeof value !== 'boolean' || (value && length !== 25)) invalid()
    return value
}

export const intakeTypes = ['CHAT', 'KNOWLEDGE_DOCUMENT', 'KNOWLEDGE_BASE', 'USER_ACCOUNT', 'ORGANIZATION'] as const
export const logTypes = { CHAT: 'CHAT', KNOWLEDGE_DOCUMENT: 'DOCUMENT', KNOWLEDGE_BASE: 'BASE' } as const
export const stages = {
    active: ['В работе', 'ACTIVE'], blocked: ['Остановлены по правилам хранения', 'BLOCKED_BY_RETENTION'],
    needsReview: ['Требуют проверки', 'NEEDS_REVIEW'], completed: ['Завершены', 'DONE'],
    cancelled: ['Отменены', 'CANCELLED'],
} as const

export async function summary(scope: Scope, signal: AbortSignal) {
    const { rows } = await read('lifecycle', scope, signal)
    const result = rows.map(row => {
        const type = expectEnum(row.resourceType, 'resourceType', intakeTypes)
        const requests = count(row.requests, 'requests')
        if (type === 'USER_ACCOUNT' || type === 'ORGANIZATION') {
            if (Object.keys(stages).some(key => row[key] !== null)) invalid()
            return { type, requests, log: null }
        }
        const totals = {
            active: count(row.active, 'active'), blocked: count(row.blocked, 'blocked'),
            needsReview: count(row.needsReview, 'needsReview'), completed: count(row.completed, 'completed'),
            cancelled: count(row.cancelled, 'cancelled'),
        }
        return { type, requests, log: { resource: logTypes[type], totals } }
    })
    if (rows.length !== intakeTypes.length || new Set(result.map(item => item.type)).size !== rows.length) invalid()
    return result
}

export async function restrictions(scope: Scope, query: string, signal: AbortSignal) {
    const { data, rows } = await read('restrictions?' + query, scope, signal)
    const filter = new URLSearchParams(query).get('resource')
    const seen = new Set<string>()
    const items = rows.map(row => {
        const restrictionId = expectUuid(row.restrictionId, 'restrictionId')
        const kind = expectEnum(row.kind, 'kind', ['CHAT_HOLD', 'BLOCKED_OPERATION'] as const)
        const resource = expectEnum(row.resource, 'resource', ['CHAT', 'DOCUMENT', 'BASE'] as const)
        const key = kind + resource + restrictionId
        if (seen.has(key) || (kind === 'CHAT_HOLD' && resource !== 'CHAT')
            || (filter && filter !== 'ALL' && filter !== resource)) invalid()
        seen.add(key)
        return { key, kind, restrictionId, resource, organization: expectString(row.organization, 'organization'),
            updatedAt: expectInstant(row.updatedAt, 'updatedAt') }
    })
    return { items, hasNext: more(data.hasNext, items.length) }
}

export async function permissions(scope: Scope, query: string, signal: AbortSignal) {
    const { data, rows } = await read('permissions?' + query, scope, signal)
    const filter = new URLSearchParams(query).get('authority')
    const approvalsEnabled = expectBoolean(data.approvalsEnabled, 'approvalsEnabled')
    const reviewer = expectBoolean(data.reviewer, 'reviewer')
    const legal = expectBoolean(data.legal, 'legal')
    if (!approvalsEnabled && (reviewer || legal)) invalid()
    const items = rows.map(row => {
        const admins = count(row.admins, 'admins')
        const reviewers = count(row.reviewers, 'reviewers')
        const legal = count(row.legal, 'legal')
        const unassigned = count(row.unassigned, 'unassigned')
        if (scope === 'TENANT' ? admins !== 1 : row.employee !== null) invalid()
        const assigned = admins - unassigned
        if (Math.max(legal, reviewers) > assigned || legal + reviewers < assigned ||
            (filter === 'REVIEW' && !reviewers) || (filter === 'LEGAL' && !legal) ||
            (filter === 'NONE' && !unassigned)) invalid()
        const employee = scope === 'TENANT' ? expectString(row.employee, 'employee') : null
        return { organization: expectString(row.organization, 'organization'), employee, admins, reviewers, legal, unassigned }
    })
    return { approvalsEnabled, reviewer, legal, items, hasNext: more(data.hasNext, items.length) }
}

export async function localEvents(scope: Scope, query: string, signal: AbortSignal) {
    const { data, rows } = await read('local-events?' + query, scope, signal)
    const result = new URLSearchParams(query).get('kind') === 'MESSAGE'
        ? 'LOCAL_CONTENT_MASKED' : 'LOCAL_ACCESS_DISABLED'
    const items = rows.map(row => {
        if (row.result !== result) invalid()
        return { operation: expectUuid(row.operation, 'operation'), company: expectString(row.company, 'company'),
            at: expectInstant(row.at, 'at') }
    })
    return { items, hasNext: more(data.hasNext, items.length) }
}
