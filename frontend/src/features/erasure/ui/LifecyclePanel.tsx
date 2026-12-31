// frontend/src/features/erasure/ui/LifecyclePanel.tsx
import { useEffect, useState, type ReactNode } from 'react'
import { useOutletContext } from 'react-router-dom'
import DataManagementIcon from '../../../shared/ui/DataManagementIcon'
import type { Scope } from '../api/executionLog'
import type { Capabilities } from '../api/workspaceApi'
import '../review/ErasureReview.css'
import './LifecyclePanel.css'

type Access = { capabilities: Capabilities | null; loading: boolean; failed: boolean }
type Props<T> = {
    title: string
    description: ReactNode
    query: string
    compact?: boolean
    tools?: ReactNode
    load: (scope: Scope, query: string, signal: AbortSignal) => Promise<T>
    children: (data: T, cap: Capabilities) => ReactNode
}

function Results<T>({ cap, load, query, children }: Pick<Props<T>, 'load' | 'query' | 'children'> & {cap: Capabilities}) {
    const [result, setResult] = useState<{ data: T } | 'failed' | null>(null)
    const scope = cap.platform ? 'PLATFORM' : 'TENANT'
    useEffect(() => {
        const ac = new AbortController()
        void load(scope, query, ac.signal).then(data => {
            if (!ac.signal.aborted) setResult({ data })
        }).catch(() => { if (!ac.signal.aborted) setResult('failed') })
        return () => ac.abort()
    }, [scope, query, load])
    if (!result) return <p role="status">Загружаем данные…</p>
    if (result === 'failed') return <p role="alert">Не удалось получить данные. Обновите страницу или проверьте доступ.</p>
    return children(result.data, cap)
}

export function LifecyclePanel<T>({ title, description, compact, tools, load, query, children }: Props<T>) {
    const access = useOutletContext<Access | null>()
    const cap = access?.capabilities
    const [revision, refresh] = useState(0)
    if (access?.loading) return <p role="status">Проверяем доступ…</p>
    if (!cap || access?.failed || !(cap.platform || cap.tenantRegistry)) {
        return <p role="alert">Доступ к разделу «{title}» не подтверждён.</p>
    }
    const key = JSON.stringify([cap.platform, cap.reviewQueue, cap.approvalsEnabled, query, revision])
    return <section className="er2-page page lc">
        {!compact && <>
        <header className="er2-heading er2-heading--row">
            <h1>{title}</h1>
            <button type="button" className="er2-action" onClick={() => refresh(value => value + 1)}>
                <DataManagementIcon name="refresh"/>Обновить
            </button>
        </header>
        <p className="lc-intro">{description}</p>
        </>}
        {tools}
        <Results key={key} cap={cap} query={query} load={load}>{children}</Results>
    </section>
}

export function LifecyclePager({ page, hasNext, go }: {page: number; hasNext: boolean; go: (page: number) => void}) {
    if (!page && !hasNext) return null
    return <nav className="lc-pager" aria-label="Страницы">
        <button type="button" className="er2-action" disabled={!page} onClick={() => go(page - 1)}>Назад</button>
        <span>Страница {page + 1}</span>
        <button type="button" className="er2-action" disabled={!hasNext || page >= 10000}
            onClick={() => go(page + 1)}>Далее</button>
    </nav>
}
