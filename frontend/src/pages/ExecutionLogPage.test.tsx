// frontend/src/pages/ExecutionLogPage.test.tsx
import { render, screen, fireEvent } from '@testing-library/react'
import { MemoryRouter, Outlet, Route, Routes } from 'react-router-dom'
import { beforeEach, expect, it, vi } from 'vitest'
import { apiRequest } from '../shared/api/http'
import ExecutionLogPage from './ExecutionLogPage'

vi.mock('../shared/api/http', () => ({apiRequest: vi.fn()}))
beforeEach(() => {vi.resetAllMocks()})
function mount(platform: boolean, tenantRegistry: boolean) {
    const capabilities = {platform, tenantRegistry}
    render(<MemoryRouter><Routes><Route element={<Outlet context={{capabilities}}/>}>
        <Route index element={<ExecutionLogPage/>}/>
    </Route></Routes></MemoryRouter>)
}
const row = { operationId:'11111111-1111-4111-8111-111111111111', organization:'Demo Company',
    state:'BLOCKED_BY_RETENTION', resource:'CHAT', attempts:2, updatedAt:'2026-01-01T10:00:00Z' }
it('denies access before querying', () => {
    mount(false,false)
    expect(screen.getByRole('alert')).toBeVisible()
    expect(apiRequest).not.toHaveBeenCalled()
})
it('rejects a platform response for an organization', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'PLATFORM', items:[row],hasNext:false})
    mount(false,true)
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByText('Demo Company')).toBeNull()
})
it('shows platform blockers and filters server results', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'PLATFORM', items:[row],hasNext:false})
    mount(true,false)
    expect(await screen.findByText('Demo Company')).toBeVisible()
    fireEvent.change(screen.getByLabelText('Состояние'),{target:{value:'BLOCKED_BY_RETENTION'}})
    expect(apiRequest).toHaveBeenLastCalledWith(expect.stringContaining('state=BLOCKED_BY_RETENTION'),expect.anything())
    expect(await screen.findByText('Demo Company')).toBeVisible()
    expect(screen.getByRole('link', {name:'Политика хранения'})).toHaveAttribute('href','/admin/retention')
})
it('rejects a completion without a completion time', async () => {
    vi.mocked(apiRequest).mockResolvedValue({scope:'TENANT', items:[{...row,state:'ERASED'}],hasNext:false})
    mount(false,true)
    expect(await screen.findByRole('alert')).toBeVisible()
})
