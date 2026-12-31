// frontend/src/features/erasure/ui/MessageSelection.tsx
import { useEffect, useState } from 'react'
import { getChats, getChatMessages, type Chat, type ChatMessage, type ChatSliceResponse } from '../../chat/api/chatApi'
import { messageRequestsEnabled } from '../../chat/api/messageErasure'
import MessageErasure from '../../chat/controller/MessageErasure'
import { getVisibleMessageContent } from '../../chat/lib/chatPage.helpers'
import { LifecyclePager } from './LifecyclePanel'

export default function MessageSelection() {
    const [page, go] = useState(0)
    return <section className="er2-card lc-detail">
        <h1>Отдельные сообщения</h1>
        <p>Выберите активный чат и одно сообщение. Заявка не меняет переписку.</p>
        <ChatSelection key={page} page={page} go={go}/>
    </section>
}

type Paging = { page: number; go: (page: number) => void }

function ChatSelection({page, go}: Paging) {
    const [result, setResult] = useState<ChatSliceResponse<Chat> | 'disabled' | 'failed'>()
    const [chat, select] = useState('')
    useEffect(() => {
        const controller = new AbortController()
        const {signal} = controller
        async function load() {
            const data = await messageRequestsEnabled(signal) ? await getChats(page, 50, {signal}) : 'disabled'
            if (!signal.aborted) setResult(data)
        }
        void load().catch(() => { if (!signal.aborted) setResult('failed') })
        return () => controller.abort()
    }, [page])
    if (!result) return <p role="status">Проверяем доступ…</p>
    if (result === 'failed') return <p role="alert">Не удалось проверить доступ или получить список чатов.</p>
    if (result === 'disabled') return <p role="status">Приём заявок на отдельные сообщения отключён.</p>
    return <>
        {result.content.length ? <div className="lc-tools"><label>Активный чат
            <select value={chat} onChange={event => select(event.target.value)}>
                <option value="">Выберите чат</option>
                {result.content.map(row => <option key={row.id} value={row.id}>{row.title}</option>)}
            </select>
        </label></div> : <p>На этой странице нет активных чатов.</p>}
        <LifecyclePager page={page} go={go} hasNext={result.hasNext}/>
        {chat && <Conversation key={chat} chat={chat}/>}
    </>
}

function Conversation({chat}: {chat: string}) {
    const [page, go] = useState(0)
    return <Messages key={page} chat={chat} page={page} go={go}/>
}

function Messages({chat, page, go}: Paging & {chat: string}) {
    const [result, setResult] = useState<ChatSliceResponse<ChatMessage> | 'failed'>()
    useEffect(() => {
        const controller = new AbortController()
        const {signal} = controller
        void getChatMessages(chat, page, 25, {signal}).then(data => {
            if (!signal.aborted) setResult(data)
        }).catch(() => { if (!signal.aborted) setResult('failed') })
        return () => controller.abort()
    }, [chat, page])
    if (!result) return <p role="status">Загружаем сообщения…</p>
    if (result === 'failed') return <p role="alert">Не удалось загрузить сообщения.</p>
    const rows = result.content.filter(row => row.status === 'COMPLETED' &&
        ((row.role === 'USER' && row.replyToMessageId === null) || (row.role === 'ASSISTANT' && row.replyToMessageId)))
    return <>
        {!rows.length && <p>На этой странице нет сообщений, доступных для заявки.</p>}
        {rows.map(row => <article key={row.id} className="lc-message">
            <strong>{row.role === 'USER' ? 'Вы' : 'SafeAI'}</strong>
            <p>{getVisibleMessageContent(row)}</p>
            <MessageErasure chatId={chat} message={row}/>
        </article>)}
        <LifecyclePager page={page} go={go} hasNext={result.hasNext}/>
    </>
}
