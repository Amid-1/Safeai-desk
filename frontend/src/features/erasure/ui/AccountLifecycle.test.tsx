// SafeAI-Desk/frontend/src/features/erasure/ui/AccountLifecycle.test.tsx
import {fireEvent,render,screen} from '@testing-library/react'
import {beforeEach, expect,it,vi} from 'vitest'
import {apiRequest} from '../../../shared/api/http'
import AccountLifecycle from './AccountLifecycle'
vi.mock('../../../shared/api/http',()=>({apiRequest:vi.fn()}))
const id = '00000000-0000-4000-8000-000000000001'
const plan = {id,ownerName:"Автор",nextName:"Администратор",reviewName:"Ревьюер",canApprove:true,subject:id,request:id,reviewer:id,successor:id,owned:3,messages:7,
    digest:'f'.repeat(64),consents:1,status:'PENDING'}
beforeEach(()=>vi.resetAllMocks())
async function open(value:unknown) {
    vi.mocked(apiRequest).mockResolvedValueOnce({requests:[],admins:[],plans:[{id,label:"Передача"}]}).mockResolvedValueOnce(value)
    render(<AccountLifecycle/>)
    fireEvent.change(await screen.findByLabelText('Доступные планы'),{target:{value:id}})
    fireEvent.click(screen.getByText('Проверить план'))
}
it('shows plan without automatically accepting',async()=>{
    await open(plan)
    await screen.findByText(/Согласований 1 из 2/)
    expect(apiRequest).toHaveBeenCalledTimes(2)
})
it('prevents approval after logout',async()=>{
    await open({...plan,status:'LOGOUT_CONFIRMED'})
    await screen.findByText(/подтвердил закрытие доступа/)
    expect(screen.queryByText(/через MFA/)).toBeNull()
})
it.each([{digest:'x'},{status:'DELETED'},{owned:-1},{id:'invalid'}])('rejects invalid response %o',async change=>{
    await open({...plan,...change})
    await screen.findByRole('alert')
    expect(screen.queryByText(/через MFA/)).toBeNull()
})

it('hides approval for a read-only participant',async()=>{
    await open({...plan,canApprove:false})
    await screen.findByText(/Согласований 1 из 2/)
    expect(screen.queryByText(/через MFA/)).toBeNull()
})

it('rejects a valid response for a different plan before displaying identities or MFA',async()=>{
    await open({...plan,id:'00000000-0000-4000-8000-000000000002'})
    await screen.findByRole('alert')
    expect(screen.queryByText(/Сотрудник —/)).toBeNull()
    expect(screen.queryByText(/через MFA/)).toBeNull()
    expect(apiRequest).toHaveBeenCalledTimes(2)
})
