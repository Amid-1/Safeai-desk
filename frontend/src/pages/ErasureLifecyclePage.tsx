// frontend/src/pages/ErasureLifecyclePage.tsx
import { lazy, Suspense } from 'react'
import { WorkspaceLink } from '../shared/ui/WorkspaceReturn'
import { safeReturn } from '../shared/ui/workspaceReturnPolicy'
import type { AuthUser } from '../features/auth/api/authApi'
import { ErasureRequestsWorkspace } from '../features/erasure/ui/ErasureRequestsWorkspace'
import { Link, useLocation, useOutletContext, useSearchParams } from 'react-router-dom'
import { stages, summary, type intakeTypes } from '../features/erasure/api/lifecycle'
import type { Scope } from '../features/erasure/api/executionLog'
import { LifecyclePanel } from '../features/erasure/ui/LifecyclePanel'
import DataManagementIcon, { type DataIconName } from '../shared/ui/DataManagementIcon'

import './ErasureNavigation.css'

const MessageSelection = lazy(() => import('../features/erasure/ui/MessageSelection'))
const Users = lazy(() => import('./AdminUsersPage'))
const Models = lazy(() => import('./AdminModelsPage'))
const Organizations = lazy(() => import('./AdminOrganizationsPage'))
const root = '/admin/erasure/lifecycle'

type Kind = typeof intakeTypes[number] | 'MESSAGE' | 'MODEL' | 'EMPLOYEE'
type Description = { label: string; icon: DataIconName; target: string; limit: string }

const catalogue: Record<Kind, Description> = {
    CHAT: { label: 'Чаты', icon: 'message',
        target: 'Владелец может запросить удаление содержимого своего чата. Архивирование сохраняет переписку.',
        limit: 'Самостоятельное удаление из архива требует отдельной проверки и подтверждения. Сведения для аудита и учёта расходов могут сохраняться.' },
    MESSAGE: { label: 'Отдельные сообщения', icon: 'files',
        target: 'Если функция включена, владелец активного чата может подать или отозвать заявку рядом со своим сообщением или ответом SafeAI.',
        limit: 'Статус виден владельцу в чате. Эти заявки хранятся отдельно и не попадают в общий реестр. Исполнение отключено.' },
    KNOWLEDGE_DOCUMENT: { label: 'Документы', icon: 'files',
        target: 'Заявку может подать автор документа, владелец базы знаний или администратор организации.',
        limit: 'Удаление отдельного документа и удаление базы учитываются раздельно. Проверьте запреты на удаление и итог операции.' },
    KNOWLEDGE_BASE: { label: 'Базы знаний', icon: 'database',
        target: 'Владелец базы или администратор организации может запросить удаление всей базы с документами.',
        limit: 'Обработка базы зависит от удаления входящих в неё документов. Проверяйте оба вида операций.' },
    MODEL: { label: 'Модели', icon: 'overview',
        target: 'В каталоге можно проверить версии моделей и правила доступа.',
        limit: 'Архивация и удаление моделей пока недоступны. Изменение доступа не удаляет историю запросов и данные у провайдера.' },
    USER_ACCOUNT: { label: 'Моя учётная запись', icon: 'users',
        target: 'Проверьте свои чаты и базы знаний перед подачей личной заявки.',
        limit: 'Единственному администратору сначала нужен преемник. Подача заявки не закрывает доступ автоматически.' },
    EMPLOYEE: { label: 'Пользователи', icon: 'users',
        target: 'Выберите сотрудника в списке, чтобы проверить его роль и управлять доступом в пределах своих полномочий.',
        limit: 'Личную заявку сотрудник подаёт сам. Передача владения требует отдельного согласования. Окончательное удаление доступно только суперадминистратору после проверок.' },
    ORGANIZATION: { label: 'Организации', icon: 'building',
        target: 'Администратор может подать заявку на закрытие своей организации. Организация платформы исключена.',
        limit: 'Отключение доступа сохраняет историю. Автоматическое удаление всех связанных данных по заявке недоступно.' },
}

function load(scope: Scope, _query: string, signal: AbortSignal) {
    return summary(scope, signal)
}

export default function ErasureLifecyclePage() {
    const { currentUser } = useOutletContext<{currentUser?: AuthUser}>() ?? {}
    const location = useLocation()
    const [params, setParams] = useSearchParams()
    const requested = params.get('type') ?? ''
    const kind = Object.hasOwn(catalogue, requested) ? requested as Kind : 'CHAT'

    return <LifecyclePanel compact={params.has('view')} title="Управление удалением" load={load} query=""
        description="Выберите тип данных, чтобы проверить заявки, ограничения и ход операций. Согласование заявки само по себе не запускает удаление.">
        {(rows, cap) => {
            const personal = !cap.platform && cap.personalRequests && cap.tenantRegistry
            const selected = kind === 'USER_ACCOUNT' && !personal && !params.has('view') ? 'EMPLOYEE' : kind
            const detail = catalogue[selected]
            const category = root + '?type=' + selected
            const item = rows.find(row => row.type === selected)
            const view = params.get('view')
            const tenant = currentUser?.enabled && currentUser.roles.includes('ADMIN')
                && !currentUser.roles.includes('SUPER_ADMIN') && cap.tenantRegistry && !cap.platform
            const platform = currentUser?.enabled && currentUser.roles.includes('SUPER_ADMIN') && cap.platform
            const canRequest = tenant && personal && cap.requestsEnabled && item
            const directory = selected === 'EMPLOYEE' || selected === 'MODEL' || (selected === 'ORGANIZATION' && platform)
            const back = safeReturn(location.state)
            const scroll = back?.to === category ? back.scroll : 0
            const crumbs = <nav aria-label="Хлебные крошки" className="lc-crumbs">
                <Link to="/admin/erasure">Управление данными</Link>
                <Link to={root}>Управление удалением</Link>
                {view !== null && <Link replace to={category}>{detail.label}</Link>}
                <span aria-current="page">{view === null ? detail.label :
                    view === 'request' ? 'Новая заявка' : view === 'directory' ? 'Каталог' : 'Недоступно'}</span>
            </nav>
            if (view !== null) {
                const exact = requested === selected && params.getAll('type').length === 1 && params.getAll('view').length === 1
                const denied = <p role="alert">Действие недоступно. Проверьте раздел, права доступа и состояние приёма заявок.</p>
                const content = () => {
                    if (!exact || !currentUser) return denied
                    if (view === 'request' && selected === 'MESSAGE' && tenant && personal)
                        return <MessageSelection/>
                    if (view === 'request' && canRequest)
                        return <ErasureRequestsWorkspace user={currentUser} fixedType={item.type}/>
                    if (view !== 'directory' || !(tenant || platform)) return denied
                    if (selected === 'EMPLOYEE') return <Users currentUser={currentUser}/>
                    if (selected === 'MODEL') return <Models/>
                    if (selected === 'ORGANIZATION' && platform) return <Organizations/>
                    return denied
                }
                return <div className="lc-work">
                    {crumbs}
                    <Link replace className="lc-back" to={category} state={{restoreWorkspaceScroll:scroll}}>← Назад к выбору данных</Link>
                    <Suspense fallback={<p role="status">Загружаем раздел…</p>}>{content()}</Suspense>
                </div>
            }
            const log = item?.log
            const registry = cap.platform ? 'registry' : 'intake'
            return <>{crumbs}<div className="lc-grid">
                <div className="lc-kinds" role="group" aria-label="Тип данных">
                    {Object.entries(catalogue).filter(([code]) => code !== 'USER_ACCOUNT' || personal).map(([code, value]) =>
                        <button key={code} type="button" aria-pressed={selected === code}
                            onClick={() => setParams({type: code})}>
                            <DataManagementIcon name={value.icon}/>{value.label}<DataManagementIcon name="chevron"/>
                        </button>)}
                </div>
                <section className="er2-card lc-detail" aria-live="polite">
                    <h2>{detail.label}</h2><p>{detail.target}</p>
                    {item && <div className="lc-links">
                        <WorkspaceLink to={`/admin/erasure/${registry}?resource=${item.type}`}>Заявки в реестре · {item.requests}</WorkspaceLink>
                        {cap.reviewQueue && <WorkspaceLink to={'/admin/erasure/requests?resource=' + item.type}>Согласования в своей организации</WorkspaceLink>}
                    </div>}
                    {log && <>
                        <h3>Операции удаления</h3>
                        <div className="lc-totals">
                            {Object.entries(stages).map(([key, [title, state]]) => {
                                if (state === 'CANCELLED' && log.resource !== 'CHAT') return null
                                const count = log.totals[key as keyof typeof log.totals]
                                return <WorkspaceLink key={key} to={`/admin/erasure/executions?resource=${log.resource}&state=${state}`}>
                                    <span>{title}</span>
                                    <strong>{count.toLocaleString('ru-RU')}</strong>
                                </WorkspaceLink>
                            })}
                        </div>
                        <div className="lc-links">
                            <WorkspaceLink to={'/admin/erasure/restrictions?resource=' + log.resource}>Ограничения</WorkspaceLink>
                            <WorkspaceLink to={'/admin/erasure/receipts?resource=' + log.resource}>Подтверждения</WorkspaceLink>
                            {cap.platform && <WorkspaceLink to="/admin/retention">Политика хранения</WorkspaceLink>}
                        </div>
                    </>}
                    <p className="lc-note">{detail.limit}</p>
                    <div className="lc-links">
                        {directory && (tenant || platform) && <WorkspaceLink className="lc-primary"
                            to={category + '&view=directory' + (selected === 'MODEL' ? '&section=catalog' : '')}>
                            {selected === 'MODEL' ? 'Открыть каталог моделей' : selected === 'EMPLOYEE'
                                ? 'Выбрать сотрудника' : 'Открыть организации'}
                        </WorkspaceLink>}
                        {selected === 'MESSAGE' && tenant && personal && <WorkspaceLink className="lc-primary" to={category + '&view=request'}>Выбрать сообщение в чате</WorkspaceLink>}
                        {canRequest && <WorkspaceLink className="lc-primary" to={category + '&view=request'}>
                            {selected === 'ORGANIZATION' ? 'Заявка на закрытие организации' :
                                selected === 'USER_ACCOUNT' ? 'Заявка на удаление моей учётной записи' : 'Создать заявку'}
                        </WorkspaceLink>}
                        {item && !canRequest && !directory && <span>{personal && !cap.requestsEnabled
                            ? 'Приём заявок отключён.' : 'Подача личной заявки для этой роли недоступна.'}</span>}
                    </div>
                </section>
            </div></>
        }}
    </LifecyclePanel>
}
