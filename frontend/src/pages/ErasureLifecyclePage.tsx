// frontend/src/pages/ErasureLifecyclePage.tsx
import { Link, useSearchParams } from 'react-router-dom'
import { stages, summary, type intakeTypes } from '../features/erasure/api/lifecycle'
import type { Scope } from '../features/erasure/api/executionLog'
import { LifecyclePanel } from '../features/erasure/ui/LifecyclePanel'
import DataManagementIcon, { type DataIconName } from '../shared/ui/DataManagementIcon'

type Kind = typeof intakeTypes[number] | 'MESSAGE' | 'MODEL'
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
        target: 'Настройки подключения и доступа к моделям находятся в каталоге моделей.',
        limit: 'Отключение модели не удаляет историю запросов или данные провайдера. Общий реестр и журнал удаления моделей не поддерживают.' },
    USER_ACCOUNT: { label: 'Пользователи', icon: 'users',
        target: 'Пользователь подаёт заявку на удаление своей учётной записи. Для окончательного удаления есть отдельная процедура в разделе «Пользователи».',
        limit: 'Нужно отключить запись, отозвать сеансы, дождаться окончания срока хранения и проверить связи. Защищённые записи удалить нельзя.' },
    ORGANIZATION: { label: 'Организации', icon: 'building',
        target: 'Администратор может подать заявку на закрытие своей организации. Организация платформы исключена.',
        limit: 'Отключение доступа сохраняет историю. Автоматическое удаление всех связанных данных по заявке недоступно.' },
}

function load(scope: Scope, _query: string, signal: AbortSignal) {
    return summary(scope, signal)
}

export default function ErasureLifecyclePage() {
    const [params, setParams] = useSearchParams()
    const requested = params.get('type') ?? ''
    const selected = Object.hasOwn(catalogue, requested) ? requested as Kind : 'CHAT'
    const detail = catalogue[selected]
    return <LifecyclePanel title="Управление удалением" load={load} query=""
        description="Выберите тип данных, чтобы проверить заявки, ограничения и ход операций. Согласование заявки само по себе не запускает удаление.">
        {(rows, cap) => {
            const item = rows.find(row => row.type === selected)
            const log = item?.log
            const registry = cap.platform ? 'registry' : 'intake'
            return <div className="lc-grid">
                <div className="lc-kinds" role="group" aria-label="Тип данных">
                    {Object.entries(catalogue).map(([code, value]) =>
                        <button key={code} type="button" aria-pressed={selected === code}
                            onClick={() => setParams({type: code})}>
                            <DataManagementIcon name={value.icon}/>{value.label}<DataManagementIcon name="chevron"/>
                        </button>)}
                </div>
                <section className="er2-card lc-detail" aria-live="polite">
                    <h2>{detail.label}</h2><p>{detail.target}</p>
                    {item && <div className="lc-links">
                        <Link to={`/admin/erasure/${registry}?resource=${item.type}`}>Заявки в реестре · {item.requests}</Link>
                        {cap.reviewQueue && <Link to={'/admin/erasure/requests?resource=' + item.type}>Согласования в своей организации</Link>}
                    </div>}
                    {log && <>
                        <h3>Операции удаления</h3>
                        <div className="lc-totals">
                            {Object.entries(stages).map(([key, [title, state]]) => {
                                if (state === 'CANCELLED' && log.resource !== 'CHAT') return null
                                const count = log.totals[key as keyof typeof log.totals]
                                return <Link key={key} to={`/admin/erasure/executions?resource=${log.resource}&state=${state}`}>
                                    <span>{title}</span>
                                    <strong>{count.toLocaleString('ru-RU')}</strong>
                                </Link>
                            })}
                        </div>
                        <div className="lc-links">
                            <Link to={'/admin/erasure/restrictions?resource=' + log.resource}>Ограничения</Link>
                            <Link to={'/admin/erasure/receipts?resource=' + log.resource}>Подтверждения</Link>
                            {cap.platform && <Link to="/admin/retention">Политика хранения</Link>}
                        </div>
                    </>}
                    <p className="lc-note">{detail.limit}</p>
                    <div className="lc-links">
                        {selected === 'MODEL' && <Link to="/admin/models">Открыть каталог моделей</Link>}
                        {selected === 'USER_ACCOUNT' && <Link to="/admin/users">Открыть список пользователей</Link>}
                        {selected === 'ORGANIZATION' && cap.platform && <Link to="/admin/organizations">Открыть организации</Link>}
                        {selected === 'MESSAGE' && !cap.platform && <Link to="/chat">Мои чаты</Link>}
                        {item && cap.personalRequests && !cap.platform && <Link to="/my/erasure-requests">Мои заявки на удаление</Link>}
                    </div>
                </section>
            </div>
        }}
    </LifecyclePanel>
}
