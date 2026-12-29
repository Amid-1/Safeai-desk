// frontend/src/features/chat/controller/MessageErasure.tsx
import { useEffect, useId, useRef, useState } from 'react'
import { ApiError } from '../../../shared/api/http'
import { createSecureUuid } from '../../../shared/lib/secureUuid'
import Modal from '../../../shared/ui/Modal'
import { changeMessageRequest, readMessageRequest, type MessageRequest, type MessageTarget } from '../api/messageErasure'
import { getVisibleMessageContent, type DisplayMessage } from '../lib/chatPage.helpers'
import './MessageErasure.css'

type Props = { chatId: string; message: DisplayMessage }
type View =
    | { step: 'loading' | 'saving' }
    | { step: 'ready'; request: MessageRequest }
    | { step: 'error'; notice: string }

const notices = {
    NONE: 'Заявок на это сообщение пока нет.',
    SUBMITTED: 'Заявка зарегистрирована. Сообщение остаётся в чате.',
    WITHDRAWN: 'Заявка отозвана. Сообщение остаётся в чате.',
}

function explainError(error: unknown, writing: boolean) {
    if (error instanceof ApiError) {
        if (error.status === 409 || error.status === 412) return 'Данные изменились. Проверьте статус ещё раз.'
        if (error.status === 403 || error.status === 404) return 'Заявка для этого сообщения недоступна.'
    }
    return writing
        ? 'Сервер не подтвердил изменение. Проверьте статус перед повторной попыткой.'
        : 'Не удалось получить статус заявки. Повторите проверку.'
}

export default function MessageErasure({ chatId, message }: Props) {
    if (message.uiStatus || message.status !== 'COMPLETED') return null
    const scope = message.role === 'USER' && message.replyToMessageId === null
        ? 'MESSAGE_CONTENT'
        : message.role === 'ASSISTANT' && message.replyToMessageId
            ? 'AI_RESPONSE_CONTENT' : null
    if (!scope) return null
    return <RequestAction target={{ chatId, messageId: message.id, scope }} excerpt={getVisibleMessageContent(message)} />
}

function RequestAction({ target, excerpt }: { target: MessageTarget; excerpt: string }) {
    const [view, setView] = useState<View | null>(null)
    const [confirmed, setConfirmed] = useState(false)
    const active = useRef<AbortController | null>(null)
    const attempt = useRef<{ revision: string; key: string } | null>(null)
    const description = useId()
    const saving = view?.step === 'saving'
    const request = view?.step === 'ready' ? view.request : null
    const withdraw = request?.state === 'SUBMITTED'
    const action = withdraw ? 'Отозвать заявку' : 'Подать заявку'
    const assistant = target.scope === 'AI_RESPONSE_CONTENT'

    useEffect(() => () => active.current?.abort(), [])

    function close() {
        if (saving) return
        active.current?.abort()
        active.current = null
        setView(null)
    }

    async function run(previous?: MessageRequest) {
        if (active.current || (previous && !confirmed)) return
        const operation = new AbortController()
        active.current = operation
        setConfirmed(false)
        setView({ step: previous ? 'saving' : 'loading' })
        try {
            let current: MessageRequest
            if (previous) {
                // A lost response requires a fresh GET and a new user confirmation.
                // Reuse the key if the same revision is still current.
                if (attempt.current?.revision !== previous.revision) {
                    attempt.current = { revision: previous.revision, key: createSecureUuid() }
                }
                current = await changeMessageRequest(previous, attempt.current.key, operation.signal)
            } else {
                current = await readMessageRequest(target, operation.signal)
            }
            if (!operation.signal.aborted) setView({ step: 'ready', request: current })
        } catch (error) {
            if (!operation.signal.aborted) setView({ step: 'error', notice: explainError(error, !!previous) })
        } finally {
            if (active.current === operation) active.current = null
        }
    }

    return <>
        <button type="button" className="message-request-link" aria-haspopup="dialog"
            onClick={() => void run()}>
            {assistant ? 'Заявка на удаление ответа' : 'Заявка на удаление сообщения'}
        </button>
        {view && <Modal title={assistant ? 'Удаление ответа SafeAI' : 'Удаление вашего сообщения'}
            descriptionId={description} onClose={close} closeDisabled={saving} size="sm"
            footer={<div className="message-request-actions">
                <button type="button" className="secondary-button" disabled={saving} onClick={close}>Закрыть</button>
                {request && (withdraw || request.submissionAvailable) && (
                    <button type="button" disabled={!confirmed} onClick={() => void run(request)}>{action}</button>
                )}
                {(view.step === 'error' || (request && !withdraw && !request.submissionAvailable)) && (
                    <button type="button" onClick={() => void run()}>Проверить статус</button>
                )}
            </div>}>
            <div className="message-request">
                <blockquote>{excerpt.length > 180 ? excerpt.slice(0, 180) + '…' : excerpt}</blockquote>
                <p id={description}>Заявка касается только выбранного текста.
                    Удаление пока отключено. Заявка не меняет переписку и не отправляется провайдеру.</p>
                {view.step === 'error' && <p role="alert">{view.notice}</p>}
                {view.step === 'loading' && <p role="status">Проверяем статус…</p>}
                {saving && <p role="status">Сохраняем изменения…</p>}
                {request && <>
                    <p role="status">{notices[request.state]}</p>
                    {request.requestId && <small>Номер заявки · {request.requestId}</small>}
                    {withdraw || request.submissionAvailable
                        ? <label>
                            <input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} />
                            {withdraw ? 'Подтверждаю отзыв этой заявки' : 'Подтверждаю подачу заявки на удаление'}
                        </label>
                        : <p>Сейчас заявку подать нельзя. Проверьте статус позже.</p>}
                </>}
            </div>
        </Modal>}
    </>
}
