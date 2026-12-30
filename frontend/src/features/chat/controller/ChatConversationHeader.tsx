// frontend/src/features/chat/controller/ChatConversationHeader.tsx
import ChatHero from './ChatHero'
import ErasureRequestLink from '../../../shared/ui/ErasureRequestLink'
import ActionDisclosure from '../../../shared/ui/ActionDisclosure'
import type {ChatPageController} from './useChatPageController'
import {isSafeToPrepareNewRequest} from '../lib/chatPage.helpers'

export default function ChatConversationHeader({controller}: {controller: ChatPageController}) {
    const {activeChat, pendingTurns, archivingChatId, openingChatId, setChatToRename, setChatToArchive} = controller
    if (!activeChat) return null
    const pending = pendingTurns[activeChat.id]
    const blocked = Boolean(pending && !isSafeToPrepareNewRequest(pending.status))
        || archivingChatId === activeChat.id || openingChatId === activeChat.id

    return <div className="chat-panel__header">
        <div><h2 title={activeChat.title}>{activeChat.title}</h2></div>
        <ChatHero onSelectTrustItem={controller.setSelectedTrustItem}/>
        <ActionDisclosure key={activeChat.id} label="Действия с открытым чатом" text={<span aria-hidden="true">⋯</span>}
            className="chat-header-actions">
            <button type="button" onClick={() => setChatToRename(activeChat)}>Переименовать</button>
            <button type="button" disabled={blocked}
                    onClick={() => setChatToArchive(activeChat)}>Архивировать…</button>
            {!blocked && <ErasureRequestLink target={{type: 'CHAT', id: activeChat.id}} />}
            {blocked && <small>Дождитесь завершения текущего действия.</small>}
        </ActionDisclosure>
    </div>
}
