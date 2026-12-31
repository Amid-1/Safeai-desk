// frontend/src/pages/ExecutionReceiptsPage.test.tsx
import { render, screen, fireEvent, within } from '@testing-library/react'
import { MemoryRouter, Outlet, Route, Routes } from 'react-router-dom'
import { beforeEach, afterEach, expect, it, vi } from 'vitest'
import { apiRequest } from '../shared/api/http'
import ExecutionReceiptsPage from './ExecutionReceiptsPage'
import ExecutionLogPage from './ExecutionLogPage'

vi.mock('../shared/api/http', () => ({ apiRequest: vi.fn() }))
beforeEach(() => { vi.resetAllMocks() })
afterEach(() => { vi.restoreAllMocks() })

const operationId = '11111111-1111-4111-8111-111111111111'
const completedAt = '2026-01-01T10:00:00Z'
const receipt = {
    operationId, organization: 'Demo Company', completedAt, recordedAt: completedAt,
    resource: 'CHAT', evidence: 'CHAT_SESSION', delivery: null, deliveredAt: null,
}
const knowledge = { ...receipt, resource: 'BASE', evidence: 'KNOWLEDGE_COMMIT', delivery: 'DELIVERED', deliveredAt: completedAt }
const url = '/admin/erasure/receipts'
const journal = '/admin/erasure/executions'
function mount(path = url, tenantRegistry = true, platform = false) {
    const capabilities = { platform, tenantRegistry }
    render(<MemoryRouter initialEntries={[path]}><Routes><Route element={<Outlet context={{capabilities}}/>}>
        <Route path={url} element={<ExecutionReceiptsPage/>}/>
        <Route path={journal} element={<ExecutionLogPage/>}/>
    </Route></Routes></MemoryRouter>)
}

it('does not request receipts without a verified registry scope', () => {
    mount(url, false)
    expect(screen.getByRole('alert')).toBeVisible()
    expect(apiRequest).not.toHaveBeenCalled()
})

it('opens and prints only the selected evidence with explicit limitations', async () => {
    const print = vi.spyOn(window, 'print').mockImplementation(() => undefined)
    vi.mocked(apiRequest).mockResolvedValue({ scope: 'PLATFORM', items: [receipt, knowledge], hasNext: false })
    mount(url, false, true)
    fireEvent.click((await screen.findAllByRole('button', {name: /Открыть выписку/}))[1])
    const dialog = within(screen.getByRole('dialog'))
    expect(dialog.getByText('База знаний')).toBeVisible()
    expect(dialog.getByText('Опубликовано')).toBeVisible()
    expect(dialog.getAllByText(/10:00:00 UTC/)).toHaveLength(3)
    expect(dialog.getByText(/без электронной подписи/)).toBeVisible()
    expect(dialog.queryByText('Содержимое чата')).toBeNull()
    fireEvent.click(dialog.getByText('Распечатать выписку'))
    expect(print).toHaveBeenCalledTimes(1)
    fireEvent.click(dialog.getByRole('button', {name: 'Закрыть окно'}))
    expect(screen.queryByRole('dialog')).toBeNull()
})

it('queries by resource and operation from a completed journal row and rechecks evidence', async () => {
    vi.mocked(apiRequest).mockResolvedValueOnce({scope: 'TENANT', hasNext: false,
        items: [{operationId, organization: 'Demo Company', resource: 'CHAT', attempts: 1,
            state: 'ERASED', updatedAt: completedAt, completedAt}]})
        .mockResolvedValueOnce({ scope: 'TENANT', hasNext: false, items: [receipt] })
    mount(journal + '?state=DONE&resource=CHAT&page=2')
    fireEvent.click(await screen.findByText('Проверить подтверждение'))
    expect(apiRequest).toHaveBeenNthCalledWith(1, '/api' + journal + '?resource=CHAT&state=DONE&page=2', expect.anything())
    expect(apiRequest).toHaveBeenNthCalledWith(2, '/api' + url + '?resource=CHAT&operationId=' + operationId + '&page=0',
        expect.objectContaining({method: 'GET'}))
    fireEvent.click(await screen.findByRole('button', {name: /Открыть выписку/}))
    expect(screen.getByText('Содержимое чата')).toBeVisible()
    expect(screen.queryByText(/Опубликовано/)).toBeNull()
})

it.each([
    { ...receipt, evidence: 'KNOWLEDGE_COMMIT' }, { ...receipt, completedAt: null },
    { ...receipt, recordedAt: '2026-02-30T00:00:00Z' }, { ...receipt, delivery: 'PENDING' },
    { ...knowledge, deliveredAt: null }, { ...knowledge, delivery: 'PENDING' },
    { ...knowledge, organization: '' },
])('fails closed on inconsistent evidence %#', async invalid => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'TENANT', items:[invalid], hasNext:false})
    mount()
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByText('Demo Company')).toBeNull()
})

it.each(['?operationId=invalid', '?page=-1', '?resource=USER', '?resource=CHAT&resource=BASE'])(
    'does not broaden an invalid receipt query %s', query => {
        mount(url + query)
        expect(screen.getByRole('alert')).toBeVisible()
        expect(apiRequest).not.toHaveBeenCalled()
    },
)

it('rejects a receipt returned for another operation', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'TENANT', items:[receipt], hasNext:false})
    mount(url + '?operationId=22222222-2222-4222-8222-222222222222')
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByText('Demo Company')).toBeNull()
})

it('links back to all receipts when the operation lacks evidence', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'TENANT', items:[], hasNext:false})
    mount(url + '?operationId=' + operationId)
    expect(await screen.findByText('Для этой операции нет доступного подтверждения.')).toBeVisible()
    expect(screen.getByRole('link',{name:'Все подтверждения'})).toHaveAttribute('href', url)
    expect(screen.queryByRole('button', {name:/Открыть выписку/})).toBeNull()
})

it('accepts a precise number from the journal and blocks partial searches', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'TENANT', items:[], hasNext:false})
    mount(url + '?resource=CHAT&page=4')
    const search = screen.getByRole('searchbox', {name:'Номер операции'})
    fireEvent.change(search, {target:{value:'11111111'}})
    fireEvent.click(screen.getByText('Найти'))
    expect(await screen.findByRole('alert')).toHaveTextContent('Укажите полный номер')
    expect(apiRequest).toHaveBeenCalledTimes(1)
    fireEvent.change(search, {target:{value:operationId}})
    fireEvent.click(screen.getByText('Найти'))
    expect(await screen.findByText('Для этой операции нет доступного подтверждения.')).toBeVisible()
    expect(apiRequest).toHaveBeenLastCalledWith('/api' + url + '?resource=CHAT&operationId=' + operationId + '&page=0',
        expect.objectContaining({method:'GET'}))
})
