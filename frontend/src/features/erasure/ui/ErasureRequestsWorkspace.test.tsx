// frontend/src/features/erasure/ui/ErasureRequestsWorkspace.test.tsx
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { ErasureRequestsWorkspace } from './ErasureRequestsWorkspace'
import * as api from '../api/erasureApi'
import { ApiError } from '../../../shared/api/http'
import { loadCapabilities } from '../api/workspaceApi'
import { getArchivedChats } from '../../chat/api/chatApi'
import type { ChatSliceResponse, Chat } from '../../chat/api/chatApi'

vi.mock('../api/workspaceApi', () => ({loadCapabilities: vi.fn()}))

vi.mock('../../chat/api/chatApi', () => ({
    getArchivedChats: vi.fn(),
    getChats: vi.fn(async () => ({ content: [
        { id: 'a8517423-018f-412b-95a2-9c79748bf19a', title: 'Рабочий чат' },
    ] })),
}))
vi.mock('../../../entities/knowledge/api/knowledgeApi', () => ({
    getKnowledgeBases: vi.fn(async () => ({ content: [] })),
}))
vi.mock('../../../entities/knowledge/api/knowledgeDocumentApi', () => ({
    getKnowledgeDocuments: vi.fn(async () => ({ content: [] })),
}))

vi.mock('../api/erasureApi', () => ({
    loadMine: vi.fn(), loadTenantQueue: vi.fn(), previewCase: vi.fn(),
    createDraft: vi.fn(), submitDraft: vi.fn(), withdrawCase: vi.fn(),
}))
const user = {
    id: 'c8a26ea0-3fd9-45e6-a4b8-d7f9f83b4c54',
    organizationId: '83155da1-4fae-4629-abde-9e09aa500b13',
    roles: ['USER'],
}

describe('R1a user interface', () => {
    beforeEach(() => {
        vi.clearAllMocks()
        vi.mocked(api.loadMine).mockResolvedValue([])
        vi.mocked(getArchivedChats).mockResolvedValue({content: [], page: 0, size: 100, first: true, last: true, hasNext: false, hasPrevious: false})
        vi.mocked(loadCapabilities).mockResolvedValue({platform: false, tenantRegistry: false, personalRequests: true, reviewQueue: false, requestsEnabled: true, approvalsEnabled: false})
    })

    it.each([
        { type: 'CHAT_MESSAGE', id: user.id },
        { type: 'AI_RESPONSE', id: user.id },
        { type: 'CHAT', id: user.id, scope: 'MESSAGE_CONTENT' },
        { type: 'CHAT', id: user.id, messageId: user.organizationId },
        { type: 'CHAT', id: user.id, scope: 'AI_RESPONSE_CONTENT' },
    ])('refuses unsupported targets without selecting a chat or account ($type)', erasureTarget => {
        render(<MemoryRouter initialEntries={[{ pathname: '/my/erasure-requests', state: { erasureTarget } }]}>
            <ErasureRequestsWorkspace user={user} />
        </MemoryRouter>)
        expect(screen.getByRole('alert')).toHaveTextContent('Не удалось определить объект заявки')
        expect(loadCapabilities).not.toHaveBeenCalled()
        expect(api.previewCase).not.toHaveBeenCalled()
        expect(api.createDraft).not.toHaveBeenCalled()
    })

    it('clearly refuses to promise physical deletion', async () => {
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        expect(await screen.findByText('Заявок пока нет.')).toBeInTheDocument()
        expect(await screen.findByText(/Рассмотрение и удаление данных по заявкам пока недоступны/)).toBeInTheDocument()
        expect(screen.queryByText('Удалить навсегда')).not.toBeInTheDocument()
    })

    it('does not advertise intake when the server has paused new requests', async () => {
        vi.mocked(loadCapabilities).mockResolvedValue({platform: false, tenantRegistry: false,
            personalRequests: true, reviewQueue: false, requestsEnabled: false, approvalsEnabled: false})
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        expect(await screen.findByText(/Подача новых заявок сейчас недоступна/)).toBeInTheDocument()
        expect(screen.queryByText(/Сейчас заявки можно подать/)).not.toBeInTheDocument()
    })

    const draft: api.CaseView = {
        requestId: user.organizationId, resourceId: user.id, resourceType: 'USER_ACCOUNT',
        operation: 'DELETE_ACCOUNT', scope: 'PERSONAL_DATA_AND_ACCESS', version: 0,
        createdAt: '2026-07-01T10:00:00Z', state: 'DRAFT', executionStarted: false, completionProven: false,
    }
    const preview: api.Preview = {
        previewId: user.id, previewDigest: 'a'.repeat(64), expectedResourceVersion: 0,
        expiresAt: new Date(Date.now() + 600_000).toISOString(), executionAvailable: false,
    }

    it.each(['paused', 'unconfirmed'])('blocks intake while %s but keeps withdrawal available', async mode => {
        vi.mocked(api.loadMine).mockResolvedValue([draft])
        if (mode === 'paused') {
            vi.mocked(loadCapabilities).mockResolvedValue({platform: false, tenantRegistry: false,
                personalRequests: false, reviewQueue: false, requestsEnabled: false, approvalsEnabled: false})
        } else {
            vi.mocked(loadCapabilities).mockRejectedValue(new Error('offline'))
        }
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        expect(screen.getByText('Проверить данные')).toBeDisabled()
        await screen.findByText(mode === 'paused' ? /Подача новых заявок сейчас недоступна/ : /Обновите список/)
        for (const name of ['Проверить данные', 'Подать заявку']) {
            const button = screen.getByRole('button', {name})
            expect(button).toBeDisabled()
            fireEvent.click(button)
        }
        expect(api.previewCase).not.toHaveBeenCalled()
        expect(api.submitDraft).not.toHaveBeenCalled()
        expect(screen.getByText('Отозвать заявку')).toBeEnabled()
    })

    it('requires confirmed intake again after refreshing an existing preview', async () => {
        vi.mocked(api.previewCase).mockResolvedValue(preview)
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText(/Сейчас заявки можно подать/)
        fireEvent.click(screen.getByText('Проверить данные'))
        expect(await screen.findByText('Создать черновик')).toBeEnabled()
        expect(screen.getByText(/Черновик — это сохранённая заявка без отправки/)).toBeVisible()
        vi.mocked(loadCapabilities).mockRejectedValueOnce(new Error('offline'))
        fireEvent.click(screen.getByText('Обновить'))
        await screen.findByText(/Обновите список/)
        expect(screen.getByText('Создать черновик')).toBeDisabled()
        fireEvent.click(screen.getByText('Обновить'))
        await waitFor(() => expect(screen.getByText('Создать черновик')).toBeEnabled())
        expect(api.createDraft).not.toHaveBeenCalled()
    })

    it.each(['invalid', '2020-01-01T00:00:00Z'])('supports a fresh check when expiry is %s', async expiresAt => {
        vi.mocked(api.previewCase).mockResolvedValueOnce({...preview, expiresAt}).mockResolvedValueOnce(preview)
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText(/Сейчас заявки можно подать/)
        fireEvent.click(screen.getByText('Проверить данные'))
        expect(await screen.findByText(/Срок проверки истёк/)).toBeVisible()
        expect(screen.queryByText('Создать черновик')).not.toBeInTheDocument()
        fireEvent.click(screen.getByText('Проверить данные'))
        expect(await screen.findByText('Создать черновик')).toBeEnabled()
        expect(api.previewCase).toHaveBeenCalledTimes(2)
        expect(api.createDraft).not.toHaveBeenCalled()
    })

    it('offers recheck after a stale version without exposing raw server text or creating a second draft', async () => {
        vi.mocked(api.previewCase).mockResolvedValue(preview)
        vi.mocked(api.createDraft).mockRejectedValueOnce(new ApiError('sensitive', {}, 409))
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText(/Сейчас заявки можно подать/)
        fireEvent.click(screen.getByText('Проверить данные'))
        fireEvent.click(await screen.findByText('Создать черновик'))
        expect(await screen.findByRole('alert')).toHaveTextContent(/Обновите историю заявок/)
        expect(screen.getByText('Проверить данные')).toBeEnabled()
        expect(screen.queryByText(/sensitive/)).not.toBeInTheDocument()
        expect(api.createDraft).toHaveBeenCalledTimes(1)
        expect(api.submitDraft).not.toHaveBeenCalled()
    })

    it('does not offer tenant offboarding to ordinary users', async () => {
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        expect(screen.queryByRole('option', { name: 'Моя организация' })).not.toBeInTheDocument()
    })

    it('disables preview when document id is missing', async () => {
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        await act(async () => {
            fireEvent.change(screen.getByLabelText('Что вы хотите удалить'),
                { target: { value: 'KNOWLEDGE_DOCUMENT' } })
        })
        expect(screen.getByRole('button', { name: 'Проверить данные' })).toBeDisabled()
    })

    it('shows an error instead of claiming success when loading fails', async () => {
        vi.mocked(api.loadMine).mockRejectedValue(new Error('connection failed'))
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await waitFor(() => expect(screen.getByRole('alert')).toBeInTheDocument())
        expect(screen.queryByText('Заявка зарегистрирована.')).not.toBeInTheDocument()
        expect(screen.queryByText('Заявок пока нет.')).not.toBeInTheDocument()
        expect(screen.queryByRole('button', {name: 'Отозвать заявку'})).not.toBeInTheDocument()
    })

    it('does not expose submit or withdraw actions without a case', async () => {
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        expect(screen.queryByRole('button', { name: 'Подать заявку' })).not.toBeInTheDocument()
        expect(screen.queryByRole('button', { name: 'Отозвать заявку' })).not.toBeInTheDocument()
    })

    it('offers only server-returned chat choices, never manual UUID input', async () => {
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        fireEvent.change(screen.getByLabelText('Что вы хотите удалить'),
            { target: { value: 'CHAT' } })
        expect(await screen.findByRole('option', { name: 'Рабочий чат' })).toBeInTheDocument()
        expect(screen.getByText(/всей переписки в выбранном чате/)).toBeVisible()
        fireEvent.click(screen.getByText('Кто рассматривает заявки?'))
        expect(screen.getByText(/Нельзя согласовать собственную заявку/)).toBeVisible()
        expect(screen.queryByLabelText('UUID')).not.toBeInTheDocument()
        expect(screen.getByRole('button', { name: 'Проверить данные' })).toBeDisabled()
        fireEvent.change(screen.getByLabelText('Чат'),
            { target: { value: 'a8517423-018f-412b-95a2-9c79748bf19a' } })
        expect(screen.getByRole('button', { name: 'Проверить данные' })).toBeEnabled()
    })

    it('withdraws only after explicit confirmation in the dialog', async () => {
        const item: api.CaseView = {
            requestId: user.organizationId, resourceId: user.id, resourceType: 'USER_ACCOUNT',
            operation: 'DELETE_ACCOUNT', scope: 'PERSONAL_DATA_AND_ACCESS', version: 1,
            createdAt: new Date().toISOString(), state: 'SUBMITTED', executionStarted: false, completionProven: false,
        }
        vi.mocked(api.loadMine).mockResolvedValue([item])
        vi.mocked(api.withdrawCase).mockResolvedValue({...item, state: 'WITHDRAWN'})
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        const button = await screen.findByRole('button', {name: 'Отозвать заявку'})
        fireEvent.click(button)
        fireEvent.click(within(await screen.findByRole('dialog')).getByText('Отмена'))
        expect(api.withdrawCase).not.toHaveBeenCalled()
        fireEvent.click(button)
        fireEvent.click(within(await screen.findByRole('dialog')).getByText('Отозвать заявку'))
        expect(await screen.findByText('Заявка отозвана.')).toBeVisible()
        expect(api.withdrawCase).toHaveBeenCalledWith(item)
    })

    it('creates a preview only for an authorized server response', async () => {
        vi.mocked(api.previewCase).mockResolvedValue({
            previewId: '2ff03c9c-44af-4c8a-abd9-8de2402b6d7b',
            previewDigest: 'a'.repeat(64), expectedResourceVersion: 0,
            expiresAt: '2030-01-01T12:00:00Z', executionAvailable: false,
        })
        render(<MemoryRouter><ErasureRequestsWorkspace user={user} /></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        fireEvent.click(screen.getByRole('button', { name: 'Проверить данные' }))
        expect(await screen.findByText(/Данные проверены/)).toBeInTheDocument()
        expect(screen.getByRole('button', { name: 'Создать черновик' })).toBeEnabled()
        expect(vi.mocked(api.createDraft)).not.toHaveBeenCalled()
    })
    it('keeps the exact created draft in the form until explicit submission', async () => {
        const draft: api.CaseView = {
            requestId: user.organizationId, resourceId: user.id, resourceType: 'USER_ACCOUNT',
            operation: 'DELETE_ACCOUNT', scope: 'PERSONAL_DATA_AND_ACCESS', version: 1,
            createdAt: new Date().toISOString(), state: 'DRAFT', executionStarted: false, completionProven: false,
        }
        vi.mocked(api.previewCase).mockResolvedValue({
            previewId: user.id, previewDigest: 'a'.repeat(64), expectedResourceVersion: 0,
            expiresAt: new Date(Date.now() + 60000).toISOString(), executionAvailable: false,
        })
        vi.mocked(api.createDraft).mockResolvedValue(draft)
        vi.mocked(api.submitDraft).mockResolvedValue({...draft, state: 'SUBMITTED'})
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText('Заявок пока нет.')
        const form = within(screen.getByRole('region', {name: 'Новая заявка'}))
        fireEvent.click(form.getByText('Проверить данные'))
        vi.mocked(api.loadMine).mockResolvedValue([{...draft, requestId: user.id}, draft])
        fireEvent.click(await form.findByText('Создать черновик'))
        const submit = await form.findByText('Подать заявку')
        await waitFor(() => expect(submit).toBeEnabled())
        expect(api.submitDraft).not.toHaveBeenCalled()
        vi.mocked(api.loadMine).mockResolvedValue([{...draft, state: 'SUBMITTED'}])
        fireEvent.click(submit)
        expect(await form.findByText(/Заявка зарегистрирована/)).toBeVisible()
        expect(api.submitDraft).toHaveBeenCalledExactlyOnceWith(draft)
    })

    it('preserves a contextual archived chat absent from the active list without auto-submission', async () => {
        const id = '33333333-3333-4333-8333-333333333333'
        render(<MemoryRouter initialEntries={[{ pathname: '/my/erasure-requests', state: { erasureTarget: { type: 'CHAT', id }, from: '/chat' } }]}>
            <ErasureRequestsWorkspace user={user} />
        </MemoryRouter>)
        await screen.findByRole('option', { name: 'Рабочий чат' })
        expect(screen.getByRole('option', { name: 'Чат из карточки' })).toBeInTheDocument()
        expect(screen.getByLabelText('Чат')).toHaveValue(id)
        expect(api.previewCase).not.toHaveBeenCalled()
        expect(api.createDraft).not.toHaveBeenCalled()
        expect(api.submitDraft).not.toHaveBeenCalled()
    })
    it('prefills a contextual chat but does not submit, preview or create automatically', async () => {
        const id = 'a8517423-018f-412b-95a2-9c79748bf19a'
        render(<MemoryRouter initialEntries={[{ pathname: '/my/erasure-requests', state: { erasureTarget: { type: 'CHAT', id } } }]}>
            <ErasureRequestsWorkspace user={user} />
        </MemoryRouter>)
        await screen.findByRole('option', { name: 'Рабочий чат' })
        expect(screen.getByLabelText('Чат')).toHaveValue(id)
        expect(api.previewCase).not.toHaveBeenCalled()
        expect(api.createDraft).not.toHaveBeenCalled()
        expect(api.submitDraft).not.toHaveBeenCalled()
    })

    it('shows an authorized archived title without loading chat contents or creating a case', async () => {
        const id = '33333333-3333-4333-8333-333333333333'
        const archived: Chat = {id, title: 'Архивный проект', createdAt: '2026-11-01T12:00:00Z', updatedAt: '2026-11-02T12:00:00Z'}
        const page: ChatSliceResponse<Chat> = {content: [archived], page: 0, size: 100, first: true, last: true, hasNext: false, hasPrevious: false}
        vi.mocked(getArchivedChats).mockResolvedValue(page)
        render(<MemoryRouter initialEntries={[{pathname: '/my/erasure-requests', state: {erasureTarget: {type: 'CHAT', id}}}]}><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        expect(await screen.findByRole('option', {name: archived.title})).toBeInTheDocument()
        expect(screen.getByLabelText('Чат')).toHaveValue(id)
        expect(api.previewCase).not.toHaveBeenCalled()
        expect(api.createDraft).not.toHaveBeenCalled()
        expect(api.submitDraft).not.toHaveBeenCalled()
    })

    it.each([false, true])('shows review history only after server capability: %s', async approvalsEnabled => {
        const requestId = '33333333-3333-4333-8333-333333333333'
        vi.mocked(api.loadMine).mockResolvedValue([{requestId, resourceId: user.id, resourceType: 'USER_ACCOUNT', operation: 'DELETE_ACCOUNT', scope: 'PERSONAL_DATA_AND_ACCESS', state: 'SUBMITTED', version: 1, createdAt: '2026-11-01T12:00:00Z', executionStarted: false, completionProven: false}])
        vi.mocked(loadCapabilities).mockResolvedValue({platform: false, tenantRegistry: false, personalRequests: true, reviewQueue: false, requestsEnabled: true, approvalsEnabled})
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText('Зарегистрирована')
        if (approvalsEnabled) expect(await screen.findByRole('link', {name: 'История рассмотрения'})).toHaveAttribute('href', `/my/erasure-requests/${requestId}`)
        else {
            expect(screen.queryByRole('link', {name: 'История рассмотрения'})).not.toBeInTheDocument()
            expect(await screen.findByText(/Рассмотрение и удаление данных по заявкам пока недоступны/)).toBeInTheDocument()
        }
        expect(screen.getByRole('button', {name: 'Отозвать заявку'})).toBeEnabled()
    })

    it('does not offer a review link when the capability request fails', async () => {
        const requestId = '33333333-3333-4333-8333-333333333333'
        vi.mocked(api.loadMine).mockResolvedValue([{requestId, resourceId: user.id, resourceType: 'USER_ACCOUNT', operation: 'DELETE_ACCOUNT', scope: 'PERSONAL_DATA_AND_ACCESS', state: 'SUBMITTED', version: 1, createdAt: '2026-11-01T12:00:00Z', executionStarted: false, completionProven: false}])
        vi.mocked(loadCapabilities).mockRejectedValue(new Error('unavailable'))
        render(<MemoryRouter><ErasureRequestsWorkspace user={user}/></MemoryRouter>)
        await screen.findByText(/Доступ к рассмотрению не подтверждён\. Обновите список\./)
        expect(screen.queryByRole('link', {name: 'История рассмотрения'})).not.toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Отозвать заявку'})).toBeEnabled()
    })

})
