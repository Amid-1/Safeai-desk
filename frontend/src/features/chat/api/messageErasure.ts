// frontend/src/features/chat/api/messageErasure.ts
import { API_TIMEOUTS, apiRequest } from '../../../shared/api/http'
import { uuidPathSegment } from '../../../shared/api/query'
import { contractError, expectNullableUuid, expectRecord, expectString } from '../../../shared/api/runtime'

export type MessageTarget = {
    chatId: string
    messageId: string
    scope: 'MESSAGE_CONTENT' | 'AI_RESPONSE_CONTENT'
}

type RequestState =
    | { state: 'NONE'; requestId: null }
    | { state: 'SUBMITTED' | 'WITHDRAWN'; requestId: string }

export type MessageRequest = MessageTarget & RequestState & { revision: string; submissionAvailable: boolean }

const NIL = '00000000-0000-0000-0000-000000000000'
const revisionPattern = /^[0-9a-f]{64}$/

function canonical(value: string) {
    if (uuidPathSegment(value) !== value || value === NIL) throw contractError('Некорректный идентификатор.')
    return value
}

function path(target: MessageTarget) {
    return `/api/chats/${canonical(target.chatId)}/messages/${canonical(target.messageId)}/erasure`
}

function parseStatus(value: unknown, target: MessageTarget): MessageRequest {
    const data = expectRecord(value)
    const requestId = expectNullableUuid(data.requestId, 'requestId')
    const revision = expectString(data.revision, 'revision')
    const state = data.state
    const submissionAvailable = data.submissionAvailable
    if (Object.keys(data).length !== 9 || typeof submissionAvailable !== 'boolean'
        || (state === 'SUBMITTED' && submissionAvailable) || data.executionAvailable !== false || data.completionProven !== false
        || data.chatId !== target.chatId || data.messageId !== target.messageId || data.scope !== target.scope
        || requestId !== data.requestId || !revisionPattern.test(revision)) {
        throw contractError('Не удалось подтвердить ответ сервера по выбранному сообщению.')
    }
    const binding = { chatId: target.chatId, messageId: target.messageId, scope: target.scope, revision, submissionAvailable }
    if (state === 'NONE' && requestId === null) return { ...binding, state, requestId }
    if ((state === 'SUBMITTED' || state === 'WITHDRAWN') && requestId && requestId !== NIL) {
        return { ...binding, state, requestId }
    }
    throw contractError('Неизвестный статус заявки.')
}

export async function messageRequestsEnabled(signal: AbortSignal) {
    const data = expectRecord(await apiRequest<unknown>('/api/chats/message-erasure/capability', {
        method: 'GET', signal, cache: 'no-store', timeoutMs: API_TIMEOUTS.default,
    }))
    return Object.keys(data).length === 2 && data.requestsEnabled === true && data.executionAvailable === false
}

export async function readMessageRequest(target: MessageTarget, signal: AbortSignal) {
    return parseStatus(await apiRequest<unknown>(path(target), {
        method: 'GET', signal, cache: 'no-store', timeoutMs: API_TIMEOUTS.default,
    }), target)
}

export async function changeMessageRequest(previous: MessageRequest, key: string, signal: AbortSignal) {
    if (!revisionPattern.test(previous.revision)) throw contractError('Некорректная версия заявки.')
    const withdraw = previous.state === 'SUBMITTED'
    if (!withdraw && !previous.submissionAvailable) throw contractError('Приём заявок приостановлен.')
    const result = parseStatus(await apiRequest<unknown>(path(previous) + (withdraw ? '/withdraw' : ''), {
        method: 'POST',
        signal,
        cache: 'no-store',
        timeoutMs: API_TIMEOUTS.default,
        headers: { 'If-Match': `"${previous.revision}"`, 'Idempotency-Key': canonical(key) },
    }), previous)
    if (result.revision === previous.revision || (withdraw
        ? result.state !== 'WITHDRAWN' || result.requestId !== previous.requestId
        : result.state !== 'SUBMITTED' || result.requestId === previous.requestId)) {
        throw contractError('Изменение заявки не подтверждено.')
    }
    return result
}
