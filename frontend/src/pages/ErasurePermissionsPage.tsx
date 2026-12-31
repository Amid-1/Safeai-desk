// frontend/src/pages/ErasurePermissionsPage.tsx
import AppointmentPanel from '../features/erasure/ui/AppointmentPanel'
import { useState } from 'react'
import { Link } from 'react-router-dom'
import { permissions } from '../features/erasure/api/lifecycle'
import { LifecyclePager, LifecyclePanel } from '../features/erasure/ui/LifecyclePanel'

export default function ErasurePermissionsPage() {
    // Employee search may include an email. Keep it out of browser history and return links.
    const [revision, update] = useState(0)
    const [draft, setDraft] = useState('')
    const [query, search] = useState('')
    const [authority, select] = useState('ALL')
    const [page, go] = useState(0)
    const params = new URLSearchParams({ authority, query, page: String(page) })
    return <LifecyclePanel key={revision} title="Полномочия сотрудников" load={permissions} query={params.toString()}
        description="Здесь можно проверить назначения. Право принимать решения и право управлять юридическими удержаниями выдаются отдельно."
        tools={<form className="lc-tools" onSubmit={e => { e.preventDefault(); search(draft.trim()); go(0) }}>
            <label>Поиск<input type="search" maxLength={160} value={draft} onChange={e => setDraft(e.target.value)}/></label>
            <button className="er2-action" type="submit">Найти</button>
            <label>Полномочие<select value={authority} onChange={e => { select(e.target.value); go(0) }}>
                <option value="ALL">Все назначения</option>
                <option value="REVIEW">Согласование</option>
                <option value="LEGAL">Юридические удержания</option>
                <option value="NONE">Без полномочий</option>
            </select></label>
            {(query || authority !== 'ALL') && <button className="er2-action" type="button"
                onClick={() => { search(''); setDraft(''); select('ALL'); go(0) }}>Сбросить</button>}
        </form>}>
        {(data, cap) => <>
            <section className="lc-note">
                <h2>Ваши полномочия</h2>
                {!data.approvalsEnabled ? <p>Рассмотрение отключено для всей системы. Назначенные права сейчас не действуют.</p>
                    : data.reviewer || data.legal ? <>
                        <p>{data.reviewer && 'Вы можете принимать решения. '}{data.legal && 'Вы можете устанавливать и снимать юридические удержания. '}
                            Только в своей организации и по чужим заявкам.</p>
                        {cap.reviewQueue && <Link to="/admin/erasure/requests">Открыть согласования</Link>}
                    </> : <p>Вам доступен просмотр. Решения и юридические удержания недоступны.</p>}
            </section>
            {cap.platform && <AppointmentPanel changed={() => update(n => n + 1)}/>}
            {revision > 0 && <p role="status">Назначение обновлено. Изменение записано в журнал.</p>}
            <section className="er2-card">
                <h2>{cap.platform ? 'Активные организации' : 'Администраторы вашей организации'}</h2>
                <p>{cap.platform
                    ? 'Ищите по названию организации. Показано число активных администраторов с каждым полномочием. У одного человека могут быть оба.'
                    : 'Ищите по имени или почте. В списке только активные администраторы.'}</p>
                {!data.items.length ? <p role="status">Совпадений нет.</p> :
                    <div className="er2-table-wrap"><table className="er2-table">
                        <thead><tr><th scope="col">{cap.platform ? 'Организация' : 'Сотрудник'}</th>
                            {cap.platform && <th scope="col">Администраторы</th>}<th scope="col">Согласование</th><th scope="col">Удержания</th>
                            {cap.platform && <th scope="col">Без полномочий</th>}</tr></thead>
                        <tbody>{data.items.map((item, index) => <tr key={index}>
                            <td data-label={cap.platform ? 'Организация' : 'Сотрудник'}>{item.employee ?? item.organization}</td>
                            {cap.platform && <td data-label="Администраторы">{item.admins}</td>}
                            <td data-label="Согласование">{cap.platform ? item.reviewers : item.reviewers ? 'Да' : 'Нет'}</td>
                            <td data-label="Удержания">{cap.platform ? item.legal : item.legal ? 'Да' : 'Нет'}</td>
                            {cap.platform && <td data-label="Без полномочий">{item.unassigned}</td>}</tr>)}</tbody>
                    </table></div>}
                <LifecyclePager page={page} hasNext={data.hasNext} go={go}/>
            </section>
        </>}
    </LifecyclePanel>
}
