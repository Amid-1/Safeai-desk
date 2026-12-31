// SafeAI-Desk/frontend/src/features/erasure/ui/AccountImpact.tsx
import AccountLifecycle from "./AccountLifecycle"
import {useEffect, useState} from 'react'
import {apiRequest} from '../../../shared/api/http'
import {expectRecord} from '../../../shared/api/runtime'

export function AccountImpact() {
    const [message, setMessage] = useState('Проверяем зависимости учётной записи…')
    useEffect(() => {
        const controller = new AbortController()
        const {signal} = controller
        void apiRequest('/api/erasure/requests/account-impact', {method: 'GET', signal}).then(raw => {
            if (signal.aborted) return
            const d = expectRecord(raw, 'account.impact')
            if (typeof d.lastAdmin !== 'boolean' || d.executionAvailable !== false ||
                ![d.ownedBases, d.chats].every(n => typeof n === 'number' && Number.isSafeInteger(n) && n >= 0)) {
                throw new Error('Некорректный ответ')
            }
            setMessage((d.lastAdmin ? 'Вы единственный активный администратор. Потребуется назначить преемника. ' : '') +
                'Баз знаний в вашем владении — ' + String(d.ownedBases) + '. Чатов — ' + String(d.chats) +
                '. Физическое удаление отключено.')
        }).catch(() => {
            if (!signal.aborted) setMessage('Зависимости проверить не удалось. Удаление отключено.')
        })
        return () => controller.abort()
    }, [])
    return <><p role="status" className="erasure-muted">{message}</p>{import.meta.env.VITE_R6_LAB === "true" && <AccountLifecycle/>}</>
}
