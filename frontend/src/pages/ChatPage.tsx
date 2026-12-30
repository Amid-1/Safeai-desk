// frontend/src/pages/ChatPage.tsx
import {useCallback} from 'react'
import {useLocation, useNavigate} from 'react-router-dom'
import ChatArchiveModal from '../features/chat/controller/ChatArchiveModal'
import PageErrorBoundary from '../shared/ui/PageErrorBoundary'
import ChatPageView from '../features/chat/controller/ChatPageView'
import { useChatPageController } from '../features/chat/controller/useChatPageController'

function ChatPageContent() {
    const controller = useChatPageController()
    const location = useLocation()
    const navigate = useNavigate()
    const {setReloadToken} = controller
    const refresh = useCallback(() => setReloadToken(value => value + 1), [setReloadToken])
    if (location.pathname === '/chat/archive') {
        const id: unknown = location.state?.archivedChatId
        return <ChatArchiveModal pageMode onChanged={refresh} onClose={() => navigate('/chat')}
            initialChatId={typeof id === 'string' && /^[a-f0-9-]{36}$/i.test(id) ? id : undefined}/>
    }
    return <ChatPageView controller={controller} />
}

export default function ChatPage() {
    return (
        <PageErrorBoundary>
            <ChatPageContent />
        </PageErrorBoundary>
    )
}
