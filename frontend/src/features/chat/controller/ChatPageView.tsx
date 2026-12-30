// frontend/src/features/chat/controller/ChatPageView.tsx
// ============================================================
// frontend/src/features/chat/controller/ChatPageView.tsx
// ============================================================
import {useState} from 'react'
import type { ChatPageController } from './useChatPageController'
import { ErrorState } from '../../../shared/ui/StateBlock'
import ChatSidebar from './ChatSidebar'
import ChatConversationPanel from './ChatConversationPanel'
import ChatPageDialogs from './ChatPageDialogs'

type ChatPageViewProps = {
    controller: ChatPageController
}

export default function ChatPageView({ controller }: ChatPageViewProps) {
    const [collapsed, setCollapsed] = useState(false)
    const { listError, setReloadToken } = controller

    return (
        <div className="page chat-page">
            <h1 className="chat-page-title">Чат</h1>
            {listError && (
                <ErrorState
                    title="Ошибка списка чатов"
                    message={listError}
                    action={
                        <button
                            type="button"
                            onClick={() =>
                                setReloadToken(
                                    (value) => value + 1,
                                )
                            }
                        >
                            Повторить
                        </button>
                    }
                />
            )}

            <div className={collapsed ? 'chat-layout is-folded' : 'chat-layout'}>
                <button type="button" className="sidebar-fold" aria-expanded={!collapsed}
                    aria-controls="chat-directory" aria-label={collapsed ? 'Показать историю чатов' : 'Свернуть историю чатов'}
                    onClick={() => setCollapsed(value => !value)}>
                    <svg aria-hidden="true" width="18" height="18" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                        <rect x="2" y="3" width="16" height="14" rx="3"/><path d="M8 3v14"/>
                    </svg>
                </button>
                <ChatSidebar controller={controller} />
                <ChatConversationPanel controller={controller} />
            </div>

            <ChatPageDialogs controller={controller} />
        </div>
    )
}
