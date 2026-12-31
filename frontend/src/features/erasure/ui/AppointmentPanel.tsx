// frontend/src/features/erasure/ui/AppointmentPanel.tsx
import { useRef, useState } from 'react'
import ConfirmDialog from '../../../shared/ui/ConfirmDialog'
import { appointment } from '../api/appointment'

export default function AppointmentPanel({ changed }: { changed: () => void }) {
    const [organization, setOrganization] = useState('')
    const [recipient, setRecipient] = useState('')
    const [kind, setKind] = useState<'REVIEW' | 'LEGAL'>('REVIEW')
    const [data, show] = useState<Awaited<ReturnType<typeof appointment>> | null>(null)
    const [confirm, ask] = useState(false)
    const [busy, wait] = useState(false)
    const pending = useRef(false)
    const [saved, setSaved] = useState(false)
    const [notice, notify] = useState('')
    const label = kind === 'REVIEW' ? 'Согласование' : 'Юридические удержания'
    const action = data?.active ? 'Отозвать полномочие' : 'Выдать полномочие'
    function reset() { setSaved(false); show(null); ask(false); notify('') }
    async function run(write: boolean) {
        if (pending.current || (write && !data)) return
        pending.current = true
        setSaved(false)
        wait(true)
        notify('')
        try {
            const result = await appointment(organization, recipient, kind,
                write ? (data?.active ? 'REVOKE' : 'GRANT') : 'READ', data?.version ?? 0)
            show(result)
            if (write) {
                setSaved(true)
                changed()
            }
        } catch {
            show(null)
            notify(write ? 'Изменение не подтверждено. Повторно проверьте назначение перед следующим действием.'
                : 'Проверка недоступна. Проверьте оба UUID, права доступа и подключение управления назначениями.')
        } finally {
            pending.current = false
            ask(false)
            wait(false)
        }
    }
    return <details className="er2-card appointment">
        <summary>Управление назначениями и история изменений</summary>
        <p>Укажите UUID организации и её администратора. Свои полномочия менять нельзя.
            Выберите право для проверки, выдачи или отзыва. Изменение прав не запускает удаление.</p>
        <form className="lc-tools" onSubmit={event => { event.preventDefault(); void run(false) }}>
            <label>UUID организации<input required disabled={busy} value={organization} maxLength={36}
                onChange={e => { reset(); setOrganization(e.target.value) }}/></label>
            <label>UUID сотрудника<input required disabled={busy} value={recipient} maxLength={36}
                onChange={e => { reset(); setRecipient(e.target.value) }}/></label>
            <label>Право сотрудника<select value={kind} disabled={busy}
                onChange={e => { reset(); setKind(e.target.value === 'LEGAL' ? 'LEGAL' : 'REVIEW') }}>
                <option value="REVIEW">Согласование</option><option value="LEGAL">Юридические удержания</option>
            </select></label>
            <button type="submit" disabled={busy} className="er2-action">Проверить назначение</button>
        </form>
        {saved && <p role="status">Назначение обновлено. Изменение записано в журнал.</p>}
        {notice && <p role="alert">{notice}</p>}
        {data && <>
            <h3>{data.employee} · {data.company}</h3>
            <p>{label} · {data.active ? 'Назначено' : 'Не назначено'}</p>
            <button type="button" disabled={busy} className="er2-action" onClick={() => ask(true)}>{action}</button>
            <h3>Последние изменения этого полномочия</h3>
            {data.events.length ? <ol>{data.events.map((item, index) =>
                <li key={index}>{new Date(item.at).toLocaleString('ru-RU')} · {item.enabled ? 'Выдано' : 'Отозвано'}
                    {' · Администратор '}{item.actor}</li>)}</ol> : <p>В журнале назначений пока нет записей.</p>}
            {confirm && <ConfirmDialog title={action + '?'} confirmText={action} danger loading={busy}
                message={`«${label}» · ${data.employee} (${recipient}) · ${data.company} (${organization}). Действие попадёт в журнал.`}
                onCancel={() => ask(false)} onConfirm={() => run(true)}/>}
        </>}
    </details>
}
