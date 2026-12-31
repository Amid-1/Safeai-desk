// frontend/src/pages/ErasureLifecyclePage.test.tsx
import { fireEvent, render, screen } from '@testing-library/react'
import { MemoryRouter, Outlet, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { apiRequest } from '../shared/api/http'
import { intakeTypes } from '../features/erasure/api/lifecycle'
import ErasureLifecyclePage from './ErasureLifecyclePage'
import ErasurePermissionsPage from './ErasurePermissionsPage'
import ErasureRestrictionsPage from './ErasureRestrictionsPage'

vi.mock('../shared/api/http', () => ({ apiRequest: vi.fn() }))
beforeEach(() => { vi.resetAllMocks() })
const request = vi.mocked(apiRequest)
function mount(path: string, scope = 'TENANT', reviewQueue = false) {
    const capabilities = { platform: scope === 'PLATFORM', tenantRegistry: scope === 'TENANT', reviewQueue }
    render(<MemoryRouter initialEntries={[path]}><Routes>
        <Route element={<Outlet context={{ capabilities, loading: false, failed: false }}/>}>
            <Route path="/lifecycle" element={<ErasureLifecyclePage/>}/>
            <Route path="/permissions" element={<ErasurePermissionsPage/>}/>
            <Route path="/restrictions" element={<ErasureRestrictionsPage/>}/>
        </Route>
    </Routes></MemoryRouter>)
}

const items = intakeTypes.map((resourceType, i) => ({
    resourceType, requests: 9,
    ...i < 3 ? { active: 3, blocked: 2, cancelled: 0, completed: 8, needsReview: 1 }
        : { active: null, blocked: null, cancelled: null, completed: null, needsReview: null },
}))
const employee = { organization: 'Орг', employee: 'Иван', admins: 1, legal: 0, reviewers: 1, unassigned: 0 }
const access = { scope: 'TENANT', items: [employee], approvalsEnabled: true, reviewer: false, legal: false, hasNext: false }
const hold = { resource: 'CHAT', kind: 'CHAT_HOLD', updatedAt: '2026-01-01T10:00:00Z',
    restrictionId: '11111111-1111-4111-8111-111111111111', organization: 'Орг' }
const page = { scope: 'TENANT', items: [hold], hasNext: false }

it.each(['permissions', 'restrictions', 'lifecycle'])('guards %s before fetching', path => {
    mount('/' + path, 'NONE')
    expect(screen.getByRole('alert')).toBeVisible()
    expect(request).not.toHaveBeenCalled()
})

it('keeps tenant counts, links and approval rights separate', async () => {
    request.mockResolvedValue({ scope: 'TENANT', items })
    mount('/lifecycle?type=KNOWLEDGE_DOCUMENT')
    expect(await screen.findByText('Заявки в реестре · 9')).toHaveAttribute('href', '/admin/erasure/intake?resource=KNOWLEDGE_DOCUMENT')
    expect(screen.getByText('8').closest('a')).toHaveAttribute('href', '/admin/erasure/executions?resource=DOCUMENT&state=DONE')
    expect(screen.queryByText('Отменены')).toBeNull()
    expect(screen.queryByText('Согласования в своей организации')).toBeNull()
    for (const name of ['Модели', 'Отдельные сообщения', 'Организации', 'Пользователи']) {
        fireEvent.click(screen.getByRole('button', { name }))
        expect(screen.queryByText('Операции удаления')).toBeNull()
    }
    expect(request).toHaveBeenCalledTimes(1)
})
it('links the platform registry and only local approvals', async () => {
    request.mockResolvedValue({ scope: 'PLATFORM', items })
    mount('/lifecycle?type=__proto__', 'PLATFORM', true)
    expect(await screen.findByText('Заявки в реестре · 9')).toHaveAttribute('href', '/admin/erasure/registry?resource=CHAT')
    expect(screen.getByText('Согласования в своей организации')).toHaveAttribute('href', '/admin/erasure/requests?resource=CHAT')
    expect(screen.getByText('Политика хранения')).toHaveAttribute('href', '/admin/retention')
})
it.each([
    { scope: 'PLATFORM', items }, { scope: 'TENANT', items: items.slice(1) },
    { scope: 'TENANT', items: [items[1], ...items.slice(1)] },
    { scope: 'TENANT', items: [...items.slice(0, 4), { ...items[4], active: 1 }] },
])('fails closed on inconsistent summary %#', async data => {
    request.mockResolvedValue(data)
    mount('/lifecycle')
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByText('Операции удаления')).toBeNull()
})
it('filters restrictions and resets paging', async () => {
    request.mockResolvedValueOnce(page).mockResolvedValueOnce({ ...page, items: [] })
    mount('/restrictions?resource=CHAT&page=1', 'TENANT', true)
    expect(await screen.findByText(hold.restrictionId)).toBeVisible()
    expect(screen.getByText('Страница 2')).toBeVisible()
    fireEvent.change(screen.getByLabelText('Объект'), { target: { value: 'BASE' } })
    expect(request).toHaveBeenLastCalledWith('/api/admin/erasure/restrictions?resource=BASE&page=0', expect.anything())
    expect(await screen.findByText(/ограничений не найдено/)).toBeVisible()
    expect(screen.queryByText(hold.restrictionId)).toBeNull()
    expect(screen.getByText('Удержания в своей организации')).toBeDefined()
})
it.each([
    { ...page, hasNext: true }, { ...page, items: [hold, hold] },
    { ...page, items: [{ ...hold, resource: 'BASE' }] },
    { ...page, items: [{ ...hold, resource: 'DOCUMENT', kind: 'BLOCKED_OPERATION' }] },
])('rejects inconsistent restrictions %#', async data => {
    request.mockResolvedValue(data)
    mount('/restrictions?resource=CHAT')
    expect(await screen.findByRole('alert')).toBeVisible()
})
it('separates the current actor from assignments and applies an encoded search', async () => {
    request.mockResolvedValue(access)
    mount('/permissions')
    expect(await screen.findByText('Иван')).toBeVisible()
    expect(screen.getByText(/Вам доступен просмотр/)).toBeVisible()
    expect(screen.queryByLabelText('UUID сотрудника')).toBeNull()
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: ' a+b@test.ru ' } })
    fireEvent.click(screen.getByText('Найти'))
    expect(request).toHaveBeenLastCalledWith(expect.stringContaining('query=a%2Bb%40test.ru'), expect.anything())
    expect(await screen.findByText('Иван')).toBeVisible()
    fireEvent.change(screen.getByLabelText('Фильтр таблицы по полномочию'), { target: { value: 'REVIEW' } })
    expect(request).toHaveBeenLastCalledWith(expect.stringContaining('authority=REVIEW'), expect.anything())
    expect(await screen.findByText('Иван')).toBeVisible()
})
it('preserves the platform assignment form independently of table reloads', async () => {
    request.mockResolvedValue({ ...access, scope: 'PLATFORM', items: [] })
    mount('/permissions', 'PLATFORM')
    await screen.findByText('Совпадений нет.')
    fireEvent.click(screen.getByText('Управление назначениями и история изменений'))
    const org = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'
    const person = 'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb'
    fireEvent.change(screen.getByLabelText('UUID организации'), {target: {value: org}})
    fireEvent.change(screen.getByLabelText('UUID сотрудника'), {target: {value: person}})
    fireEvent.change(screen.getByLabelText('Право сотрудника'), {target: {value: 'LEGAL'}})
    fireEvent.change(screen.getByLabelText('Фильтр таблицы по полномочию'), {target: {value: 'REVIEW'}})
    for (const action of ['Найти', 'Сбросить', 'Обновить']) {
        await screen.findByText('Совпадений нет.')
        expect(screen.getByLabelText('UUID организации')).toHaveValue(org)
        expect(screen.getByLabelText('UUID сотрудника')).toHaveValue(person)
        expect(screen.getByLabelText('Право сотрудника')).toHaveValue('LEGAL')
        expect(screen.getByText('Проверить назначение')).toBeVisible()
        fireEvent.change(screen.getByRole('searchbox'), {target: {value: 'Demo'}})
        fireEvent.click(screen.getByText(action))
    }
    await screen.findByText('Совпадений нет.')
    expect(screen.getByLabelText('UUID сотрудника')).toHaveValue(person)
    expect(request).toHaveBeenCalledTimes(5)
})
it('shows only organization totals on the platform', async () => {
    request.mockResolvedValue({ ...access, scope: 'PLATFORM', items: [{ ...employee, employee: null, legal: 1 }] })
    mount('/permissions', 'PLATFORM')
    expect(await screen.findByText('Орг')).toBeVisible()
    expect(screen.queryByText('Сотрудник')).toBeNull()
})
it.each([
    { ...access, scope: 'PLATFORM' }, { ...access, approvalsEnabled: false, reviewer: true },
    { ...access, items: [{ ...employee, admins: 2 }] }, { ...access, items: [{ ...employee, unassigned: 1 }] },
])('rejects leaked names or impossible privilege data %#', async data => {
    request.mockResolvedValue(data)
    mount('/permissions', data.scope)
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByText('Иван')).toBeNull()
})

function openWorkflow(query: string, roles: string[], enabled = true) {
    const platform = roles.includes('SUPER_ADMIN')
    const capabilities = {platform, tenantRegistry:!platform,personalRequests:!platform,requestsEnabled:enabled}
    const currentUser = {enabled:true, roles, id:hold.restrictionId, organizationId:hold.restrictionId}
    request.mockResolvedValue({scope:platform?'PLATFORM':'TENANT',items})
    render(<MemoryRouter initialEntries={['/lifecycle?'+query]}><Routes>
        <Route element={<Outlet context={{capabilities,currentUser}}/>}>
            <Route path="/lifecycle" element={<ErasureLifecyclePage/>}/>
        </Route>
    </Routes></MemoryRouter>)
}

it.each([
    ['type=ORGANIZATION&view=request',['SUPER_ADMIN'],true],
    ['type=ORGANIZATION&view=request',['ADMIN'],false],
    ['type=EMPLOYEE&view=request',['ADMIN'],true],
    ['type=MODEL&view=request',['ADMIN'],true],
    ['type=USER_ACCOUNT&view=request',['SUPER_ADMIN'],true],
    ['type=ORGANIZATION&type=USER_ACCOUNT&view=request',['ADMIN'],true],
    ['type=EMPLOYEE&view=directory',['USER'],true],
    ['type=UNKNOWN&view=request',['ADMIN'],true],
] as const)('rejects unauthorized or ambiguous workflow %s',async (query,roles,enabled)=>{
    openWorkflow(query,[...roles],enabled)
    expect(await screen.findByRole('alert')).toHaveTextContent('Действие недоступно')
    expect(screen.queryByLabelText('Что вы хотите удалить')).toBeNull()
    expect(request).toHaveBeenCalledTimes(1)
})
