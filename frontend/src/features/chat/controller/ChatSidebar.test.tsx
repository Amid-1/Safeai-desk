// frontend/src/features/chat/controller/ChatSidebar.test.tsx
import {fireEvent, render, screen} from '@testing-library/react'
import {describe, expect, it, vi} from 'vitest'
import {chat} from '../../../test/fixtures/chatApiFixtures'
import ChatSidebar from './ChatSidebar'
import type {ComponentProps} from 'react'
import {MemoryRouter} from 'react-router-dom'
import {ErasureEntryContext} from '../../../shared/ui/erasureEntryContext'


const item = chat({title: 'Рабочий чат'})
const other = chat({id: '44444444-4444-4444-8444-444444444444', title: 'Отчёт за год'})

function mount(overrides: Partial<ComponentProps<typeof ChatSidebar>['controller']> = {}, canRequest = false) {
    const setChatToArchive = vi.fn()
    const openChat = vi.fn()
    const loadMoreChats = vi.fn()
    render(<MemoryRouter><ErasureEntryContext.Provider value={canRequest}><ChatSidebar controller={{
        chats: [item, other], chatCreating: false, chatsLoading: false, pendingTurns: {},
        activeChat: {...item, messages: []}, openingChatId: null, archivingChatId: null,
        chatHasNext: false, moreChatsLoading: false, clock: Date.now(),
        handleCreateChat: vi.fn(async () => null), setSelectedTrustItem: vi.fn(),
        setChatToRename: vi.fn(), setChatToArchive, openChat,
        loadMoreChats, setReloadToken: vi.fn(), ...overrides,
    }}/></ErasureEntryContext.Provider></MemoryRouter>)
    return {setChatToArchive, openChat, loadMoreChats}
}

describe('История чатов', () => {
    it.each([false, true])('shows request navigation only with server capability: %s', canRequest => {
        mount({}, canRequest)
        if (canRequest) expect(screen.getByRole('link', {name: 'Мои заявки на удаление'})).toHaveAttribute('href', '/my/erasure-requests')
        else expect(screen.queryByRole('link', {name: 'Мои заявки на удаление'})).not.toBeInTheDocument()
    })

    it('never offers privileged erasure or implicitly archives an active chat', () => {
        const {setChatToArchive, openChat} = mount()
        fireEvent.click(screen.getByRole('button', {name: 'Действия с чатом «Рабочий чат»'}))
        expect(screen.queryByRole('button', {name: /Удалить содержимое/})).not.toBeInTheDocument()
        expect(screen.getByRole('link', {name: 'Архив чатов'})).toHaveAttribute('href', '/chat/archive')
        expect(setChatToArchive).not.toHaveBeenCalled()
        expect(openChat).not.toHaveBeenCalled()
    })
    it('filters only loaded titles, ignores case and preserves active selection', () => {
        const {openChat, setChatToArchive} = mount()
        const input = screen.getByRole('searchbox', {name: 'Поиск по истории чатов'})
        fireEvent.change(input, {target: {value: '  ОТЧЁТ '}})
        expect(screen.queryByRole('button', {name: 'Открыть чат «Рабочий чат»'})).not.toBeInTheDocument()
        expect(screen.getByRole('button', {name: 'Открыть чат «Отчёт за год»'})).toBeInTheDocument()
        fireEvent.change(input, {target: {value: ''}})
        expect(screen.getByRole('button', {name: 'Открыть чат «Рабочий чат»'})).toHaveAttribute('aria-current','true')
        expect(openChat).not.toHaveBeenCalled()
        expect(setChatToArchive).not.toHaveBeenCalled()
    })
    it('keeps pagination available for unmatched search', () => {
        const {loadMoreChats} = mount({chatHasNext: true})
        fireEvent.change(screen.getByRole('searchbox'), {target: {value: 'missing'}})
        expect(screen.getByText('В загруженных чатах ничего не найдено.')).toBeInTheDocument()
        fireEvent.click(screen.getByRole('button', {name: 'Показать ещё чаты'}))
        expect(loadMoreChats).toHaveBeenCalledOnce()
    })
})
