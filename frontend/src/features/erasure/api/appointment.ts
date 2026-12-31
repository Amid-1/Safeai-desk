// frontend/src/features/erasure/api/appointment.ts
import { apiRequest } from '../../../shared/api/http'
import { contractError, expectBoolean, expectInstant, expectNonNegativeInteger, expectRecord,
    expectString, expectUuid } from '../../../shared/api/runtime'

export async function appointment(organization: string, recipient: string, kind: 'REVIEW' | 'LEGAL',
    operation: 'GRANT' | 'REVOKE' | 'READ', version: number) {
    const json = { organization: expectUuid(organization.trim(), 'organization'),
        recipient: expectUuid(recipient.trim(), 'recipient'), kind, operation, version }
    const row = expectRecord(await apiRequest('/api/admin/erasure/permissions/appointment',
        { method: 'POST', json }), 'appointment')
    const active = expectBoolean(row.active, 'active')
    const revision = expectNonNegativeInteger(row.version, 'version')
    if (!Array.isArray(row.events) || row.events.length > 20 ||
        (operation !== 'READ' && (active !== (operation === 'GRANT') || revision <= version))) {
        throw contractError('Проверьте состояние назначения.')
    }
    const events = row.events.map((value: unknown) => {
        const event = expectRecord(value, 'event')
        return { at: expectInstant(event.at, 'at'), actor: expectUuid(event.actor, 'actor'),
            enabled: expectBoolean(event.enabled, 'enabled') }
    })
    return { company: expectString(row.company, 'company'), employee: expectString(row.employee, 'employee'),
        active, version: revision, events }
}
