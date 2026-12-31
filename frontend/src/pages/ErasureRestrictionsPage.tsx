// frontend/src/pages/ErasureRestrictionsPage.tsx
import { Link } from 'react-router-dom'
import { useLifecycleSearchParams } from '../shared/ui/useLifecycleSearchParams'
import { resources } from '../features/erasure/api/executionLog'
import { restrictions } from '../features/erasure/api/lifecycle'
import { LifecyclePager, LifecyclePanel } from '../features/erasure/ui/LifecyclePanel'

export default function ErasureRestrictionsPage() {
    const [params, setParams] = useLifecycleSearchParams()
    const requested = params.get('resource') ?? ''
    const resource = Object.hasOwn(resources, requested) ? requested : 'ALL'
    const raw = Number(params.get('page'))
    const page = Number.isSafeInteger(raw) && raw >= 0 && raw <= 10000 ? raw : 0
    const query = new URLSearchParams({ resource, page: String(page) }).toString()
    return <LifecyclePanel title="Ограничения удаления" load={restrictions} query={query}
        description="Здесь видны действующие запреты на удаление чатов и операции, остановленные правилами хранения. Один чат может встречаться дважды."
        tools={<div className="lc-tools"><label>Объект
            <select value={resource} onChange={e => setParams({ resource: e.target.value })}>
                <option value="ALL">Все объекты</option>
                {Object.entries(resources).map(([code, label]) => <option key={code} value={code}>{label}</option>)}
            </select></label>
            <Link to={'/admin/erasure/executions?state=BLOCKED_BY_RETENTION&resource=' + resource}>Операции в журнале</Link>
        </div>}>
        {(data, cap) => <>
            <div className="er2-card">
                {!data.items.length ? <p role="status">По выбранным условиям ограничений не найдено.</p> :
                    <div className="er2-table-wrap"><table className="er2-table">
                        <thead><tr><th scope="col">Объект</th>{cap.platform && <th scope="col">Организация</th>}
                            <th scope="col">Ограничение и номер записи</th><th scope="col">Дата записи</th></tr></thead>
                        <tbody>{data.items.map(item => <tr key={item.key}>
                            <td data-label="Объект">{resources[item.resource]}</td>{cap.platform && <td data-label="Организация">{item.organization}</td>}
                            <td data-label="Ограничение и номер записи">{item.kind === 'CHAT_HOLD' ? 'Запрет на удаление чата' : 'Операция остановлена'}
                                <small>{item.restrictionId}</small></td>
                            <td data-label="Дата записи">{new Date(item.updatedAt).toLocaleString('ru-RU')}</td>
                        </tr>)}</tbody>
                    </table></div>}
                <LifecyclePager page={page} hasNext={data.hasNext} go={value => setParams({ resource, page: String(value) })}/>
            </div>
            <section className="lc-note">
                <h2>Юридические удержания заявок</h2>
                <p>Эти удержания блокируют решение по заявке. Их снятие не отменяет правила хранения данных.</p>
                <div className="lc-links">
                    {cap.platform && <Link to="/admin/erasure/registry?state=HELD">Все удержания в реестре</Link>}
                    {cap.reviewQueue && <Link to="/admin/erasure/requests?state=HELD">Удержания в своей организации</Link>}
                    <Link to="/admin/erasure/permissions">Проверить полномочия</Link>
                </div>
            </section>
        </>}
    </LifecyclePanel>
}
