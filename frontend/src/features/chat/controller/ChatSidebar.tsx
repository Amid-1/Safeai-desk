// frontend/src/features/chat/controller/ChatSidebar.tsx
import {useContext, useId, useRef, useState} from 'react'
import type {SubmitEvent} from 'react'
import {Link} from 'react-router-dom'
import {ErasureEntryContext} from '../../../shared/ui/erasureEntryContext'
import Modal from '../../../shared/ui/Modal'

import ChatHistoryRow from '../ui/ChatHistoryRow'

import {groupHistory} from '../lib/chatHistoryDisplay'
import type {ChatPageController} from './useChatPageController'

type ChatSidebarProps = {
    controller: Pick<ChatPageController,
        | 'chats'
        | 'chatCreating'
        | 'chatsLoading'
        | 'pendingTurns'
        | 'activeChat'
        | 'openingChatId'
        | 'archivingChatId'
        | 'chatHasNext'
        | 'moreChatsLoading'
        | 'clock'
        | 'handleCreateChat'
        | 'setSelectedTrustItem'
        | 'setChatToRename'
        | 'setChatToArchive'
        | 'openChat'
        | 'loadMoreChats'
        | 'setReloadToken'
    >
}

export default function ChatSidebar({controller}: ChatSidebarProps) {
    const {
        chats,
        chatCreating,
        chatsLoading,
        pendingTurns,
        activeChat,
        openingChatId,
        archivingChatId,
        chatHasNext,
        moreChatsLoading,
        clock,
        handleCreateChat,
        setChatToRename,
        setChatToArchive,
        openChat,
        loadMoreChats,
    } = controller

    const canRequest = useContext(ErasureEntryContext)
    const [creating, setCreating] = useState(false)
    const [query, setQuery] = useState('')
    const groups = groupHistory(chats, query, clock)
    const [title, setTitle] = useState('')
    const [error, setError] = useState('')
    const titleId = useId()
    const hintId = useId()
    const titleRef = useRef<HTMLInputElement>(null)
    async function submit(event: SubmitEvent<HTMLFormElement>) {
        event.preventDefault()
        const normalized = title.replace(/\s+/g, ' ').trim()
        if (Array.from(normalized).length > 255) {
            setError('Название не должно превышать 255 символов.')
            return
        }

        setError('')
        const createError = await handleCreateChat(normalized || undefined)
        if (createError) {
            setError(createError)
            return
        }
        setCreating(false)
    }

    return (
        <aside id="chat-directory" className="card sidebar chat-sidebar">
            <button
                type="button"
                onClick={() => {
                    setTitle('')
                    setError('')
                    setCreating(true)
                }}
                disabled={chatCreating}
            >
                {chatCreating
                    ? 'Создание...'
                    : 'Новый чат'}
            </button>

            {creating && (
                <Modal
                    title="Создать чат"
                    size="sm"
                    onClose={() => setCreating(false)}
                    closeDisabled={chatCreating}
                    initialFocusRef={titleRef}
                >
                    <form className="form" onSubmit={(event) => void submit(event)}>
                        <label htmlFor={titleId}>Название чата</label>
                        <input
                            id={titleId}
                            ref={titleRef}
                            aria-describedby={hintId}
                            aria-invalid={Boolean(error)}
                            autoComplete="off"
                            maxLength={510}
                            value={title}
                            disabled={chatCreating}
                            onChange={(event) => {
                                setTitle(event.target.value)
                                setError('')
                            }}
                        />
                        <p id={hintId} className="muted">
                            Если оставить поле пустым, название появится после принятия первого сообщения.
                        </p>
                        {error && <p role="alert">{error}</p>}
                        <button type="submit" disabled={chatCreating}>
                            {chatCreating ? 'Создание…' : 'Создать'}
                        </button>
                    </form>
                </Modal>
            )}

            <input type="search" className="chat-history-search" aria-label="Поиск по истории чатов"
                placeholder="Поиск по чатам" value={query} onChange={event => setQuery(event.target.value)} />
            <div className="chat-list">
                {chatsLoading && <p className="muted" role="status">Загрузка чатов…</p>}
                {!chatsLoading && chats.length === 0 && <p>Чатов пока нет.</p>}
                {!chatsLoading && chats.length > 0 && groups.length === 0 &&
                    <p role="status">В загруженных чатах ничего не найдено.</p>}
                {groups.map(group => <section key={group.label} className="chat-history-group" aria-label={group.label}>
                    <h3>{group.label}</h3>
                    {group.items.map(chat => (
                        <ChatHistoryRow key={chat.id} chat={chat} active={activeChat?.id === chat.id}
                            pending={pendingTurns[chat.id]} now={clock} opening={openingChatId === chat.id}
                            archiving={archivingChatId === chat.id} onOpen={id => void openChat(id)}
                            onRename={setChatToRename} onArchive={setChatToArchive} />
                    ))}
                </section>)}
                {query.trim() && chatHasNext && <p className="muted chat-search-note">
                    Поиск по загруженным чатам. Загрузите ещё, чтобы расширить поиск.
                </p>}
                {chatHasNext && (
                    <button
                        type="button"
                        className="secondary-button"
                        disabled={moreChatsLoading}
                        onClick={() =>
                            void loadMoreChats()
                        }
                    >
                        {moreChatsLoading
                            ? 'Загрузка...'
                            : 'Показать ещё чаты'}
                    </button>
                )}
            </div>
            <Link className="chat-sidebar__requests" to="/chat/archive">
                <svg aria-hidden="true" width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                    <path d="M2 3h16v4H2zM4 7v10h12V7M8 10h4"/>
                </svg>Архив чатов</Link>
            {canRequest && <Link className="chat-sidebar__requests" to="/my/erasure-requests">
                <svg aria-hidden="true" width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                    <path d="M4 2h8l4 4v12H4zM11 2v5h5M7 10h6M7 14h4"/>
                </svg>Мои заявки на удаление</Link>}
        </aside>
    )
}
