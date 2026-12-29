// Production React bundle in Chromium. Synthetic HTTP, no real identity or deletion.
const {test, expect} = require('@playwright/test')
const {URL} = require('node:url')

test('a chat owner can submit, reopen and withdraw a single-message request', async ({page}) => {
    const chatId = '33333333-3333-4333-8333-333333333333'
    const messageId = '22222222-2222-4222-8222-222222222222'
    const requestId = '77777777-7777-4777-8777-777777777777'
    const messagePath = `/api/chats/${chatId}/messages/${messageId}/erasure`
    const date = '2026-11-18T10:00:00Z'
    const chat = {id: chatId, title: 'Проверка', createdAt: date, updatedAt: date}
    const message = {id: messageId, role: 'USER', status: 'COMPLETED', content: 'Текст обращения', createdAt: date}
    const paged = content => ({
        content, page: 0, size: 50, totalElements: content.length, totalPages: content.length ? 1 : 0,
        first: true, last: true, hasNext: false, hasPrevious: false,
    })
    let view = {
        chatId, messageId, requestId: null, scope: 'MESSAGE_CONTENT', state: 'NONE', revision: 'a'.repeat(64),
        submissionAvailable: true, executionAvailable: false, completionProven: false,
    }
    const reads = new Map([
        ['/api/auth/me', {id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', organizationId: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb',
            roles: ['USER'], enabled: true, email: 'owner@example.test', fullName: 'Владелец чата'}],
        ['/api/chats/capabilities', {maxMessageChars: 16000, maxChatPageSize: 100, maxMessagePageSize: 100, detailsMessageLimit: 50}],
        ['/api/chats', paged([chat])],
        [`/api/chats/${chatId}`, {...chat, messages: [message]}],
        [`/api/chats/${chatId}/messages`, paged([message])],
        ['/api/knowledge-bases', paged([])],
        ['/api/chats/message-erasure/capability', {requestsEnabled: true, executionAvailable: false}],
    ])
    const writes = []
    await page.route('**/api/**', async route => {
        const request = route.request()
        const path = new URL(request.url()).pathname
        if (request.method() === 'GET') {
            if (path === '/api/auth/csrf') return route.fulfill({
                status: 204, headers: {'set-cookie': 'XSRF-TOKEN=fixture; Path=/; SameSite=Lax'},
            })
            if (path === messagePath) return route.fulfill({json: view})
            if (reads.has(path)) return route.fulfill({json: reads.get(path)})
            return route.fulfill({status: 404, json: {message: 'Not found'}})
        }
        const headers = request.headers()
        const withdrawing = view.state === 'SUBMITTED'
        expect(request.method()).toBe('POST')
        expect(path).toBe(messagePath + (withdrawing ? '/withdraw' : ''))
        expect(request.postData()).toBeNull()
        expect(headers['if-match']).toBe(`"${view.revision}"`)
        expect(headers['x-xsrf-token']).toBe('fixture')
        expect(headers['idempotency-key']).toMatch(/^[a-f0-9-]{36}$/)
        writes.push(headers['idempotency-key'])
        view = {...view, requestId, submissionAvailable: false, state: withdrawing ? 'WITHDRAWN' : 'SUBMITTED',
            revision: (withdrawing ? 'c' : 'b').repeat(64)}
        return route.fulfill({json: view})
    })

    await page.setViewportSize({width: 360, height: 740})
    await page.goto('/chat')
    const entry = page.getByRole('button', {name: 'Заявка на удаление сообщения'})
    const dialog = page.getByRole('dialog', {name: 'Удаление вашего сообщения'})
    await entry.click()
    const submit = dialog.getByRole('button', {name: 'Подать заявку'})
    await expect(submit).toBeDisabled()
    await expect(dialog).toContainText('Удаление пока отключено')
    await expect(dialog).toContainText(message.content)
    expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true)
    expect(writes).toHaveLength(0)
    await dialog.getByRole('checkbox').check()
    await submit.click()
    await expect(dialog).toContainText('Заявка зарегистрирована')
    await page.reload()
    await entry.click()
    await expect(dialog).toContainText(requestId)
    await dialog.getByRole('checkbox').check()
    await dialog.getByRole('button', {name: 'Отозвать заявку'}).click()
    await expect(dialog).toContainText('Заявка отозвана')
    await page.keyboard.press('Escape')
    await expect(dialog).toHaveCount(0)
    await expect(page.getByText(message.content, {exact: true})).toBeVisible()
    expect(writes).toHaveLength(2)
    expect(writes[1]).not.toBe(writes[0])
})
