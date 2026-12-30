// frontend/src/features/chat/ui/ChatHistoryRow.tsx
/* frontend/src/features/chat/ui/ChatHistoryRow.tsx */
import {
    useEffect,
    useId,
    useRef,
    useState,
} from 'react'
import type {
    KeyboardEvent,
} from 'react'
import type {
    Chat,
} from '../api/chatApi'
import type {
    PendingTurn,
} from '../lib/chatPage.helpers'
import { isSafeToPrepareNewRequest } from '../lib/chatPage.helpers'
import {
    getPendingLabel,
    getPendingShortLabel,
} from '../lib/chatPageSupport'
import {historyTime} from '../lib/chatHistoryDisplay'
import ErasureRequestLink from '../../../shared/ui/ErasureRequestLink'
import './ChatHistoryRow.css'

type ChatHistoryRowProps = {
    chat: Chat
    active: boolean
    opening: boolean
    archiving: boolean
    pending?: PendingTurn
    now: number
    onOpen: (chatId: string) => void
    onRename: (chat: Chat) => void
    onArchive: (chat: Chat) => void
}

/**
 * An expanding, keyboard-operable action panel avoids clipped floating menus
 * inside the independently scrolling chat-history sidebar.
 */
export default function ChatHistoryRow({
    chat,
    active,
    opening,
    archiving,
    pending,
    now,
    onOpen,
    onRename,
    onArchive,
}: ChatHistoryRowProps) {
    const blocked = Boolean(pending && !isSafeToPrepareNewRequest(pending.status))
    const [actionsOpen, setActionsOpen] = useState(false)
    const rowRef = useRef<HTMLDivElement | null>(null)
    const toggleRef = useRef<HTMLButtonElement | null>(null)
    const actionsId = useId()

    useEffect(() => {
        if (!actionsOpen) {
            return
        }

        rowRef.current?.querySelector('.chat-history-actions')?.scrollIntoView?.({block: 'nearest'})

        function closeOnOutsideClick(event: PointerEvent) {
            if (event.target instanceof Node
                && !rowRef.current?.contains(event.target)) {
                setActionsOpen(false)
            }
        }

        document.addEventListener('pointerdown', closeOnOutsideClick)
        return () => {
            document.removeEventListener('pointerdown', closeOnOutsideClick)
        }
    }, [actionsOpen])

    function handleKeyDown(event: KeyboardEvent<HTMLDivElement>) {
        if (actionsOpen && event.key === 'Escape') {
            event.preventDefault()
            event.stopPropagation()
            setActionsOpen(false)
            toggleRef.current?.focus()
        }
    }

    return (
        <div
            ref={rowRef}
            className={active ? 'chat-list-row active' : 'chat-list-row'}
            onKeyDown={handleKeyDown}
        >
            <button
                type="button"
                className="chat-item"
                disabled={opening}
                onClick={() => onOpen(chat.id)}
                title={`Открыть чат «${chat.title}»`}
                aria-label={`Открыть чат «${chat.title}»`}
                aria-current={active ? 'true' : undefined}
            >
                <svg width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                     strokeWidth="1.6" strokeLinejoin="round" aria-hidden="true">
                    <path d="M3 17V5q0-2 2-2h10q2 0 2 2v8q0 2-2 2H6Z"/>
                </svg>
                <span className="chat-item__body">
                    <strong title={chat.title}>
                        {opening ? 'Открытие...' : chat.title}
                    </strong>
                    <small>{historyTime(chat.updatedAt)}</small>
                    {pending && (
                        <span
                            className="chat-item__pending"
                            aria-label={getPendingLabel(pending, now)}
                        >
                            {getPendingShortLabel(pending)}
                        </span>
                    )}
                </span>
            </button>

            <button
                ref={toggleRef}
                type="button"
                className="chat-history-menu-toggle"
                aria-label={`Действия с чатом «${chat.title}»`}
                title={`Действия с чатом «${chat.title}»`}
                aria-controls={actionsId}
                aria-expanded={actionsOpen}
                onClick={() => setActionsOpen((value) => !value)}
            >
                <span aria-hidden="true">⋯</span>
            </button>

            {actionsOpen && (
                <div
                    id={actionsId}
                    className="chat-history-actions"
                    role="group"
                    aria-label={`Действия с чатом «${chat.title}»`}
                >
                    <button
                        type="button"
                        onClick={() => {
                            setActionsOpen(false)
                            onRename(chat)
                        }}
                    >
                        <svg aria-hidden="true" width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                            <path d="M3 17l1-4L14 3l3 3L7 16zM12 5l3 3"/>
                        </svg>Переименовать
                    </button>
                    <button
                        type="button"
                        disabled={blocked || archiving}
                        title={blocked
                            ? 'Дождитесь завершения запроса'
                            : 'Архивировать, сохранив историю'}
                        onClick={() => {
                            setActionsOpen(false)
                            onArchive(chat)
                        }}
                    >
                        <svg aria-hidden="true" width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                            <path d="M2 3h16v4H2zM4 7v10h12V7M8 10h4"/>
                        </svg>Архивировать…
                    </button>
                    {!blocked && !archiving && !opening && <ErasureRequestLink target={{ type: 'CHAT', id: chat.id }} />}
                    {blocked && (
                        <small>Архивировать чат можно, когда определится результат запроса.</small>
                    )}
                </div>
            )}
        </div>
    )
}
