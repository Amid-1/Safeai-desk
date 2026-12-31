// frontend/src/app/DataManagementLayout.tsx
import { useContext, useEffect, useRef } from 'react'
import { WorkspaceReturn } from '../shared/ui/WorkspaceReturn'
import { safeReturn } from '../shared/ui/workspaceReturnPolicy'
import { NavLink, Outlet, useLocation } from 'react-router-dom'
import { useAuth } from '../features/auth/state/useAuth'
import { useWorkspaceCapabilities } from '../features/erasure/api/useWorkspaceCapabilities'
import { ErasureCountsContext } from '../shared/ui/erasureEntryContext'
import DataManagementIcon from '../shared/ui/DataManagementIcon'
import './DataManagementLayout.css'

export default function DataManagementLayout() {
    const counts = useContext(ErasureCountsContext)
    const { currentUser } = useAuth()
    const location = useLocation()
    const platform = currentUser?.roles.includes('SUPER_ADMIN') === true
    const tenantAdmin = !platform && currentUser?.roles.includes('ADMIN') === true
    const context = [currentUser?.id, currentUser?.organizationId,
        currentUser?.roles.slice().sort().join(',')].join(':')
    const { capabilities, failed, loading, retry } = useWorkspaceCapabilities(context + ':' + location.pathname)
    const registry = capabilities?.platform || capabilities?.tenantRegistry
    const reviewing = location.pathname.startsWith('/admin/erasure/requests')
    const scope = capabilities?.platform && !reviewing ? 'Все организации'
        : reviewing && platform ? 'Организация платформы' : 'Ваша организация'
    const layout = useRef<HTMLDivElement>(null)
    useEffect(() => {
        const bar = document.querySelector('.topbar')
        if (!bar || typeof ResizeObserver === 'undefined') return
        const measure = () => layout.current?.style.setProperty('--workspace-top', `${bar.getBoundingClientRect().height + 12}px`)
        measure(); const observer = new ResizeObserver(measure); observer.observe(bar)
        return () => observer.disconnect()
    }, [])
    return <div className="data-management-layout" ref={layout}>
        <header className="data-management-header">
            <div className="data-management-title"><DataManagementIcon name="shield"/>Управление данными</div>
            <p className="data-management-scope">{capabilities ? scope : 'Проверка полномочий'}</p>
        </header>
        <div className="data-management-body">
            <nav className="data-management-nav" aria-label="Управление данными">
                {(platform || tenantAdmin || capabilities?.tenantRegistry) && <NavLink end to="/admin/erasure"><DataManagementIcon name="overview"/>Обзор</NavLink>}
                {capabilities?.platform && <NavLink to="/admin/erasure/registry"><DataManagementIcon name="inbox"/>Заявки{counts?.registryCount != null && counts.registryCount > 0 && <span className="erasure-menu-count" title={platform ? "Ожидают рассмотрения или передачи на рассмотрение" : "Зарегистрированные заявки"}>{counts.registryCount}</span>}</NavLink>}
                {!platform && capabilities?.tenantRegistry && <NavLink to="/admin/erasure/intake"><DataManagementIcon name="inbox"/>Заявки{counts?.registryCount != null && counts.registryCount > 0 && <span className="erasure-menu-count" title={platform ? "Ожидают рассмотрения или передачи на рассмотрение" : "Зарегистрированные заявки"}>{counts.registryCount}</span>}</NavLink>}
                {((!capabilities && platform) || (tenantAdmin && !capabilities?.tenantRegistry)) &&
                    <span className="data-management-unavailable" aria-disabled="true"
                        title={capabilities?.requestsEnabled === false ? 'Приём обращений отключён' : 'Доступ к реестру не подтверждён'}>
                        <DataManagementIcon name="inbox"/>Заявки<DataManagementIcon name="lock"/>
                    </span>}
                {capabilities?.reviewQueue && <NavLink to="/admin/erasure/requests"><DataManagementIcon name="review"/>Согласования{counts?.reviewCount != null && counts.reviewCount > 0 && <span className="erasure-menu-count" title="Ожидают решения, кроме собственных заявок">{counts.reviewCount}</span>}</NavLink>}
                {registry && <>
                    <span className="dm-group">Исполнение</span>
                    <NavLink to="/admin/erasure/lifecycle"><DataManagementIcon name="trash"/>Управление удалением</NavLink>
                    <NavLink to="/admin/erasure/executions"><DataManagementIcon name="history"/>Журнал исполнения</NavLink>
                    <NavLink to="/admin/erasure/receipts"><DataManagementIcon name="receipt"/>Подтверждения удаления</NavLink>
                    <span className="dm-group">Контроль</span>
                    {capabilities?.platform && <NavLink to="/admin/retention"><DataManagementIcon name="database"/>Политика хранения</NavLink>}
                    <NavLink to="/admin/erasure/restrictions"><DataManagementIcon name="lock"/>Ограничения удаления</NavLink>
                    <NavLink to="/admin/erasure/permissions"><DataManagementIcon name="users"/>Полномочия сотрудников</NavLink>
                </>}
                {(capabilities?.platform || capabilities?.reviewQueue) &&
                    <NavLink to="/admin/erasure/history"><DataManagementIcon name="files"/>История изменений</NavLink>}
                {!capabilities && platform && <span className="data-management-unavailable" aria-disabled="true"><DataManagementIcon name="history"/>История изменений</span>}
                {failed && <div className="data-management-access-error" role="status">Не удалось проверить доступ.<button type="button" onClick={retry}>Повторить</button></div>}
                {loading && <small role="status">Проверяем доступ…</small>}
            </nav>
            <div className="data-management-main" key={context}>
                {location.pathname !== '/admin/erasure/lifecycle' &&
                    safeReturn(location.state)?.to.split('?')[0] === '/admin/erasure/lifecycle' && <WorkspaceReturn/>}
                <Outlet context={{ capabilities, failed, loading, currentUser }} />
            </div>
        </div>
    </div>
}
