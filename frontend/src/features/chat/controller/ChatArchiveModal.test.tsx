// frontend/src/features/chat/controller/ChatArchiveModal.test.tsx
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../../../shared/api/http'
import { chat, userMessage, assistantMessage, IDS, AT } from '../../../test/fixtures/chatApiFixtures'
import type { Chat, ChatSliceResponse } from '../api/chatApi'
import {
    getArchivedChats, getArchivedChatDetails, restoreChat,
    getChatErasureCapability, getChatErasureOperation, listChatErasureOperations,
    requestChatContentErasure,
} from '../api/chat/chatArchiveClient'
import type { ChatErasureOperation } from '../api/chat/chatArchiveClient'
import ChatArchiveModal from './ChatArchiveModal'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router-dom'
import { ErasureEntryContext } from '../../../shared/ui/erasureEntryContext'

const auth = vi.hoisted(() => ({ roles: ['ADMIN'] }))
vi.mock('../../auth/state/useAuth', () => ({
    useAuth: () => ({ currentUser: { roles: auth.roles } }),
}))
vi.mock('../api/chat/chatArchiveClient')
vi.mock('../../../shared/lib/secureUuid', () => ({
    createSecureUuid: () => 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
}))

const archived = chat({ title: 'Архивный чат' })
const other = chat({ id: IDS.turn, title: 'Другой чат' })
const detail = { ...archived, messages: [userMessage(), assistantMessage()] }
const capability = { allowed: true, reason: 'ENABLED', version: 5 }
const operation: ChatErasureOperation = {
    chatId: archived.id, operationId: IDS.operation, state: 'ERASING',
    createdAt: AT, completedAt: null, lastErrorCode: null,
}

function page(content: Chat[], index = 0, hasNext = false): ChatSliceResponse<Chat> {
    return { content, page: index, size: 50, first: index === 0, last: !hasNext,
        hasNext, hasPrevious: index > 0 }
}

function status(code: number) {
    return new ApiError('request failed', {}, code)
}

function mount() {
    const onChanged = vi.fn()
    const onClose = vi.fn()
    render(<ChatArchiveModal onClose={onClose} onChanged={onChanged} />)
    return { onChanged, onClose }
}

async function open() {
    fireEvent.click(await screen.findByRole('button', { name: archived.title }))
    await screen.findByRole('heading', { name: archived.title })
}

async function inspect() {
    fireEvent.click(screen.getByRole('button', { name: /Проверить возможность удаления/ }))
}

async function confirm() {
    const title = await screen.findByLabelText('Введите точное название чата')
    const phrase = screen.getByLabelText('Введите УДАЛИТЬ НАВСЕГДА')
    const button = screen.getByRole('button', { name: 'Подтвердить удаление' })
    expect(button).toBeDisabled()
    fireEvent.change(title, { target: { value: 'неверное название' } })
    fireEvent.change(phrase, { target: { value: 'УДАЛИТЬ НАВСЕГДА' } })
    expect(button).toBeDisabled()
    fireEvent.change(title, { target: { value: archived.title } })
    expect(button).toBeEnabled()
    await act(async () => { fireEvent.click(button) })
}

beforeEach(() => {
    auth.roles = ['ADMIN']
    vi.mocked(getArchivedChats).mockResolvedValue(page([archived]))
    vi.mocked(getArchivedChatDetails).mockResolvedValue(detail)
    vi.mocked(listChatErasureOperations).mockResolvedValue([])
    vi.mocked(getChatErasureOperation).mockRejectedValue(status(404))
    vi.mocked(getChatErasureCapability).mockResolvedValue(capability)
    vi.mocked(restoreChat).mockResolvedValue(undefined)
    vi.mocked(requestChatContentErasure).mockResolvedValue(operation)
})

describe('ChatArchiveModal', () => {
    it('allows a non-admin to read and restore but not erase or query erasure history', async () => {
        auth.roles = ['USER']
        const { onChanged } = mount()
        await open()
        expect(screen.getByText('hello')).toBeInTheDocument()
        expect(screen.getByText('answer')).toBeInTheDocument()
        expect(screen.queryByRole('button', { name: /Проверить возможность удаления/ })).not.toBeInTheDocument()
        expect(listChatErasureOperations).not.toHaveBeenCalled()
        vi.mocked(getArchivedChats).mockResolvedValue(page([]))
        fireEvent.click(screen.getByRole('button', { name: 'Восстановить чат' }))
        await screen.findByText('Архив пуст.')
        expect(restoreChat).toHaveBeenCalledWith(archived.id)
        expect(onChanged).toHaveBeenCalledTimes(1)
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it('filters loaded archive titles without reading details or mutating chats', async () => {
        vi.mocked(getArchivedChats).mockResolvedValue(page([archived, other], 0, true))
        mount()
        await screen.findByRole('button', {name: archived.title})
        const search = screen.getByRole('searchbox', {name: 'Поиск по архиву чатов'})
        fireEvent.change(search, {target: {value: 'ДРУГОЙ'}})
        expect(screen.queryByRole('button', {name: archived.title})).not.toBeInTheDocument()
        expect(screen.getByRole('button', {name: other.title})).toBeInTheDocument()
        fireEvent.change(search, {target: {value: 'нет совпадений'}})
        expect(screen.getByText('В загруженных чатах ничего не найдено.')).toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Загрузить ещё'})).toBeEnabled()
        expect(getArchivedChatDetails).not.toHaveBeenCalled()
        expect(restoreChat).not.toHaveBeenCalled()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it('labels mock assistant output without removing literal user text', async () => {
        vi.mocked(getArchivedChatDetails).mockResolvedValue({...archived, messages: [
            userMessage({content: 'Mock AI provider response: user text'}),
            assistantMessage({content: 'Mock AI provider response: sample', model: 'mock-safeai'}),
        ]})
        mount()
        await open()
        expect(screen.getByText('Тестовый ответ')).toBeInTheDocument()
        expect(screen.getByText('sample')).toBeInTheDocument()
        expect(screen.getByText('Mock AI provider response: user text')).toBeInTheDocument()
    })

    it('allows a requester to navigate from the archive without restore or legacy erasure', async () => {
        auth.roles = ['USER']
        function Destination() {
            const location = useLocation()
            return <p>{location.state?.erasureTarget?.id} {location.state?.from}</p>
        }
        render(<ErasureEntryContext.Provider value={true}><MemoryRouter initialEntries={['/chat']}><Routes>
            <Route path="/chat" element={<ChatArchiveModal onClose={vi.fn()} onChanged={vi.fn()} />} />
            <Route path="/my/erasure-requests" element={<Destination />} />
        </Routes></MemoryRouter></ErasureEntryContext.Provider>)
        await open()
        fireEvent.click(screen.getByRole('link', { name: 'Оформить заявку на удаление чата…' }))
        expect(screen.getByText(`${archived.id} /chat`)).toBeInTheDocument()
        expect(restoreChat).not.toHaveBeenCalled()
        expect(getChatErasureCapability).not.toHaveBeenCalled()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it('explains retention refusal without starting an erasure', async () => {
        vi.mocked(getChatErasureCapability).mockResolvedValue({ ...capability, allowed: false, reason: 'RETENTION_NOT_APPROVED' })
        mount()
        await open()
        await inspect()
        expect(await screen.findByRole('alert')).toHaveTextContent('Физическое удаление содержимого пока недоступно: обязательные условия хранения и безопасности не подтверждены.')
        expect(screen.getByRole('region', {name: 'Удаление содержимого чата'})).toContainElement(screen.getByRole('alert'))
        expect(screen.queryByLabelText('Введите точное название чата')).not.toBeInTheDocument()
        expect(screen.queryByRole('link', { name: 'Оформить заявку на удаление чата…' })).not.toBeInTheDocument()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it('loads another page without duplicating the existing chat', async () => {
        vi.mocked(getArchivedChats).mockResolvedValueOnce(page([archived], 0, true))
            .mockResolvedValueOnce(page([archived, other], 1))
        mount()
        fireEvent.click(await screen.findByRole('button', { name: 'Загрузить ещё' }))
        await screen.findByRole('button', { name: other.title })
        expect(screen.getAllByRole('button', { name: archived.title })).toHaveLength(1)
        expect(getArchivedChats).toHaveBeenLastCalledWith(1, 50)
        expect(screen.queryByRole('button', { name: 'Загрузить ещё' })).not.toBeInTheDocument()
    })

    it('only treats a forbidden erasure history as optional', async () => {
        vi.mocked(listChatErasureOperations).mockRejectedValue(status(403))
        mount()
        await screen.findByRole('button', { name: archived.title })
        expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    })

    it('surfaces an unexpected archive loading failure', async () => {
        vi.mocked(getArchivedChats).mockRejectedValue(status(503))
        mount()
        expect(await screen.findByRole('alert')).toHaveTextContent('Не удалось загрузить архив.')
    })

    it('blocks erasure when the server denies the capability', async () => {
        vi.mocked(getChatErasureCapability).mockResolvedValue({ ...capability, allowed: false, reason: 'RETENTION' })
        mount()
        await open()
        await inspect()
        expect(await screen.findByRole('alert')).toHaveTextContent('Удаление недоступно.')
        expect(screen.getByRole('alert')).not.toHaveTextContent('RETENTION')
        expect(screen.queryByLabelText('Введите точное название чата')).not.toBeInTheDocument()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it('fails closed if checking an existing operation returns an unexpected error', async () => {
        vi.mocked(getChatErasureOperation).mockRejectedValue(status(503))
        mount()
        await open()
        await inspect()
        expect(await screen.findByRole('alert')).toHaveTextContent('Удаление заблокировано.')
        expect(getChatErasureCapability).not.toHaveBeenCalled()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })

    it.each([
        ['ERASING', 'Удаление выполняется'], ['NEEDS_REVIEW', 'Требуется проверка'],
        ['BLOCKED_BY_RETENTION', 'Заблокировано политикой хранения'], ['ERASED', 'Содержимое удалено'],
    ] as const)(
        'reconciles an existing %s operation without creating a new erasure', async (state, label) => {
            vi.mocked(getChatErasureOperation).mockResolvedValue({ ...operation, state })
            mount()
            await open()
            await inspect()
            expect(await screen.findByRole('status')).toHaveTextContent(label)
            expect(screen.queryByText('hello')).not.toBeInTheDocument()
            expect(getChatErasureCapability).not.toHaveBeenCalled()
            expect(requestChatContentErasure).not.toHaveBeenCalled()
        },
    )

    it('allows a fresh confirmation after a cancelled operation but sends nothing on cancel', async () => {
        vi.mocked(getChatErasureOperation).mockResolvedValue({ ...operation, state: 'CANCELLED' })
        mount()
        await open()
        await inspect()
        await screen.findByLabelText('Введите УДАЛИТЬ НАВСЕГДА')
        expect(screen.getByRole('dialog', {name: 'Удалить содержимое чата?'})).toBeVisible()
        expect(screen.queryByRole('button', {name: 'Восстановить чат'})).not.toBeInTheDocument()
        fireEvent.click(screen.getByRole('button', { name: 'Отмена' }))
        expect(screen.getByRole('button', {name: 'Восстановить чат'})).toBeEnabled()
        expect(screen.queryByLabelText('Введите УДАЛИТЬ НАВСЕГДА')).not.toBeInTheDocument()
        expect(requestChatContentErasure).not.toHaveBeenCalled()
        expect(screen.getByText('hello')).toBeInTheDocument()
    })

    it('rejects a stale version before issuing a destructive request', async () => {
        vi.mocked(getChatErasureCapability).mockResolvedValueOnce(capability)
            .mockResolvedValueOnce({ ...capability, version: 6 })
        mount()
        await open()
        await inspect()
        await confirm()
        expect(await screen.findByRole('alert')).toHaveTextContent('Чат изменился')
        expect(requestChatContentErasure).not.toHaveBeenCalled()
        expect(screen.queryByLabelText('Введите точное название чата')).not.toBeInTheDocument()
    })

    it('sends erasure only after exact confirmation, then hides content and shows acceptance', async () => {
        const { onChanged } = mount()
        await open()
        await inspect()
        await confirm()
        expect(await screen.findByRole('status')).toHaveTextContent('Удаление выполняется')
        expect(screen.getByRole('heading', { name: 'Содержимое недоступно' })).toBeInTheDocument()
        expect(requestChatContentErasure).toHaveBeenCalledExactlyOnceWith(archived.id, archived.title, 5, IDS.request)
        expect(screen.queryByText('hello')).not.toBeInTheDocument()
        expect(screen.queryByRole('button', { name: 'Восстановить чат' })).not.toBeInTheDocument()
        await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1))
    })

    it('reconciles an ambiguous response instead of creating a second destructive request', async () => {
        vi.mocked(requestChatContentErasure).mockRejectedValue(status(503))
        vi.mocked(getChatErasureOperation).mockRejectedValueOnce(status(404))
            .mockResolvedValueOnce({ ...operation, state: 'ERASED' })
        mount()
        await open()
        await inspect()
        await confirm()
        expect(await screen.findByRole('status')).toHaveTextContent('Содержимое удалено')
        expect(requestChatContentErasure).toHaveBeenCalledTimes(1)
        expect(getChatErasureOperation).toHaveBeenCalledTimes(2)
        expect(screen.queryByText('hello')).not.toBeInTheDocument()
    })

    it('does not expose legacy erasure to a mixed super-admin role', async () => {
        auth.roles = ['ADMIN', 'SUPER_ADMIN']
        mount()
        await open()
        expect(screen.queryByRole('button', { name: /Проверить возможность удаления/ })).not.toBeInTheDocument()
        expect(listChatErasureOperations).not.toHaveBeenCalled()
    })

    it('requires fresh confirmation after a lost response and repeated 404s', async () => {
        vi.mocked(requestChatContentErasure).mockRejectedValueOnce(status(503))
        mount()
        await open()
        await inspect()
        await confirm()
        fireEvent.click(await screen.findByRole('button', { name: 'Проверить статус стирания' }))
        expect(await screen.findByLabelText('Введите точное название чата')).toHaveValue('')
        expect(screen.getByLabelText('Введите УДАЛИТЬ НАВСЕГДА')).toHaveValue('')
        expect(requestChatContentErasure).toHaveBeenCalledTimes(1)
        expect(getChatErasureOperation).toHaveBeenCalledTimes(3)
    })

    it('requires a status check after losing both DELETE and reconciliation responses', async () => {
        vi.mocked(requestChatContentErasure).mockRejectedValue(status(503))
        vi.mocked(getChatErasureOperation).mockRejectedValueOnce(status(404))
            .mockRejectedValueOnce(status(503)).mockResolvedValueOnce(operation)
        mount()
        await open()
        await inspect()
        await confirm()
        const retry = await screen.findByRole('button', { name: 'Проверить статус стирания' })
        expect(screen.queryByRole('button', { name: 'Подтвердить удаление' })).not.toBeInTheDocument()
        expect(screen.getByRole('button', { name: 'Восстановить чат' })).toBeDisabled()
        fireEvent.click(retry)
        expect(await screen.findByRole('status')).toHaveTextContent('Удаление выполняется')
        expect(requestChatContentErasure).toHaveBeenCalledTimes(1)
        expect(getChatErasureOperation).toHaveBeenCalledTimes(3)
    })

    it('closes confirmation on failed revalidation without reporting a sent request', async () => {
        vi.mocked(getChatErasureCapability).mockResolvedValueOnce(capability)
            .mockRejectedValueOnce(status(403))
        mount()
        await open()
        await inspect()
        await confirm()
        expect(await screen.findByRole('alert')).toHaveTextContent('Запрос на стирание не отправлен')
        expect(getChatErasureOperation).toHaveBeenCalledTimes(1)
        expect(requestChatContentErasure).not.toHaveBeenCalled()
        expect(screen.queryByLabelText('Введите УДАЛИТЬ НАВСЕГДА')).not.toBeInTheDocument()
    })

    it('keeps accepted status when refreshing the archive fails', async () => {
        mount()
        await open()
        await inspect()
        vi.mocked(getArchivedChats).mockRejectedValueOnce(status(503))
        await confirm()
        expect(await screen.findByRole('alert')).toHaveTextContent('Не удалось обновить архив')
        expect(screen.getByRole('status')).toHaveTextContent('Удаление выполняется')
        expect(getChatErasureOperation).toHaveBeenCalledTimes(1)
    })

    it('opens the explicitly archived chat directly, without submitting deletion', async () => {
        render(<ChatArchiveModal onClose={vi.fn()} onChanged={vi.fn()} initialChatId={archived.id}/>)
        await screen.findByRole('heading', { name: archived.title })
        expect(screen.getByRole('button', { name: archived.title })).toHaveAttribute('aria-pressed', 'true')
        expect(requestChatContentErasure).not.toHaveBeenCalled()
    })
})
