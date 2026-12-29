// Copied into the isolated frontend directory by run-message-api-acceptance.sh.
// The responses are produced by MockMvc with real JWT authentication and PostgreSQL.
import { readFileSync } from 'node:fs'
import { expect, test, vi } from 'vitest'
import { readMessageRequest, changeMessageRequest } from './src/features/chat/api/messageErasure'
import { apiRequest } from './src/shared/api/http'

vi.mock('./src/shared/api/http', () => ({ apiRequest: vi.fn(), API_TIMEOUTS: { default: 10000 } }))

test('the chat client accepts the three actual V114 HTTP responses and forwards their exact revisions', async () => {
    const rows = JSON.parse(readFileSync('../backend/target/message-ui-contract.json', 'utf8'))
    expect(rows).toHaveLength(3)
    const [preview, submitted, withdrawn] = rows
    const { chatId, messageId } = preview
    const path = `/api/chats/${chatId}/messages/${messageId}/erasure`
    const signal = new AbortController().signal
    const keys = [crypto.randomUUID(), crypto.randomUUID()]
    apiRequest.mockResolvedValueOnce(preview).mockResolvedValueOnce(submitted).mockResolvedValueOnce(withdrawn)
    const start = await readMessageRequest({ chatId, messageId, scope: 'MESSAGE_CONTENT' }, signal)
    expect(start.state).toBe('NONE')
    const sent = await changeMessageRequest(start, keys[0], signal)
    expect(sent.state).toBe('SUBMITTED')
    const end = await changeMessageRequest(sent, keys[1], signal)
    expect(end.state).toBe('WITHDRAWN')
    expect(end.requestId).toBe(sent.requestId)
    expect(apiRequest.mock.calls).toEqual([
        [path, expect.objectContaining({ method: 'GET' })],
        ...[preview, submitted].map((row, i) => [i ? path + '/withdraw' : path, expect.objectContaining({
            method: 'POST', headers: { 'If-Match': `"${row.revision}"`, 'Idempotency-Key': keys[i] },
        })]),
    ])
})
