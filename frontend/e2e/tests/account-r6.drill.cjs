// SafeAI-Desk/frontend/e2e/tests/account-r6.drill.cjs
// Реальный интерфейс. Транспорт API и провайдер OIDC заменены локальными ответами.
const {test, expect} = require('@playwright/test')
const {URL} = require('node:url')
const actor='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const subject='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const reviewer='cccccccc-cccc-4ccc-8ccc-cccccccccccc'
const plan='dddddddd-dddd-4ddd-8ddd-dddddddddddd'
const api='/api/erasure/requests/account'
for (const mode of ['success','wrong-state','denied']) {
    test('R6 '+mode,async ({page,context})=>{
        let approvals=0
        await context.route('https://id.invalid/**',async route=>{
            const url=new URL(route.request().url())
            if(url.pathname.endsWith('/auth')) {
                const state=mode==='wrong-state'?'wrong':url.searchParams.get('state')
                expect(url.searchParams.get('code_challenge_method')).toBe('S256')
                await route.fulfill({status:302,headers:{location:url.searchParams.get('redirect_uri')+'?code=fixture&state='+state}})
            } else await route.fulfill({json:{id_token:'local-fixture'},headers:{'Access-Control-Allow-Origin':'*'}})
        })
        await page.route('/api/**',async route=>{
            const path=new URL(route.request().url()).pathname
            const reply=json=>route.fulfill({json})
            switch(path) {
                case '/api/auth/csrf':return route.fulfill({status:204,headers:{'set-cookie':'XSRF-TOKEN=r6; Path=/; SameSite=Lax'}})
                case '/api/auth/me':return reply({id:actor,organizationId:subject,email:'r6@example.test',fullName:'R6 Test',roles:['ADMIN'],enabled:true})
                case '/api/erasure/requests/capabilities':return reply({platform:false,tenantRegistry:true,personalRequests:true,reviewQueue:false,requestsEnabled:true,approvalsEnabled:true})
                case '/api/erasure/requests/notifications':return reply({canRequest:true,registryCount:0,reviewCount:null,personal:[],review:[]})
                case '/api/erasure/requests':return reply({items:[]})
                case api+'-impact':return reply({executionAvailable:false,lastAdmin:false,ownedBases:1,chats:1})
                case api+'/options':return reply({requests:[],admins:[],plans:[{id:plan,label:'Передача'}]})
                case api+'/'+plan:
                    if(mode==='denied')return route.fulfill({status:403,json:{message:'Access denied'}})
                    return reply({id:plan,ownerName:"Автор",nextName:"Админ",reviewName:"Согласующий",canApprove:approvals===0,subject,successor:actor,reviewer,request:plan,owned:1,messages:2,consents:approvals,digest:'c'.repeat(64),status:'PENDING'})
                case api+'/'+plan+'/challenge':return reply({issuer:'https://id.invalid/realms/r6',client:'browser',nonce:'test'})
                case api+'/'+plan+'/approve':
                    expect(route.request().postDataJSON()).toEqual({digest:'c'.repeat(64),token:'local-fixture'})
                    approvals++
                    return reply({accepted:true})
                default:return route.fulfill({status:404,json:{}})
            }
        })
        await page.goto('/my/erasure-requests')
        await page.getByLabel('Доступные планы').selectOption(plan)
        await page.getByText('Проверить план',{exact:true}).click()
        if(mode!=='denied')await page.getByRole('button',{name:/через MFA/}).click()
        if(mode==='success')await expect(page.getByText(/Согласований 1 из 2/)).toBeVisible()
        else await expect(page.getByText(/Операция не подтверждена/)).toBeVisible()
        expect(approvals).toBe(mode==='success'?1:0)
    })
}
