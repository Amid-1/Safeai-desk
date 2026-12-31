// frontend/src/features/erasure/ui/ErasureRequestsWorkspace.tsx
import {useCallback, useEffect, useRef, useState} from 'react'
import {AccountImpact} from './AccountImpact'
import ConfirmDialog from '../../../shared/ui/ConfirmDialog'
import {useLocation} from 'react-router-dom'
import {parseContextTarget, type ContextTarget} from '../../../shared/ui/erasureContextTarget'
import {WorkspaceLink} from '../../../shared/ui/WorkspaceReturn'
import {getArchivedChats, getChats, type Chat} from '../../chat/api/chatApi'
import {getKnowledgeBases} from '../../../entities/knowledge/api/knowledgeApi'
import type {KnowledgeBase} from '../../../entities/knowledge/api/knowledgeApi'
import {getKnowledgeDocuments, type KnowledgeDocument} from '../../../entities/knowledge/api/knowledgeDocumentApi'
import {ApiError, getApiErrorMessage} from '../../../shared/api/http'
import {EmptyState, LoadingState} from '../../../shared/ui/StateBlock'
import {
    createDraft, loadMine, previewCase, submitDraft, withdrawCase,
    type CaseView, type Preview, type ResourceType, type Target,
} from '../api/erasureApi'
import {loadCapabilities} from '../api/workspaceApi'
import './ErasureRequestsWorkspace.css'

const TYPES: Record<ResourceType, { title: string; operation: Target['operation']; scope: string }> = {
    USER_ACCOUNT: {
        title: 'Моя учётная запись', operation: 'DELETE_ACCOUNT',
        scope: 'PERSONAL_DATA_AND_ACCESS'
    },
    CHAT: {title: 'Содержимое чата', operation: 'REDACT_CONTENT', scope: 'FULL_CHAT_CONTENT'},
    KNOWLEDGE_DOCUMENT: {title: 'Документ', operation: 'DELETE_OBJECT', scope: 'FULL_DOCUMENT'},
    KNOWLEDGE_BASE: {title: 'База знаний', operation: 'DELETE_OBJECT', scope: 'FULL_BASE'},
    ORGANIZATION: {title: 'Моя организация', operation: 'OFFBOARD_TENANT', scope: 'TENANT_CLOSURE'},
}
const SCOPE_TEXT: Record<ResourceType, string> = {
    USER_ACCOUNT: 'Заявка касается ваших персональных данных и доступа к учётной записи.',
    CHAT: 'Заявка касается всей переписки в выбранном чате, включая ответы SafeAI.',
    KNOWLEDGE_DOCUMENT: 'Заявка касается выбранного документа целиком. Остальные документы базы в неё не входят.',
    KNOWLEDGE_BASE: 'Заявка касается всей базы знаний и всех её документов.',
    ORGANIZATION: 'Вы запрашиваете закрытие организации целиком. Это касается всех её сотрудников.',
}
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
const STATE_LABELS: Record<CaseView['state'], string> = {
    DRAFT: 'Черновик',
    SUBMITTED: 'Зарегистрирована',
    WITHDRAWN: 'Отозвана',
}

type Props = { user: { id: string; organizationId: string; roles: string[] } }

export function ErasureRequestsWorkspace({user, fixedType}: Props & {fixedType?: ResourceType}) {
    const location = useLocation()
    const target = parseContextTarget(location.state?.erasureTarget)
    if (location.state && Object.hasOwn(location.state, 'erasureTarget') && !target) {
        return <p role="alert">Не удалось определить объект заявки. Откройте его заново в исходном разделе.</p>
    }
    if (fixedType && (target || user.roles.includes('SUPER_ADMIN')
        || (fixedType === 'ORGANIZATION' && !user.roles.includes('ADMIN')))) {
        return <p role="alert">Выбор недоступен. Вернитесь к управлению удалением.</p>
    }
    return <ErasureRequestForm fixedType={fixedType}
        key={(fixedType ?? '') + ':' + location.key + ':' + user.id + ':' + user.organizationId + ':' + [...user.roles].sort().join(',')}
        user={user} initialTarget={target}/>
}

function ErasureRequestForm({user, initialTarget, fixedType}: Props & { fixedType?: ResourceType; initialTarget: ContextTarget | null }) {
    const [draftId, setDraftId] = useState<string | null>(null)
    const [items, setItems] = useState<CaseView[]>([])
    const [listFilter, setListFilter] = useState<'ALL' | CaseView['state']>('ALL')
    const [type, setType] = useState<ResourceType>(fixedType ?? initialTarget?.type ?? 'USER_ACCOUNT')
    const [resourceId, setResourceId] = useState(initialTarget?.id ?? '')
    const [knowledgeBaseId, setKnowledgeBaseId] = useState(initialTarget?.baseId ?? '')
    const [chats, setChats] = useState<Chat[]>([])
    const [archivedChats, setArchivedChats] = useState<Chat[]>([])
    const [moreChats, setMoreChats] = useState(false)
    const [moreArchivedChats, setMoreArchivedChats] = useState(false)
    const [archiveError, setArchiveError] = useState<string | null>(null)
    const [listError, setListError] = useState<string | null>(null)
    const [reviewEnabled, setReviewEnabled] = useState<boolean | null | 'checking'>(null)
    const [intakeAvailable, setIntakeAvailable] = useState<boolean | null>(null)
    const loadSequence = useRef(0)
    const mutationLock = useRef(false)
    const [bases, setBases] = useState<KnowledgeBase[]>([])
    const [documents, setDocuments] = useState<KnowledgeDocument[]>([])
    const [pickerError, setPickerError] = useState<string | null>(null)
    const [previewState, setPreview] = useState<Preview | 'expired' | 'conflict' | null>(null)
    const preview = typeof previewState === 'string' ? null : previewState
    const [pending, setPending] = useState(false)
    const [loading, setLoading] = useState(true)
    const [error, setError] = useState<string | null>(null)
    const [notice, setNotice] = useState<string | null>(null)
    const [withdrawal, setWithdrawal] = useState<CaseView | null>(null)
    const isAdmin = user.roles.includes('ADMIN')
    const canApply = !pending && !loading && intakeAvailable === true

    useEffect(() => {
        if (!preview || pending) return
        const expires = Date.parse(preview.expiresAt)
        let timer: number
        function schedule() {
            const remaining = expires - Date.now()
            if (!(remaining > 0)) {
                setPreview('expired')
                return
            }
            // Avoid overflowing the browser timer when the client clock is behind.
            timer = window.setTimeout(schedule, Math.min(remaining, 86_400_000))
        }
        schedule()
        return () => window.clearTimeout(timer)
    }, [preview, pending])

    const reload = useCallback(async (signal?: AbortSignal) => {
        const sequence = ++loadSequence.current
        const current = () => !signal?.aborted && sequence === loadSequence.current
        setLoading(true)
        setListError(null)
        setReviewEnabled(null)
        setIntakeAvailable(null)
        try {
            const rows = await loadMine(signal)
            if (!current()) return
            setItems(rows)
            setReviewEnabled('checking')
            setLoading(false)
            try {
                const capabilities = await loadCapabilities(signal)
                if (current()) {
                    setIntakeAvailable(capabilities.personalRequests && capabilities.requestsEnabled)
                    setReviewEnabled(capabilities.personalRequests && capabilities.approvalsEnabled)
                }
            } catch {
                // Unknown capability is not permission. Intake remains independently readable.
                if (current()) setReviewEnabled(null)
            }
        } catch (err) {
            if (current()) {
                setItems([])
                setListError(getApiErrorMessage(err, 'Не удалось загрузить заявки.'))
            }
        } finally {
            if (current()) setLoading(false)
        }
    }, [])

    const invalidateLoads = useCallback(() => {
        loadSequence.current += 1
    }, [])

    useEffect(() => {
        const controller = new AbortController()

        void reload(controller.signal)

        return () => {
            controller.abort()
            invalidateLoads()
        }
    }, [reload, invalidateLoads])

    useEffect(() => {
        const ac = new AbortController()
        setPickerError(null)
        setChats([]);
        setArchivedChats([]);
        setMoreChats(false);
        setMoreArchivedChats(false);
        setArchiveError(null);
        setBases([]);
        setDocuments([])
        if (type === 'CHAT') {
            void getChats(0, 100, {signal: ac.signal})
                .then(data => {
                    if (!ac.signal.aborted) {
                        setChats(data.content)
                        setMoreChats(data.hasNext)
                    }
                })
                .catch(err => {
                    if (!ac.signal.aborted) setPickerError(getApiErrorMessage(err,
                        'Не удалось загрузить чаты.'))
                })
            void getArchivedChats(0, 100, ac.signal)
                .then(data => {
                    if (!ac.signal.aborted) {
                        setArchivedChats(data.content)
                        setMoreArchivedChats(data.hasNext)
                    }
                })
                .catch(err => {
                    if (!ac.signal.aborted) setArchiveError(getApiErrorMessage(err,
                        'Не удалось загрузить архив чатов.'))
                })
        } else if (type === 'KNOWLEDGE_DOCUMENT' || type === 'KNOWLEDGE_BASE') {
            void getKnowledgeBases(0, 100, {signal: ac.signal})
                .then(data => {
                    if (!ac.signal.aborted) setBases(data.content)
                })
                .catch(err => {
                    if (!ac.signal.aborted) setPickerError(getApiErrorMessage(err,
                        'Не удалось загрузить базы знаний.'))
                })
        }
        return () => ac.abort()
    }, [type])

    useEffect(() => {
        if (type !== 'KNOWLEDGE_DOCUMENT' || !knowledgeBaseId) return
        const ac = new AbortController()
        void getKnowledgeDocuments(knowledgeBaseId, 0, 100, ac.signal)
            .then(data => {
                if (!ac.signal.aborted) setDocuments(data.content)
            })
            .catch(err => {
                if (!ac.signal.aborted) setPickerError(getApiErrorMessage(err,
                    'Не удалось загрузить документы.'))
            })
        return () => ac.abort()
    }, [type, knowledgeBaseId])

    const historyItems = fixedType ? items.filter(row => row.resourceType === fixedType) : items
    const shownItems = historyItems.filter(item => listFilter === 'ALL' || item.state === listFilter)
    const selected = TYPES[type]
    const targetId = type === 'USER_ACCOUNT' ? user.id
        : type === 'ORGANIZATION' ? user.organizationId : resourceId.trim()
    const valid = UUID.test(targetId)
    const contextualSelection = initialTarget?.type === type && initialTarget.id === targetId
    const uniqueArchived = archivedChats.filter(chat => !chats.some(active => active.id === chat.id))
    const knownChat = [...chats, ...uniqueArchived].find(chat => chat.id === resourceId)
    const target: Target = {
        resourceType: type, resourceId: targetId,
        operation: selected.operation, scope: selected.scope,
    }

    const draft = items.find(row => row.requestId === draftId && row.state === 'DRAFT'
        && row.resourceType === type && row.resourceId === targetId
        && row.scope === target.scope && row.operation === target.operation)

    async function submit(item: CaseView) {
        if (!canApply) return
        const response = await submitDraft(item)
        if (response.requestId !== item.requestId || response.state !== 'SUBMITTED') {
            await reload()
            throw new Error('Проверьте статус заявки в истории.')
        }
        if (item.requestId === draftId) {
            setDraftId(null)
            setResourceId('')
        }
        setListFilter('ALL')
        await reload()
        setNotice('Заявка зарегистрирована. Удаление не начато.')
    }

    async function run(action: () => Promise<void>) {
        if (mutationLock.current) return
        mutationLock.current = true
        setPending(true);
        setError(null);
        setNotice(null)
        try {
            await action()
        } catch (err) {
            setError(getApiErrorMessage(err, 'Не удалось выполнить запрос.'))
        } finally {
            mutationLock.current = false;
            setPending(false)
        }
    }

    return (
        <section className="erasure-workspace page">
            <header className="erasure-hero">
                <h1>{fixedType ? TYPES[fixedType].title : 'Мои заявки на удаление'}</h1>
            </header>
            <div className="erasure-warning" role="note">
                {reviewEnabled === false && intakeAvailable === true
                    ? 'Сейчас заявки можно подать или отозвать. Рассмотрение и удаление данных по заявкам пока недоступны.'
                    : <>
                        <strong>Подача заявки не удаляет данные.</strong>{' '}
                        Удаление данных по этим заявкам пока недоступно.
                        {intakeAvailable === false && ' Подача новых заявок сейчас недоступна.'}
                        {reviewEnabled === false && ' Рассмотрение пока недоступно.'}
                        {reviewEnabled === 'checking' && ' Проверяем, можно ли подать заявку…'}
                        {reviewEnabled === null && !loading && !listError &&
                            ' Не удалось проверить доступ к подаче заявок. Доступ к рассмотрению не подтверждён. Обновите список.'}
                    </>}
                <details className="request-help">
                    <summary>Кто рассматривает заявки?</summary>
                    <p>Когда рассмотрение включено, решение принимает сотрудник вашей организации с отдельным
                        правом согласования. Нельзя согласовать собственную заявку. Согласование не запускает удаление.</p>
                </details>
            </div>
            <div className="erasure-columns">
                <section className="erasure-panel" aria-labelledby="new-case-title">
                    <h2 id="new-case-title">Новая заявка</h2>
                    <ol className="request-steps" aria-label="Оформление заявки">
                        {['Выбор', 'Проверка', 'Подача'].map((name, index) =>
                            <li key={name} aria-current={index === (draft ? 2 : preview ? 1 : 0) ? 'step' : undefined}>{name}</li>)}
                    </ol>
                    {draft ? <div className="draft-review">
                        <strong>{knownChat?.title || selected.title}</strong>
                        <p>{SCOPE_TEXT[type]}</p>
                        <p>{selected.title} · № {draft.requestId.slice(0, 8)}</p>
                        <p>Черновик сохранён. Чтобы отправить заявку позже, откройте «История заявок» → «Черновики» и нажмите «Подать заявку».</p>
                        <button type="button" disabled={!canApply}
                            onClick={() => void run(() => submit(draft))}>Подать заявку</button>
                        <button type="button" className="erasure-secondary" disabled={pending}
                            onClick={() => { setDraftId(null); setResourceId('') }}>Оставить в черновиках</button>
                    </div> : <>
                    {contextualSelection && <p className="erasure-muted">Мы перенесли ваш выбор из карточки. Проверьте его перед подачей.</p>}
                    <label htmlFor="erasure-resource-type">Что вы хотите удалить</label>
                    <select id="erasure-resource-type" value={type} disabled={pending || !!fixedType}
                            onChange={event => {
                                setType(event.target.value as ResourceType)
                                setPreview(null);
                                setResourceId('');
                                setKnowledgeBaseId('');
                                setNotice(null)
                            }}>
                        {Object.entries(TYPES).filter(([key]) =>
                            fixedType ? key === fixedType : key !== 'ORGANIZATION' || isAdmin).map(([key, item]) => (
                            <option key={key} value={key}>{item.title}</option>
                        ))}
                    </select>
                    {type === 'CHAT' && <>
                        <label htmlFor="erasure-chat-select">Чат</label>
                        <select id="erasure-chat-select" disabled={pending} value={resourceId}
                                onChange={e => {
                                    setResourceId(e.target.value);
                                    setPreview(null)
                                }}>
                            <option value="">Выберите чат</option>
                            {resourceId && !knownChat && <option value={resourceId}>Чат из карточки</option>}
                            {chats.length > 0 &&
                                <optgroup label="Активные чаты">{chats.map(chat => <option key={chat.id}
                                                                                           value={chat.id}>
                                    {chat.title || 'Без названия'}
                                </option>)}</optgroup>}
                            {uniqueArchived.length > 0 && <optgroup label="Архивные чаты">{uniqueArchived.map(chat =>
                                <option key={chat.id}
                                        value={chat.id}>{chat.title || 'Без названия'}</option>)}</optgroup>}
                        </select>
                        {(moreChats || moreArchivedChats) && <p className="erasure-muted">Показаны первые 100 активных и первые 100 архивных чатов.</p>}
                        {resourceId && !knownChat && <p className="erasure-muted">Название не подтверждено списком.
                            Объект {resourceId.slice(0, 8)}… проверит сервер.</p>}
                        {archiveError && <p role="alert" className="erasure-error">{archiveError}</p>}
                    </>}
                    {(type === 'KNOWLEDGE_BASE' || type === 'KNOWLEDGE_DOCUMENT') && <>
                        <label htmlFor="erasure-base-select">База знаний</label>
                        <select id="erasure-base-select"
                                value={type === 'KNOWLEDGE_BASE' ? resourceId : knowledgeBaseId}
                                disabled={pending} onChange={e => {
                            if (type === 'KNOWLEDGE_BASE') setResourceId(e.target.value)
                            else {
                                setKnowledgeBaseId(e.target.value);
                                setResourceId('');
                                setDocuments([])
                            }
                            setPreview(null)
                        }}>
                            <option value="">Выберите базу знаний</option>
                            {(type === 'KNOWLEDGE_BASE' ? resourceId : knowledgeBaseId) && !bases.some(base => base.id === (type === 'KNOWLEDGE_BASE' ? resourceId : knowledgeBaseId)) &&
                                <option value={type === 'KNOWLEDGE_BASE' ? resourceId : knowledgeBaseId}>База из
                                    карточки</option>}
                            {bases.map(base => <option key={base.id} value={base.id}>{base.name}</option>)}
                        </select>
                    </>}
                    {type === 'KNOWLEDGE_DOCUMENT' && knowledgeBaseId && <>
                        <label htmlFor="erasure-doc-select">Документ</label>
                        <select id="erasure-doc-select" disabled={pending} value={resourceId}
                                onChange={e => {
                                    setResourceId(e.target.value);
                                    setPreview(null)
                                }}>
                            <option value="">Выберите документ</option>
                            {resourceId && !documents.some(doc => doc.id === resourceId) &&
                                <option value={resourceId}>Документ из карточки</option>}
                            {documents.map(doc => <option key={doc.id} value={doc.id}>{doc.name}</option>)}
                        </select>
                        <p className="erasure-muted">Показаны первые 100 доступных документов.</p>
                    </>}
                    {pickerError && <div role="alert" className="erasure-error">{pickerError}</div>}
                    {type === 'USER_ACCOUNT' && !user.roles.includes('SUPER_ADMIN') && <AccountImpact/>}
                    <p className="request-scope">{SCOPE_TEXT[type]}</p>
                    {!preview && <>
                        {previewState === 'expired' && <p role="status" className="erasure-muted">
                            Срок проверки истёк. Выбор сохранён. Нажмите «Проверить данные» ещё раз.
                        </p>}
                        {previewState === 'conflict' && <p role="alert" className="erasure-error">
                            Эта проверка уже недействительна. Обновите историю заявок. Если черновика нет, проверьте данные снова.
                        </p>}
                        {!previewState && <p className="erasure-muted">Система проверит ваши права и запомнит текущую версию данных.
                            На этом шаге заявка не отправляется.</p>}
                        <button type="button" disabled={!valid || !canApply}
                                onClick={() => void run(async () => {
                                    const result = await previewCase(target)
                                    setPreview(Date.parse(result.expiresAt) > Date.now() ? result : 'expired')
                                })}>
                            Проверить данные
                        </button>
                    </>}
                    {preview && (
                        <div className="erasure-confirm">
                            <p><strong>Данные проверены.</strong> Срок проверки истекает {
                                new Date(preview.expiresAt).toLocaleString('ru-RU', {dateStyle: 'medium', timeStyle: 'medium'})}.
                                Затем данные нужно проверить снова.</p>
                            <p>Черновик — это сохранённая заявка без отправки. Она появится в истории заявок.
                                Для отправки нажмите «Подать заявку» на следующем шаге или в истории.</p>
                            <button type="button" disabled={!canApply}
                                    onClick={() => void run(async () => {
                                        if (!(Date.parse(preview.expiresAt) > Date.now())) {
                                            setPreview('expired')
                                            return
                                        }
                                        let created: CaseView
                                        try {
                                            created = await createDraft(target, preview,
                                                type === 'USER_ACCOUNT' ? 'SELF_REQUEST'
                                                    : type === 'ORGANIZATION' ? 'ORGANIZATION_REQUEST'
                                                        : 'OWNER_REQUEST')
                                        } catch (err) {
                                            if (!(err instanceof ApiError) || err.status !== 409) throw err
                                            setPreview('conflict')
                                            return
                                        }
                                        setPreview(null)
                                        setDraftId(created.requestId)
                                        setListFilter('ALL')
                                        await reload()

                                    })}>
                                Создать черновик
                            </button>
                        </div>
                    )}
                    </>}
                    {error && <div role="alert" className="erasure-error">{error}</div>}
                    {notice && <div role="status" className="erasure-notice">{notice}</div>}
                </section>
                <section className="erasure-panel" aria-labelledby="case-list-title">
                    <div className="erasure-panel-heading">
                        <h2 id="case-list-title">История заявок</h2>
                        <button type="button" className="erasure-secondary"
                                disabled={pending || loading} onClick={() => void reload()}>
                            Обновить
                        </button>
                    </div>
                    {!loading && !listError && historyItems.length > 0 && <label className="erasure-history-filter">
                        Показывать
                        <select value={listFilter} onChange={event => setListFilter(event.target.value as
                            'ALL' | CaseView['state'])}>
                            <option value="ALL">Все заявки ({historyItems.length})</option>
                            <option value="DRAFT">Черновики</option>
                            <option value="SUBMITTED">Зарегистрированные</option>
                            <option value="WITHDRAWN">Отозванные</option>
                        </select>
                    </label>}
                    {loading ? <LoadingState message="Загружаем заявки..."/>
                        : listError ? <div role="alert" className="erasure-error">{listError}</div>
                            : historyItems.length === 0 ? <EmptyState message="Заявок пока нет."/>
                                : shownItems.length === 0 ? <EmptyState message="По выбранному фильтру заявок нет."/>
                                    : <ul className="erasure-list">{shownItems.map(item => (
                                        <li key={item.requestId}>
                                            <div className="erasure-case-head">
                                                <strong>{item.resourceType === 'CHAT'
                                                    ? [...chats, ...uniqueArchived].find(chat => chat.id === item.resourceId)?.title || 'Содержимое чата'
                                                    : TYPES[item.resourceType]?.title ?? item.resourceType}</strong>
                                                <span
                                                    className={`erasure-state erasure-state--${item.state.toLowerCase()}`}>
                                            {STATE_LABELS[item.state]}</span>
                                            </div>
                                            <small>Заявка № {item.requestId.slice(0, 8)} ·
                                                Создана: {new Date(item.createdAt).toLocaleString('ru-RU', {dateStyle: 'medium', timeStyle: 'short'})}</small>
                                            <details className="erasure-case-identifiers">
                                                <summary>Подробнее</summary>
                                                <small>Номер заявки: {item.requestId}</small>
                                                <small>Объект: {item.resourceId}</small>
                                            </details>
                                            <div className="erasure-actions">
                                                {item.state === 'SUBMITTED' && reviewEnabled === true &&
                                                    <WorkspaceLink className="erasure-history-link"
                                                                   to={`/my/erasure-requests/${item.requestId}`}>История
                                                        рассмотрения</WorkspaceLink>}
                                                {item.state === 'DRAFT' && item.requestId !== draft?.requestId && (
                                                    <button type="button" disabled={!canApply}
                                                            onClick={() => void run(() => submit(item))}>Подать заявку</button>
                                                )}
                                                {item.state !== 'WITHDRAWN' && (
                                                    <button type="button" className="erasure-secondary"
                                                            disabled={pending}
                                                            onClick={() => setWithdrawal(item)}>Отозвать заявку</button>
                                                )}
                                            </div>
                                        </li>
                                    ))}</ul>}
                </section>
            </div>
            {withdrawal && <ConfirmDialog
                title="Отозвать заявку?"
                message={`Заявка № ${withdrawal.requestId.slice(0, 8)} останется в истории со статусом «Отозвана». Отменить отзыв нельзя. Данные останутся без изменений.`}
                confirmText="Отозвать заявку"
                loading={pending}
                onCancel={() => setWithdrawal(null)}
                onConfirm={() => run(async () => {
                    setWithdrawal(null)
                    const result = await withdrawCase(withdrawal)
                    if (result.requestId !== withdrawal.requestId || result.state !== 'WITHDRAWN') {
                        await reload()
                        throw new Error('Не удалось подтвердить отзыв. Проверьте статус в истории заявок.')
                    }
                    if (draftId === withdrawal.requestId) setDraftId(null)
                    setListFilter('ALL')
                    await reload()
                    setNotice('Заявка отозвана.')
                })}
            />}
        </section>
    )
}
