// frontend/src/test/messageWire.contract.ts
// Only run against responses recorded by the JWT + PostgreSQL MockMvc scenario.
import { readFileSync } from 'node:fs'
import { expect, test, vi } from 'vitest'
import { changeMessageRequest, readMessageRequest } from '../features/chat/api/messageErasure'
import { apiRequest } from '../shared/api/http'
import { expectRecord, expectString, expectUuid } from '../shared/api/runtime'

vi.mock('../shared/api/http', async importOriginal => ({
    ...await importOriginal<typeof import('../shared/api/http')>(),
    apiRequest: vi.fn(),
}))

const http = vi.mocked(apiRequest)

test('the chat client accepts the three actual V114 HTTP responses and forwards their exact revisions', async () => {
    const rows: unknown = JSON.parse(readFileSync('../backend/target/message-ui-contract.json', 'utf8'))
    if (!Array.isArray(rows)) throw new Error('Expected three HTTP responses from MessageErasureHttpIT')
    expect(rows).toHaveLength(3)
    const [preview, submitted, withdrawn] = rows.map((row: unknown) => expectRecord(row))
    const chatId = expectUuid(preview.chatId, 'chatId')
    const messageId = expectUuid(preview.messageId, 'messageId')
    const path = `/api/chats/${chatId}/messages/${messageId}/erasure`
    const signal = new AbortController().signal
    const keys = [crypto.randomUUID(), crypto.randomUUID()]
    http.mockResolvedValueOnce(preview).mockResolvedValueOnce(submitted).mockResolvedValueOnce(withdrawn)

    const start = await readMessageRequest({ chatId, messageId, scope: 'MESSAGE_CONTENT' }, signal)
    expect(start.state).toBe('NONE')
    const sent = await changeMessageRequest(start, keys[0], signal)
    expect(sent.state).toBe('SUBMITTED')
    const end = await changeMessageRequest(sent, keys[1], signal)
    expect(end.state).toBe('WITHDRAWN')
    expect(end.requestId).toBe(sent.requestId)
    expect(http.mock.calls).toEqual([
        [path, expect.objectContaining({ method: 'GET' })],
        ...[preview, submitted].map((row, i) => [i ? path + '/withdraw' : path, expect.objectContaining({
            method: 'POST', headers: {
                'If-Match': `"${expectString(row.revision, 'revision')}"`, 'Idempotency-Key': keys[i],
            },
        })]),
    ])
})
