// frontend/e2e/tests/navigation-r6.drill.cjs
const {test,expect}=require('@playwright/test')
const {URL}=require('node:url')
const root='/admin/erasure/lifecycle'
const actor='aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const org='bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const items=['CHAT','KNOWLEDGE_DOCUMENT','KNOWLEDGE_BASE','USER_ACCOUNT','ORGANIZATION']
    .map((resourceType,index)=>({resourceType, requests:0,
        ...Object.fromEntries(['active','blocked','completed','cancelled','needsReview'].map(key=>[key,index<3?0:null]))}))
test.beforeEach(async({page})=>{
    await page.route('/api/**',async route=>{
        const path=new URL(route.request().url()).pathname
        const send=json=>route.fulfill({json})
        switch(path){
            case '/api/auth/csrf':return route.fulfill({status:204,headers:{'set-cookie':'XSRF-TOKEN=r6; Path=/; SameSite=Lax'}})
            case '/api/auth/me':return send({id:actor,organizationId:org,email:'admin@example.test',fullName:'Admin',roles:['ADMIN'],enabled:true})
            case '/api/erasure/requests/capabilities':return send({platform:false,tenantRegistry:true,personalRequests:true,reviewQueue:false,requestsEnabled:true,approvalsEnabled:false})
            case '/api/erasure/requests/notifications':return send({canRequest:true,registryCount:0,reviewCount:null,personal:[],review:[]})
            case '/api/admin/erasure/lifecycle':return send({scope:'TENANT',items})
            case '/api/erasure/requests':return send({items:[]})
            default:return route.fulfill({status:404,json:{}})
        }
    })
})
for (const width of [390,1440]) test('Organization keeps target and sidebar at '+width,async({page})=>{
    await page.setViewportSize({width,height:900})
    await page.goto(root+'?type=ORGANIZATION')
    await page.getByText('Заявка на закрытие организации',{exact:true}).click({timeout:8000})
    const type=page.locator('#erasure-resource-type')
    await expect(type).toHaveValue('ORGANIZATION')
    await expect(type).toBeDisabled()
    await expect(page.locator('.data-management-nav')).toBeAttached()
    await expect(page.locator('.lc-work')).not.toContainText('Моя учётная запись')
    expect(await page.locator('html').evaluate(el=>el.scrollWidth)).toBeLessThanOrEqual(width+1)
    await page.reload()
    await expect(type).toHaveValue('ORGANIZATION')
    await page.getByText('← Назад к выбору данных').click()
    await expect(page.getByRole('button',{name:'Организации'})).toHaveAttribute('aria-pressed','true')
})
test('Personal account, employees and models stay separate',async({page})=>{
    await page.goto(root+'?type=USER_ACCOUNT')
    await page.getByText('Заявка на удаление моей учётной записи',{exact:true}).click({timeout:8000})
    await expect(page.locator('#erasure-resource-type')).toHaveValue('USER_ACCOUNT')
    await page.goBack()
    await page.getByRole('button',{name:'Пользователи'}).click()
    await expect(page.getByText('Выбрать сотрудника')).toHaveAttribute('href',/type=EMPLOYEE&view=directory/)
    await expect(page.getByText('Заявка на удаление моей учётной записи')).toHaveCount(0)
    await page.getByText('Выбрать сотрудника').click()
    await expect(page.locator('.lc-work h1')).toContainText('Пользователи',{timeout:5000})
    await page.locator('.lc-back').click()
    await expect(page.getByRole('button',{name:'Пользователи'})).toHaveAttribute('aria-pressed','true')
    await page.getByRole('button',{name:'Модели'}).click()
    await expect(page.getByText('Открыть каталог моделей')).toHaveAttribute('href',/section=catalog/)
    await expect(page.getByText(/Архивация и удаление моделей/)).toBeVisible()
    await page.getByText('Открыть каталог моделей').click()
    await expect(page).toHaveURL(/type=MODEL&view=directory&section=catalog/)
    // The catalog endpoint is unavailable in this fixture. Return must still work.
    await expect(page.locator('.lc-work .models-page [role="alert"]')).toBeVisible()
    await page.locator('.lc-back').click()
    await expect(page.getByRole('button',{name:'Модели'})).toHaveAttribute('aria-pressed','true')
})
for (const kind of ['CHAT','KNOWLEDGE_DOCUMENT','KNOWLEDGE_BASE']) test('Fixed target '+kind,async({page})=>{
    await page.goto(root+'?type='+kind)
    await page.getByText('Создать заявку',{exact:true}).click({timeout:5000})
    await expect(page.locator('#erasure-resource-type')).toHaveValue(kind)
    await page.goBack()
    await page.getByText('Заявки в реестре · 0').click({timeout:5000})
    await expect(page.locator('.workspace-return').first()).toHaveAttribute('href',root+'?type='+kind)
})
test('Filter changes retain the original category',async({page})=>{
    await page.goto(root+'?type=CHAT')
    await page.getByText('Ограничения',{exact:true}).click({timeout:5000})
    await page.locator('.lc-tools select').selectOption('DOCUMENT',{timeout:5000})
    await expect(page).toHaveURL(/restrictions\?resource=DOCUMENT/)
    await page.locator('.workspace-return').click({timeout:5000})
    await expect(page.getByRole('button',{name:'Чаты',exact:true})).toHaveAttribute('aria-pressed','true')
})
for(const enabled of [false,true]) test('Message capability '+enabled,async({page})=>{
    const stamp='2026-01-02T10:00:00Z'
    const slice={page:0,first:true,last:true,hasNext:false,hasPrevious:false}
    await page.route('/api/chats/message-erasure/capability',route=>route.fulfill({
        json:{requestsEnabled:enabled,executionAvailable:false}
    }))
    await page.route('/api/chats?*',route=>route.fulfill({
        json:{...slice,size:50,content:[{id:actor,title:'Диалог',createdAt:stamp,updatedAt:stamp}]}
    }))
    await page.route('/api/chats/*/messages?*',route=>route.fulfill({json:{...slice,size:25,content:[]}}))
    await page.goto(root+'?type=MESSAGE')
    await page.getByText('Выбрать сообщение в чате').click({timeout:5000})
    if(enabled){
        await page.getByLabel('Активный чат').selectOption(actor,{timeout:5000})
        await expect(page.getByText('На этой странице нет сообщений, доступных для заявки.')).toBeVisible()
    }else{
        await expect(page.getByText('Приём заявок на отдельные сообщения отключён.')).toBeVisible()
        await expect(page.getByLabel('Активный чат')).toHaveCount(0)
    }
    await expect(page.locator('#erasure-resource-type')).toHaveCount(0)
})
