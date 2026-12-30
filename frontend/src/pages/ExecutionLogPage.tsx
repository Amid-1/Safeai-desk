// frontend/src/pages/ExecutionLogPage.tsx
import { useEffect, useState } from 'react'
import { Link, useOutletContext } from 'react-router-dom'
import { executions, resources, states } from '../features/erasure/api/executionLog'
import type { Capabilities } from '../features/erasure/api/workspaceApi'
import '../features/erasure/review/ErasureReview.css'

export default function ExecutionLogPage() {
    const { capabilities: cap, failed, loading } = useOutletContext<{
        capabilities: Capabilities | null; failed: boolean; loading: boolean
    }>()
    if (loading) return <p role="status">Проверяем доступ…</p>
    if (failed || (!cap?.platform && !cap?.tenantRegistry)) return <p role="alert">Нет подтверждённого доступа к журналу.</p>
    const scope = cap.platform ? 'PLATFORM' : 'TENANT'
    return <Log key={scope} scope={scope}/>
}

function Log({ scope }: { scope: 'TENANT' | 'PLATFORM' }) {
    const [resource, setResource] = useState('ALL')
    const [state, setState] = useState('ALL')
    const [page, setPage] = useState(0)
    const [revision, refresh] = useState(0)
    const query = new URLSearchParams({resource, state, page: String(page)}).toString()
    return <section className="er2-page page execution-log">
        <header className="er2-heading er2-heading--row"><h1>Журнал исполнения</h1>
            <button className="er2-action" onClick={() => refresh(n => n + 1)}>Обновить</button></header>
        <p>Последнее состояние каждой операции удаления. Регистрация и согласование заявок показаны отдельно.</p>
        <div className="execution-tools">
            <label>Объект<select value={resource} onChange={e => { setResource(e.target.value); setPage(0) }}>
                <option value="ALL">Все объекты</option>
                {Object.entries(resources).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
            </select></label>
            <label>Состояние<select value={state} onChange={e => { setState(e.target.value); setPage(0) }}>
                <option value="ALL">Все операции</option>
                <option value="ACTIVE">В работе</option>
                <option value="BLOCKED_BY_RETENTION">Заблокировано хранением</option>
                <option value="NEEDS_REVIEW">Требует проверки</option>
                <option value="DONE">Завершено</option>
                <option value="CANCELLED">Отменено</option>
            </select></label>
            {scope === 'PLATFORM' && <Link to="/admin/retention">Политика хранения →</Link>}
        </div>
        {state === 'BLOCKED_BY_RETENTION' && <p role="note">Операцию остановили правила хранения. Согласование заявки не снимает ограничение.</p>}
        <Rows key={query + ':' + revision} query={query} scope={scope} next={() => setPage(page + 1)}/>
        {page > 0 && <button className="er2-action" onClick={() => setPage(page - 1)}>Назад</button>}
    </section>
}

function Rows({scope, query, next}: {scope: 'TENANT' | 'PLATFORM'; query: string; next: () => void}) {
    const [result, setResult] = useState<Awaited<ReturnType<typeof executions>> | 'error' | null>(null)
    useEffect(() => {
        const controller = new AbortController()
        void executions(scope, query, controller.signal).then(data => {
            if (!controller.signal.aborted) setResult(data)
        }).catch(() => { if (!controller.signal.aborted) setResult('error') })
        return () => controller.abort()
    }, [scope, query])
    if (!result) return <p role="status">Загружаем операции…</p>
    if (result === 'error') return <p role="alert">Не удалось загрузить журнал. Обновите данные.</p>
    if (!result.items.length) return <p role="status">Нет операций по выбранным условиям.</p>
    return <><div className="er2-table-wrap"><table className="er2-table">
        <thead><tr><th>Объект и номер операции</th>{scope === 'PLATFORM' && <th>Организация</th>}
            <th>Состояние</th><th>Попытки</th><th>Обновлено</th><th>Завершено</th></tr></thead>
        <tbody>{result.items.map(row => <tr key={row.resource + row.operationId}>
            <td>{resources[row.resource]}<small>{row.operationId}</small></td>
            {scope === 'PLATFORM' && <td>{row.organization}</td>}
            <td><span data-state={row.state}>{states[row.state]}</span></td>
            <td>{row.attempts}</td><td>{row.updated}</td><td>{row.completed ?? '—'}</td>
        </tr>)}</tbody></table></div>
        {result.hasNext && <button className="er2-action" onClick={next}>Далее</button>}</>
}
