// frontend/src/features/erasure/execution/ExecutionWorkspace.tsx
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { useLifecycleSearchParams } from '../../../shared/ui/useLifecycleSearchParams'
import { expectUuid } from '../../../shared/api/runtime'
import { LifecyclePager, LifecyclePanel } from '../ui/LifecyclePanel'
import { executions, filters, receipts, resources, states } from '../api/executionLog'
import { localEvents } from '../api/lifecycle'
import ReceiptTable from './ReceiptTable'
import './ExecutionWorkspace.css'

function readFilters(params: URLSearchParams, isReceipt: boolean) {
    const resource = params.get('resource') ?? 'ALL'
    const state = params.get('state') ?? 'ALL'
    const page = params.get('page') ?? '0'
    if ((resource !== 'ALL' && !Object.hasOwn(resources, resource)) ||
        !Object.hasOwn(filters, state) || !/^\d{1,5}$/.test(page) || Number(page) > 10000) return null
    if ((isReceipt && params.has('state')) || (!isReceipt && params.has('operationId'))) return null
    if (['resource', 'state', 'page', 'operationId'].some(key => params.getAll(key).length > 1)) return null
    let operationId = ''
    if (params.has('operationId')) {
        try {
            operationId = expectUuid(params.get('operationId'), 'operationId')
        } catch { return null }
    }
    return { resource, state, page: Number(page), operationId }
}

function FindReceipt({ submit }: { submit: (id: string) => void }) {
    const [error, setError] = useState(false)
    return <form className="execution-search" onSubmit={event => {
        event.preventDefault()
        const value = new FormData(event.currentTarget).get('operationId')
        try {
            submit(expectUuid(typeof value === 'string' ? value.trim() : value, 'operationId'))
        } catch { setError(true) }
    }}>
        <label>Номер операции
            <input name="operationId" type="search" autoComplete="off" maxLength={60}
                aria-invalid={error} placeholder="Полный номер из журнала"
                onChange={() => setError(false)}/>
        </label>
        <button type="submit" className="er2-action">Найти</button>
        {error && <span role="alert">Укажите полный номер операции из журнала, включая дефисы.</span>}
    </form>
}

export default function ExecutionWorkspace({ view }: { view: 'receipts' | 'executions' }) {
    const [params, setParams] = useLifecycleSearchParams()
    const isReceipt = view === 'receipts'
    if (!isReceipt && params.has('local')) return <LocalEvents params={params}/>
    const selected = readFilters(params, isReceipt)
    const reset = <button className="er2-action" onClick={() => setParams({})}>Сбросить фильтры</button>
    if (!selected) return <div role="alert"><p>Проверьте параметры ссылки или сбросьте фильтры.</p>{reset}</div>
    const { resource, state, page, operationId } = selected
    const query = new URLSearchParams({ resource })
    if (!isReceipt) query.set('state', state)
    if (operationId) query.set('operationId', operationId)
    query.set('page', String(page))
    function change(key: string, value: string) {
        const next = new URLSearchParams(query)
        next.set(key, value)
        if (key !== 'page') next.set('page', '0')
        setParams(next)
    }
    const pickResource = <label>Объект<select value={resource} onChange={e => change('resource', e.target.value)}>
        <option value="ALL">Все объекты</option>
        {Object.entries(resources).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
    </select></label>
    const pager = (hasNext: boolean) => <LifecyclePager page={page} hasNext={hasNext}
        go={n => change('page', String(n))}/>
    if (isReceipt) return <LifecyclePanel title="Подтверждения удаления" query={query.toString()} load={receipts}
        description="Выписки о завершённых операциях в SafeAI Desk. Удаление резервных копий и данных у внешних провайдеров здесь не подтверждается."
        tools={<div className="lc-tools">
            {operationId ? <>
                <span>Операция № {operationId}</span>
                <Link to="/admin/erasure/receipts">Все подтверждения</Link>
            </> : <>
                {pickResource}
                <FindReceipt submit={id => change('operationId', id)}/>
                {(resource !== 'ALL' || page > 0) && reset}
            </>}
            <Link to={'/admin/erasure/executions?state=DONE&resource=' + resource}>Журнал исполнения</Link>
        </div>}>
        {data => <div className="er2-card execution-log">
            {data.items.length ? <ReceiptTable items={data.items}/> :
                <p role="status">{operationId ? 'Для этой операции нет доступного подтверждения.'
                    : 'Нет подтверждений по выбранным условиям.'}</p>}
            {pager(data.hasNext)}
        </div>}
    </LifecyclePanel>

    return <LifecyclePanel title="Журнал исполнения" query={query.toString()} load={executions}
        description="Здесь показаны операции с чатами, документами и базами знаний. Решения и удержания смотрите в истории заявки."
        tools={<div className="lc-tools">
            <LocalLinks/>
            {pickResource}
            <label>Состояние<select value={state} onChange={e => change('state', e.target.value)}>
                {Object.entries(filters).map(([id, name]) => <option key={id} value={id}>{name}</option>)}
            </select></label>
            {(resource !== 'ALL' || state !== 'ALL' || page > 0) && reset}
        </div>}>
        {(data, cap) => <div className="er2-card execution-log">
            {state === 'BLOCKED_BY_RETENTION' && <p role="note">Согласование заявки не снимает ограничение.{' '}
                <Link to={'/admin/erasure/restrictions?resource=' + resource}>Ограничения удаления</Link></p>}
            {data.items.length ? <LogTable items={data.items} platform={cap.platform}/> :
                <p role="status">Нет операций по выбранным условиям.</p>}
            {pager(data.hasNext)}
            {cap.platform && <div className="lc-links"><Link to="/admin/retention">Политика хранения</Link></div>}
        </div>}
    </LifecyclePanel>
}

function LogTable({ items, platform }: { items: Awaited<ReturnType<typeof executions>>['items']; platform: boolean }) {
    return <div className="er2-table-wrap"><table className="er2-table">
        <thead><tr><th scope="col">Объект и номер операции</th>{platform && <th scope="col">Организация</th>}
            <th scope="col">Состояние</th><th scope="col">Попытки</th><th scope="col">Обновлено</th><th scope="col">Завершено</th></tr></thead>
        <tbody>{items.map(row => <tr key={row.resource + row.operationId}>
            <td data-label="Объект и номер операции">{resources[row.resource]}<small>{row.operationId}</small></td>
            {platform && <td data-label="Организация">{row.organization}</td>}
            <td data-label="Состояние"><span data-state={row.state}>{states[row.state]}</span></td>
            <td data-label="Попытки">{row.attempts}</td><td data-label="Обновлено"><time dateTime={row.updated}>{new Date(row.updated).toLocaleString('ru-RU')}</time></td>
            <td data-label="Завершено">{row.completed ? <>
                <time dateTime={row.completed}>{new Date(row.completed).toLocaleString('ru-RU')}</time>
                <Link className="execution-check"
                    to={'/admin/erasure/receipts?' + new URLSearchParams({resource: row.resource, operationId: row.operationId})}>
                    Проверить подтверждение</Link>
            </> : '—'}</td>
        </tr>)}</tbody></table></div>
}

function LocalLinks() {
    return <nav className="lc-links execution-sections" aria-label="Разделы журнала">
        <Link to="/admin/erasure/executions">Операции удаления</Link>
        <Link to="/admin/erasure/executions?local=MESSAGE">Маскирование сообщений</Link>
        <Link to="/admin/erasure/executions?local=USER_ACCOUNT">Отключение доступа</Link>
    </nav>
}

function LocalEvents({ params }: { params: URLSearchParams }) {
    const [, navigate] = useLifecycleSearchParams()
    const kind = params.get('local')
    const raw = params.get('page') ?? '0'
    if ((kind !== 'MESSAGE' && kind !== 'USER_ACCOUNT') || !/^\d{1,5}$/.test(raw) || Number(raw) > 10000 ||
        [...params.keys()].some(key => !['local', 'page'].includes(key) || params.getAll(key).length !== 1)) {
        return <><p role="alert">Проверьте параметры ссылки.</p><LocalLinks/></>
    }
    const label = kind === 'MESSAGE' ? 'Содержимое сообщения замаскировано' : 'Локальный доступ отключён'
    return <LifecyclePanel title="Журнал исполнения" load={localEvents} tools={<LocalLinks/>}
        query={new URLSearchParams({kind, page: raw}).toString()}
        description={label + '. Эти события не подтверждают полное удаление данных. Для просмотра требуется подключение локального журнала.'}>
        {(data, cap) => <section className="er2-card">
            <h2>{kind === 'MESSAGE' ? 'Маскирование сообщений' : 'Отключение доступа'}</h2>
            {!data.items.length && <p role="status">Нет событий в доступной области.</p>}
            {data.items.map(item => <p key={item.operation}><time dateTime={item.at}>
                {new Date(item.at).toLocaleString('ru-RU')}</time> · {cap.platform && item.company + ' · '}
                {label} · № {item.operation}</p>)}
            <LifecyclePager page={Number(raw)} hasNext={data.hasNext}
                go={n => navigate({ local: kind, page: String(n) })}/>
        </section>}
    </LifecyclePanel>
}
