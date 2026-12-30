// frontend/src/features/chat/ui/ChatMessageViews.tsx
/* frontend/src/features/chat/ui/ChatMessageViews.tsx */
import type { KnowledgeMode } from '../api/chatApi'
import { useEffect, useState, type ReactNode } from 'react'
import { describeModelRouteDenial, MODEL_DECISION_ID_PATTERN } from '../../../shared/lib/modelRouteDenial'
import type { AnswerPassport } from '../api/chatApi'
import type { DisplayMessage, PendingTurn } from '../lib/chatPage.helpers'
import {
    formatPricingValue,
    formatUsageValue,
    getAiResponseLabel,
    getModelDisplayName,
    getVisibleMessageContent,
    isMockModel,
    isSafeToPrepareNewRequest,
    canRetryPendingStatus,
} from '../lib/chatPage.helpers'
import { getPendingLabel, getPendingShortLabel } from '../lib/chatPageSupport'

type MessageViewProps = {
    message: DisplayMessage
    answerPassport?: AnswerPassport
    requestAction?: ReactNode
}

export function MessageView({
    message,
    answerPassport,
    requestAction,
}: MessageViewProps) {
    const [copyStatus, setCopyStatus] = useState('')
    useEffect(() => {
        if (copyStatus !== 'Скопировано') return
        const timer = window.setTimeout(() => setCopyStatus(''), 2000)
        return () => window.clearTimeout(timer)
    }, [copyStatus])
    async function copyAnswer() {
        try {
            await navigator.clipboard.writeText(getVisibleMessageContent(message))
            setCopyStatus('Скопировано')
        } catch {
            setCopyStatus('Выделите текст и скопируйте вручную.')
        }
    }
    const aiResponseLabel =
        getAiResponseLabel(message)
    const mockModel =
        isMockModel(message.model)

    return (
        <article
            className={
                `message ${
                    message.role.toLowerCase()
                } ${
                    message.status.toLowerCase()
                }`
            }
        >
            <div className="message__header">
                <span className="message__avatar" aria-hidden="true">
                    {message.role === 'ASSISTANT'
                        ? 'S'
                        : message.role === 'USER'
                            ? 'ВЫ'
                            : 'SYS'}
                </span>
                <strong>
                    {message.role === 'ASSISTANT'
                        ? 'SafeAI'
                        : message.role === 'USER'
                            ? 'Вы'
                            : 'Система'}
                </strong>
                {message.role === 'ASSISTANT' && mockModel && (
                    <span
                        className="message__demo-badge"
                        title="Демонстрационный режим, не внешний AI"
                    >
                        Тестовый ответ
                    </span>
                )}
            </div>

            {message.status === 'FAILED' && (
                <span className="status-badge status-disabled">
                    Ошибка
                </span>
            )}

            {message.uiStatus && (
                <span className="status-badge status-disabled">
                    {getPendingShortLabel({
                        status: message.uiStatus,
                    })}
                </span>
            )}

            {aiResponseLabel && (
                <span className="status-badge">
                    {aiResponseLabel}
                </span>
            )}

            <p>{getVisibleMessageContent(message)}</p>

            {message.role === 'ASSISTANT' && (
                <>
                    <div className="answer-tools">
                    <details className="answer-details">
                        <summary>
                            <span className="answer-details__icon" aria-hidden="true">
                                i
                            </span>
                            <span className="answer-details__heading">
                                <strong>Как сформирован ответ</strong>
                                <small>Модель, объём и стоимость запроса</small>
                            </span>
                            <span className="answer-details__action">
                                Подробнее
                            </span>
                        </summary>
                        <dl className="answer-details__grid">
                            <div>
                                <dt>Модель AI</dt>
                                <dd>{getModelDisplayName(message.model)}</dd>
                                <small>
                                    {mockModel
                                        ? 'Демонстрационный ответ. Это не ответ внешней AI-модели.'
                                        : 'Модель, которая фактически сформировала этот ответ.'}
                                </small>
                            </div>
                            <div>
                                <dt>Объём запроса</dt>
                                <dd>{formatUsageValue(message)}</dd>
                                <small>
                                    Вход — запрос и контекст, выход — текст ответа модели.
                                </small>
                            </div>
                            <div>
                                <dt>Стоимость</dt>
                                <dd>{formatPricingValue(message)}</dd>
                                <small>
                                    Расчёт хранится вместе с операцией и доступен в отчёте использования.
                                </small>
                            </div>
                        </dl>
                    </details>
                    {getVisibleMessageContent(message) && <button type="button" aria-label="Скопировать ответ"
                        title="Скопировать ответ" onClick={() => void copyAnswer()}>
                        <svg aria-hidden="true" width="17" height="17" viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.5">
                            <rect x="7" y="7" width="10" height="11" rx="2"/><path d="M4 13H2V2h10v2"/>
                        </svg>
                    </button>}
                    <small role="status">{copyStatus}</small>
                    </div>
                    {answerPassport && (
                        <details className="answer-passport">
                            <summary>
                                Источники ответа ({answerPassport.citations.length})
                            </summary>
                            <p>
                                Режим: {getKnowledgeModeLabel(answerPassport.knowledgeMode)}
                                {' · '}Ссылки: {answerPassport.citationsValid ? 'проверены' : 'требуют проверки'}
                                {' · '}Источников: {answerPassport.evidenceSufficient ? 'достаточно' : 'недостаточно'}
                            </p>
                            <ul>
                                {answerPassport.citations.map((citation) => (
                                    <li key={citation.chunkId}>
                                        <strong>[{citation.label}]</strong>
                                        {' '}{citation.documentName}
                                        {' · версия '}{citation.versionNumber}
                                        {citation.pageFrom != null
                                            ? ` · стр. ${citation.pageFrom}`
                                            : ''}
                                    </li>
                                ))}
                            </ul>
                            <details className="answer-passport__technical">
                                <summary>Сведения для поддержки</summary>
                                <p>Номер поиска: <code>{answerPassport.retrievalRunId}</code></p>
                                {answerPassport.modelRouteDecisionId && (
                                    <p>Номер решения: <code>{answerPassport.modelRouteDecisionId}</code></p>
                                )}
                            </details>
                        </details>
                    )}
                </>
            )}
            {requestAction}
        </article>
    )
}

function getKnowledgeModeLabel(mode: KnowledgeMode): string {
    switch (mode) {
        case 'KNOWLEDGE_ASSISTED':
            return 'AI + корпоративные знания'
        case 'KNOWLEDGE_ONLY':
            return 'Только корпоративные знания'
        default:
            return 'Обычный AI'
    }
}

type PendingTurnStateProps = {
    pending: PendingTurn
    now: number
    retryAfterSeconds: number
    onRetry: () => void
    onCheck: () => void
    onPrepareNew: () => void
    onCopy: () => void
    onDismissUnsafe: () => void
    onNewChat?: () => void
    newChatBusy?: boolean
}

export function PendingTurnState({
    pending,
    now,
    retryAfterSeconds,
    onRetry,
    onCheck,
    onPrepareNew,
    onCopy,
    onDismissUnsafe,
    onNewChat,
    newChatBusy,
}: PendingTurnStateProps) {
    const [copyStatus, setCopyStatus] = useState('')
    const support = /^(.*) (Номер решения|Номер обращения): ([A-Za-z0-9][A-Za-z0-9_.:-]{0,127})$/s
        .exec(pending.error ?? '')
    const reason = support?.[1] ?? ''
    const supportLabel = support?.[2] ?? ''
    const decisionId = support?.[3] ?? ''
    const hasDecision = supportLabel === 'Номер решения' && MODEL_DECISION_ID_PATTERN.test(decisionId)
    const hasSupportId = hasDecision || supportLabel === 'Номер обращения'
    const inputLimit = hasDecision && reason.startsWith(describeModelRouteDenial('INPUT_LIMIT_EXCEEDED'))
    const message = inputLimit
        ? 'Общий объём запроса превышает допустимый лимит. Сократите сообщение или начните новый чат. '
            + 'Если документы не нужны, выберите обычный AI. Если отказ повторяется, обратитесь к администратору.'
        : hasSupportId ? reason : pending.error

    async function copyDecision() {
        try {
            await navigator.clipboard.writeText(decisionId)
            setCopyStatus('Номер скопирован.')
        } catch {
            setCopyStatus('Не удалось скопировать. Выделите номер вручную.')
        }
    }
    const canRetrySameId = canRetryPendingStatus(pending.status)

    const canCheck =
        pending.status === 'PROCESSING'
        || pending.status === 'SEND_UNKNOWN'
        || pending.status === 'AMBIGUOUS'
        || pending.status === 'RECONCILIATION_REQUIRED'

    const canPrepareNew =
        isSafeToPrepareNewRequest(
            pending.status,
        )

    const unsafeTerminal =
        pending.status === 'AMBIGUOUS'
        || pending.status === 'IDEMPOTENCY_CONFLICT'

    return (
        <div
            className="chat-turn-notice"
            role={
                pending.status === 'FAILED'
                || pending.status === 'AMBIGUOUS'
                || pending.status === 'RECONCILIATION_REQUIRED'
                || pending.status === 'ACCESS_REVOKED'
                || pending.status === 'IDEMPOTENCY_CONFLICT'
                    ? 'alert'
                    : 'status'
            }
            aria-live={
                pending.status === 'FAILED'
                || pending.status === 'AMBIGUOUS'
                    ? 'assertive'
                    : 'polite'
            }
        >
            <strong>
                {inputLimit ? 'Не удалось обработать запрос' : getPendingLabel(
                    pending,
                    now,
                )}
            </strong>

            {message && (
                <p>{message}</p>
            )}

            <div className="chat-turn-notice__actions">
                {canRetrySameId && (
                    <button
                        type="button"
                        disabled={retryAfterSeconds > 0}
                        onClick={onRetry}
                    >
                        Повторить отправку
                    </button>
                )}

                {canCheck && (
                    <button
                        type="button"
                        className="secondary-button"
                        onClick={onCheck}
                    >
                        Проверить статус
                    </button>
                )}

                {canPrepareNew && (
                    <button
                        type="button"
                        className="secondary-button"
                        onClick={onPrepareNew}
                    >
                        Редактировать сообщение
                    </button>
                )}
                {canPrepareNew && onNewChat && <button type="button"
                    className="secondary-button" disabled={newChatBusy} onClick={onNewChat}>
                    Создать новый чат
                </button>}

                {(unsafeTerminal || pending.status === 'RECONCILIATION_REQUIRED') && (
                    <>
                        <button
                            type="button"
                            className="secondary-button"
                            onClick={onCopy}
                        >
                            Скопировать текст
                        </button>
                        {unsafeTerminal && <button
                            type="button"
                            className="secondary-button"
                            onClick={onDismissUnsafe}
                        >
                            Закрыть без повтора
                        </button>}
                    </>
                )}
            </div>
            {hasSupportId && <details className="chat-turn-notice__details">
                <summary>Сведения для поддержки</summary>
                <p>{supportLabel}: <code>{decisionId}</code></p>
                <button type="button" className="secondary-button" onClick={() => void copyDecision()}>
                    {supportLabel === 'Номер решения' ? 'Копировать номер решения' : 'Копировать номер обращения'}
                </button>
                {copyStatus && <p role="status">{copyStatus}</p>}
            </details>}
        </div>
    )
}
