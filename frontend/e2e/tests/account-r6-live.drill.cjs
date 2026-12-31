// SafeAI-Desk/frontend/e2e/tests/account-r6-live.drill.cjs
// Только чтение в уже авторизованном браузере. Без перехвата запросов.
const {test,expect}=require('@playwright/test')
test('R6 • доступ участника к живому плану',async({page})=>{
    const response=page.waitForResponse(r=>r.url().endsWith('/api/erasure/requests/account/options'))
    await page.goto('/my/erasure-requests')
    expect((await response).status()).toBe(200)
    const plans=page.getByLabel('Доступные планы')
    await plans.selectOption({index:1})
    await page.getByText('Проверить план',{exact:true}).click()
    await expect(page.getByText(/Согласований [012] из 2/)).toBeVisible()
    await expect(page.getByText(/Сотрудник —/)).toBeVisible()
    await expect(page.getByLabel('План (UUID)')).toHaveCount(0)
})
