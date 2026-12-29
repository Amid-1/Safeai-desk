// frontend/src/features/chat/controller/MessageErasure.test.tsx
import { StrictMode } from 'react'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError, apiRequest } from '../../../shared/api/http'
import { IDS, assistantMessage, chat, userMessage } from '../../../test/fixtures/chatApiFixtures'
import type { ChatPageController } from './useChatPageController'
import ChatConversationMessages from './ChatConversationMessages'

const user = vi.hoisted(() => ({ roles: ['USER'], id: 'alice', organizationId: 'company', enabled: true }))
vi.mock('../../auth/state/useAuth', () => ({
    useAuth: () => ({ currentUser: user, authStatus: 'authenticated' }),
}))
vi.mock('../../../shared/api/http', async importOriginal => ({
    ...await importOriginal<typeof import('../../../shared/api/http')>(), apiRequest: vi.fn(),
}))

const http = vi.mocked(apiRequest)
const capability = { requestsEnabled: true, executionAvailable: false }
const initial = {
    chatId: IDS.chat, messageId: IDS.userMessage, scope: 'MESSAGE_CONTENT',
    revision: 'a'.repeat(64), state: 'NONE', requestId: null,
    submissionAvailable: true, executionAvailable: false, completionProven: false,
}
const sent = { ...initial, state: 'SUBMITTED', requestId: IDS.request, submissionAvailable: false, revision: 'b'.repeat(64) }
const withdrawn = { ...sent, state: 'WITHDRAWN', revision: 'c'.repeat(64) }
const title = 'Заявка на удаление сообщения'

function page(chatId: string = IDS.chat) {
    const displayMessages = [
        userMessage(), assistantMessage(),
        userMessage({ role: 'SYSTEM', id: IDS.turn }),
        userMessage({ status: 'FAILED', id: IDS.chunk }),
        userMessage({ id: IDS.retrieval, status: 'PENDING' }),
        { ...userMessage({ id: IDS.request }), uiStatus: 'SENDING' },
        assistantMessage({ id: IDS.passport, replyToMessageId: null, content: 'other' }),
    ]
    const controller = {
        activeChat: { ...chat({ id: chatId }), messages: displayMessages },
        displayMessages, answerPassports: {}, activeChatBusy: false,
    } as ChatPageController
    return <ChatConversationMessages controller={controller} />
}

async function start() {
    render(page())
    fireEvent.click(await screen.findByRole('button', { name: title }))
    await screen.findByRole('checkbox')
}

function confirm(name = 'Подать заявку') {
    const button = screen.getByRole('button', { name })
    expect(button).toBeDisabled()
    fireEvent.click(screen.getByRole('checkbox'))
    fireEvent.click(button)
}

beforeEach(() => {
    user.roles = ['USER']
    http.mockResolvedValueOnce(capability)
})

describe('Заявка из чата', () => {
    it('checks capability once, shows only persisted eligible targets and reads only the selected reply', async () => {
        user.roles = ['ADMIN']
        http.mockResolvedValueOnce({ ...initial, scope: 'AI_RESPONSE_CONTENT', messageId: IDS.assistantMessage })
        const ui = render(<StrictMode>{page()}</StrictMode>)
        await screen.findByRole('button', { name: title })
        ui.rerender(<StrictMode>{page()}</StrictMode>)
        expect(screen.getAllByRole('button', { name: /Заявка на удаление/ })).toHaveLength(2)
        expect(http).toHaveBeenCalledExactlyOnceWith('/api/chats/message-erasure/capability', expect.objectContaining({ method: 'GET' }))
        fireEvent.click(screen.getByRole('button', { name: 'Заявка на удаление ответа' }))
        await screen.findByRole('checkbox')
        expect(http.mock.calls[1]?.[0]).toBe(`/api/chats/${IDS.chat}/messages/${IDS.assistantMessage}/erasure`)
        fireEvent.click(screen.getByRole('button', { name: 'Закрыть' }))
        expect(http).toHaveBeenCalledTimes(2)
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    it('requires a new confirmation for each action and retains message text through submit and withdrawal', async () => {
        http.mockResolvedValueOnce(initial).mockResolvedValueOnce(sent).mockResolvedValueOnce(withdrawn)
        await start()
        expect(screen.getByText(/Удаление пока отключено/)).toBeInTheDocument()
        confirm()
        await screen.findByText(/Заявка зарегистрирована/)
        expect(screen.getByText(/Номер заявки/)).toHaveTextContent(IDS.request)
        confirm('Отозвать заявку')
        await screen.findByText(/Заявка отозвана/)
        expect(screen.getByText(/Сейчас заявку подать нельзя/)).toBeInTheDocument()
        expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
        fireEvent.click(screen.getByRole('button', { name: 'Закрыть' }))
        expect(screen.getAllByText('hello').length).toBeGreaterThan(0)
        expect(screen.getByText('answer')).toBeInTheDocument()
        expect(http.mock.calls.map(([, options]) => options?.method)).toEqual(['GET', 'GET', 'POST', 'POST'])
        expect(http.mock.calls[2]?.[0]).toBe(`/api/chats/${IDS.chat}/messages/${IDS.userMessage}/erasure`)
        expect(http.mock.calls[3]?.[0]).toBe(http.mock.calls[2]?.[0] + '/withdraw')
        const keys = http.mock.calls.slice(2).map(([, options]) => new Headers(options?.headers).get('Idempotency-Key'))
        expect(keys[0]).not.toBe(keys[1])
    })

    it('reconciles an ambiguous POST by GET without replaying it automatically', async () => {
        http.mockResolvedValueOnce(initial).mockRejectedValueOnce(new Error('PRIVATE')).mockResolvedValueOnce(sent)
        await start()
        confirm()
        expect(await screen.findByRole('alert')).toHaveTextContent(/Проверьте статус/)
        expect(screen.queryByText(/PRIVATE/)).not.toBeInTheDocument()
        expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
        fireEvent.click(screen.getByRole('button', { name: 'Проверить статус' }))
        await screen.findByText(/Заявка зарегистрирована/)
        expect(http.mock.calls.map(([, options]) => options?.method)).toEqual(['GET', 'GET', 'POST', 'GET'])
    })

    it('reuses the key only after a read of the same revision and explicit reconfirmation', async () => {
        http.mockResolvedValueOnce(initial).mockRejectedValueOnce(new Error('lost')).mockResolvedValueOnce(initial)
            .mockResolvedValueOnce(sent)
        await start()
        confirm()
        fireEvent.click(await screen.findByRole('button', { name: 'Проверить статус' }))
        await screen.findByRole('checkbox')
        confirm()
        await screen.findByText(/Заявка зарегистрирована/)
        expect(http.mock.calls[4]?.[1]?.headers).toEqual(http.mock.calls[2]?.[1]?.headers)
    })

    it('discards stale commands and refreshes the current state on conflict', async () => {
        http.mockResolvedValueOnce(initial).mockRejectedValueOnce(new ApiError('conflict', {}, 409))
            .mockResolvedValueOnce({ ...initial, submissionAvailable: false })
        await start()
        confirm()
        expect(await screen.findByRole('alert')).toHaveTextContent('Данные изменились')
        fireEvent.click(screen.getByRole('button', { name: 'Проверить статус' }))
        await screen.findByText(/Сейчас заявку подать нельзя/)
        expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    })

    it('aborts pending status on chat change and ignores late replies', async () => {
        let resolve!: (value: typeof sent) => void
        http.mockReturnValueOnce(new Promise<typeof sent>(done => { resolve = done }))
        const ui = render(page())
        fireEvent.click(await screen.findByRole('button', { name: title }))
        expect(screen.getByRole('dialog')).toBeInTheDocument()
        ui.rerender(page(IDS.turn))
        expect(http.mock.calls[1]?.[1]?.signal?.aborted).toBe(true)
        await act(async () => { resolve(sent) })
        expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
        expect(screen.queryByText(/Заявка зарегистрирована/)).not.toBeInTheDocument()
    })

    it('hides the action on capability failure or for a mixed super-admin', async () => {
        user.roles = ['USER', 'SUPER_ADMIN']
        const ui = render(page())
        expect(http).not.toHaveBeenCalled()
        http.mockReset().mockRejectedValueOnce(new Error('down'))
        user.roles = ['USER']
        ui.rerender(page())
        await waitFor(() => expect(http).toHaveBeenCalledTimes(1))
        expect(screen.queryByRole('button', { name: title })).not.toBeInTheDocument()
    })
})
