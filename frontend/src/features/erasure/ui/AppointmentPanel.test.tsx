// frontend/src/features/erasure/ui/AppointmentPanel.test.tsx
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { apiRequest } from '../../../shared/api/http'
import AppointmentPanel from './AppointmentPanel'
import { localEvents } from '../api/lifecycle'

vi.mock('../../../shared/api/http', () => ({ apiRequest: vi.fn() }))
const id = '11111111-1111-4111-8111-111111111111'
const person = '22222222-2222-4222-8222-222222222222'
const result = { active: false, version: 3, employee: 'Анна', company: 'Компания', events: [] }

it('checks recipient, requires confirmation and invalidates preview on changes', async () => {
    const changed = vi.fn()
    vi.mocked(apiRequest).mockResolvedValueOnce(result).mockResolvedValueOnce({...result, active:true, version:4})
    render(<AppointmentPanel changed={changed}/>)
    fireEvent.click(screen.getByText('Управление назначениями и история изменений'))
    fireEvent.change(screen.getByLabelText('UUID организации'), {target:{value:id}})
    fireEvent.change(screen.getByLabelText('UUID сотрудника'), {target:{value:person}})
    fireEvent.click(screen.getByText('Проверить назначение'))
    fireEvent.click(await screen.findByText('Выдать полномочие'))
    expect(apiRequest).toHaveBeenCalledTimes(1)
    fireEvent.click(screen.getByText('Отмена'))
    fireEvent.click(screen.getByText('Выдать полномочие'))
    fireEvent.click(within(screen.getByRole('dialog')).getByText('Выдать полномочие'))
    await waitFor(() => expect(changed).toHaveBeenCalledOnce())
    expect(apiRequest).toHaveBeenLastCalledWith('/api/admin/erasure/permissions/appointment',
        {method:'POST', json:{organization:id,recipient:person,kind:'REVIEW',operation:'GRANT',version:3}})
    fireEvent.change(screen.getByLabelText('Право сотрудника'), {target:{value:'LEGAL'}})
    expect(screen.queryByText('Отозвать полномочие')).toBeNull()
})

it('rejects events outside the requested scope or category', async () => {
    const response = { scope:'PLATFORM', items:[{operation:id, company:'Company', result:'LOCAL_ACCESS_DISABLED',
        at:'2026-01-01T10:00:00Z'}], hasNext:false }
    vi.mocked(apiRequest).mockResolvedValue(response)
    const signal = new AbortController().signal
    await expect(localEvents('TENANT', 'kind=USER_ACCOUNT', signal)).rejects.toThrow()
    await expect(localEvents('PLATFORM', 'kind=MESSAGE', signal)).rejects.toThrow()
    await expect(localEvents('PLATFORM', 'kind=USER_ACCOUNT', signal)).resolves.toMatchObject({hasNext:false})
})
