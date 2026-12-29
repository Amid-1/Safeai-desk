// frontend/src/features/chat/api/messageErasure.test.ts
import { describe, expect, it, vi } from 'vitest'
import { API_TIMEOUTS, apiRequest } from '../../../shared/api/http'
import { IDS } from '../../../test/fixtures/chatApiFixtures'
import { changeMessageRequest, messageRequestsEnabled, readMessageRequest } from './messageErasure'

vi.mock('../../../shared/api/http', async importOriginal => ({
    ...await importOriginal<typeof import('../../../shared/api/http')>(), apiRequest: vi.fn(),
}))

const http = vi.mocked(apiRequest)
const signal = new AbortController().signal
const target = { chatId: IDS.chat, messageId: IDS.assistantMessage, scope: 'AI_RESPONSE_CONTENT' } as const
const initial = {
    ...target, revision: 'a'.repeat(64), requestId: null, state: 'NONE',
    submissionAvailable: true, executionAvailable: false, completionProven: false,
} as const
const sent = { ...initial, state: 'SUBMITTED', requestId: IDS.request, revision: 'b'.repeat(64), submissionAvailable: false } as const
const withdrawn = { ...sent, state: 'WITHDRAWN', revision: 'c'.repeat(64), submissionAvailable: true } as const
const root = `/api/chats/${IDS.chat}/messages/${IDS.assistantMessage}/erasure`
const options = { cache: 'no-store', signal, timeoutMs: API_TIMEOUTS.default }

describe('single message intake HTTP', () => {
    it('sends only correlation and precondition headers, and binds withdrawal to the submitted request', async () => {
        http.mockResolvedValueOnce(initial).mockResolvedValueOnce(sent).mockResolvedValueOnce(withdrawn)
        const status = await readMessageRequest(target, signal)
        const accepted = await changeMessageRequest(status, IDS.operation, signal)
        expect(await changeMessageRequest(accepted, IDS.turn, signal)).toMatchObject({
            state: 'WITHDRAWN', requestId: IDS.request, revision: withdrawn.revision,
        })
        expect(http.mock.calls).toEqual([
            [root, { ...options, method: 'GET' }],
            [root, { ...options, method: 'POST', headers: {
                'Idempotency-Key': IDS.operation, 'If-Match': `"${initial.revision}"`,
            } }],
            [root + '/withdraw', { ...options, method: 'POST', headers: {
                'Idempotency-Key': IDS.turn, 'If-Match': `"${sent.revision}"`,
            } }],
        ])
    })

    it('requires explicit opt-in with execution disabled', async () => {
        for (const response of [
            {}, { requestsEnabled: true }, { requestsEnabled: false, executionAvailable: false },
            { requestsEnabled: true, executionAvailable: true }, { requestsEnabled: 'true', executionAvailable: false },
        ]) {
            http.mockResolvedValueOnce(response)
            expect(await messageRequestsEnabled(signal)).toBe(false)
        }
    })

    it('rejects unknown responses, cross-target bindings, execution and unfounded completion', async () => {
        for (const patch of [
            { chatId: IDS.turn }, { messageId: IDS.userMessage }, { scope: 'MESSAGE_CONTENT' }, { state: 'ERASED' },
            { revision: 'a'.repeat(63) }, { revision: 'X'.repeat(64) }, { state: 'SUBMITTED' }, { state: 'WITHDRAWN' },
            { requestId: IDS.request }, { completionProven: true }, { executionAvailable: true }, { content: 'private' },
            { submissionAvailable: null }, { state: 'SUBMITTED', requestId: IDS.request, submissionAvailable: true },
        ]) {
            http.mockResolvedValueOnce({ ...initial, ...patch })
            await expect(readMessageRequest(target, signal)).rejects.toThrow()
        }
    })

    it('will not accept a wrong postcondition or a mismatched receipt', async () => {
        http.mockResolvedValueOnce({ ...sent, revision: initial.revision })
            .mockResolvedValueOnce({ ...withdrawn, requestId: IDS.turn })
            .mockResolvedValueOnce(sent)
            .mockResolvedValueOnce(withdrawn)
        await expect(changeMessageRequest(initial, IDS.operation, signal)).rejects.toThrow()
        await expect(changeMessageRequest(sent, IDS.turn, signal)).rejects.toThrow()
        await expect(changeMessageRequest(withdrawn, IDS.turn, signal)).rejects.toThrow()
        await expect(changeMessageRequest(initial, IDS.operation, signal)).rejects.toThrow()
    })

    it('rejects malformed command inputs locally', async () => {
        await expect(readMessageRequest({ ...target, chatId: '../other' }, signal)).rejects.toThrow()
        await expect(changeMessageRequest(initial, 'invalid', signal)).rejects.toThrow()
        await expect(changeMessageRequest({ ...initial, revision: '*' }, IDS.turn, signal)).rejects.toThrow()
        await expect(changeMessageRequest({ ...initial, submissionAvailable: false }, IDS.turn, signal)).rejects.toThrow()
        expect(http).not.toHaveBeenCalled()
    })
})
