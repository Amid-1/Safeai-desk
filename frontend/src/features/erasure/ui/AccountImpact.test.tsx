// SafeAI-Desk/frontend/src/features/erasure/ui/AccountImpact.test.tsx
import {render, screen} from '@testing-library/react'
import {it, vi} from 'vitest'
import {apiRequest} from '../../../shared/api/http'
import {AccountImpact} from './AccountImpact'

vi.mock('../../../shared/api/http', () => ({apiRequest: vi.fn()}))

it('warns the last admin about succession', async () => {
    vi.mocked(apiRequest).mockResolvedValueOnce({lastAdmin:true, ownedBases:2, chats:3, executionAvailable:false})
    render(<AccountImpact/>)
    await screen.findByText(/единственный активный администратор/)
})

it('rejects unexpected execution permission', async () => {
    vi.mocked(apiRequest).mockResolvedValueOnce({lastAdmin:false, ownedBases:0, chats:0, executionAvailable:true})
    render(<AccountImpact/>)
    await screen.findByText(/Зависимости проверить не удалось/)
})
