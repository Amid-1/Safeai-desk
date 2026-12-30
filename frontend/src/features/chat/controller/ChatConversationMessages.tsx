// frontend/src/features/chat/controller/ChatConversationMessages.tsx
import { useEffect, useState } from 'react'
import { useAuth } from '../../auth/state/useAuth'
import { messageRequestsEnabled } from '../api/messageErasure'
import MessageErasure from './MessageErasure'
import type { ChatPageController } from './useChatPageController'
import { MessageView } from '../ui/ChatMessageViews'
import ChatConversationNotifications from './ChatConversationNotifications'

type Props = { controller: ChatPageController }

// One opt-in probe for this view, never a request per bubble.
function useRequestOwner() {
    const { currentUser, authStatus } = useAuth()
    const owner = authStatus === 'authenticated' && currentUser?.enabled
        && !currentUser.roles.includes('SUPER_ADMIN')
        && currentUser.roles.some(role => role === 'USER' || role === 'ADMIN')
        ? `${currentUser.organizationId}:${currentUser.id}` : null
    const [enabledFor, setEnabledFor] = useState<string | null>(null)
    useEffect(() => {
        setEnabledFor(null)
        if (!owner) return
        const abort = new AbortController()
        // An immediately discarded mount (including StrictMode) must not send a duplicate probe.
        queueMicrotask(() => {
            if (abort.signal.aborted) return
            void messageRequestsEnabled(abort.signal).then(enabled => {
                if (enabled && !abort.signal.aborted) setEnabledFor(owner)
            }).catch(() => { /* An unknown capability keeps the action hidden. */ })
        })
        return () => abort.abort()
    }, [owner])
    return owner === enabledFor ? owner : null
}

export default function ChatConversationMessages({ controller }: Props) {
    const owner = useRequestOwner()
    const chatId = controller.activeChat?.id
    const {
        historyHasNext,
        historyLoading,
        loadEarlierHistory,
        messagesContainerRef,
        activeChatBusy,
        displayMessages,
        answerPassports,
        messagesEndRef,
    } = controller

    return (
        <>
            {historyHasNext && (
                <button
                    type="button"
                    className="secondary-button"
                    disabled={historyLoading}
                    onClick={() => void loadEarlierHistory()}
                >
                    {historyLoading ? 'Загрузка истории...' : 'Загрузить более ранние сообщения'}
                </button>
            )}
            <div
                ref={messagesContainerRef}
                className="messages"
                aria-busy={activeChatBusy}
            >
                {displayMessages.length === 0 && !activeChatBusy && (
                    <p>Напишите сообщение, чтобы начать разговор.</p>
                )}
                {displayMessages.map((item) => (
                    <MessageView
                        key={item.id}
                        message={item}
                        answerPassport={answerPassports[item.id]}
                        requestAction={owner && chatId && (
                            <MessageErasure key={`${owner}:${chatId}:${item.id}:${item.role}`}
                                chatId={chatId} message={item} />
                        )}
                    />
                ))}
                <ChatConversationNotifications key={controller.activeChat?.id} controller={controller} />
                <div ref={messagesEndRef} />
            </div>
        </>
    )
}
