// frontend/src/features/erasure/execution/ReceiptTable.tsx
import { useState } from 'react'
import Modal from '../../../shared/ui/Modal'
import { deliveryLabels, resources, type Receipt } from '../api/executionLog'

const utcDate = new Intl.DateTimeFormat('ru-RU', {
    dateStyle: 'medium', timeStyle: 'medium', timeZone: 'UTC',
})

function ReceiptTime({ value }: { value: string }) {
    return <time dateTime={value}>{utcDate.format(new Date(value))} UTC</time>
}

export default function ReceiptTable({ items }: { items: Receipt[] }) {
    const [selected, select] = useState<Receipt | null>(null)
    return <>
        <div className="er2-table-wrap">
            <table className="er2-table">
                <thead><tr>
                    <th scope="col">Объект и номер операции</th><th scope="col">Организация</th><th scope="col">Завершено</th>
                    <th scope="col">Основание</th><th scope="col">Выписка</th>
                </tr></thead>
                <tbody>{items.map(row => <tr key={row.resource + row.operationId}>
                    <td data-label="Объект и номер операции">{resources[row.resource]}<small>{row.operationId}</small></td>
                    <td data-label="Организация">{row.organization}</td>
                    <td data-label="Завершено"><time dateTime={row.completed}>{new Date(row.completed).toLocaleString('ru-RU')}</time></td>
                    <td data-label="Основание">{row.delivery ? 'Квитанция операции' : 'Запись чата'}
                        {row.delivery && <small>{deliveryLabels[row.delivery]}</small>}
                    </td>
                    <td data-label="Выписка"><button className="er2-action" onClick={() => select(row)}
                        aria-label={'Открыть выписку по операции ' + row.operationId}>Открыть</button></td>
                </tr>)}</tbody>
            </table>
        </div>
        {selected && <Modal title="Выписка о локальном удалении" className="execution-receipt-dialog"
            onClose={() => select(null)} dragEnabled={false}
            footer={<button className="er2-primary" onClick={() => window.print()}>Распечатать выписку</button>}>
            <ReceiptDetails row={selected}/>
        </Modal>}
    </>
}

function ReceiptDetails({ row }: { row: Receipt }) {
    return <article>
        <p>SafeAI Desk · {row.organization}</p>
        <dl className="er2-details">
            <div><dt>Объект</dt><dd>{row.resource === 'CHAT' ? 'Содержимое чата' : resources[row.resource]}</dd></div>
            <div><dt>Номер операции</dt><dd>{row.operationId}</dd></div>
            <div><dt>Операция завершена</dt><dd><ReceiptTime value={row.completed}/></dd></div>
            <div><dt>{row.delivery ? 'Квитанция создана' : 'Содержимое чата удалено'}</dt>
                <dd><ReceiptTime value={row.recorded}/></dd></div>
            {row.delivery && <div><dt>Запись во внешнем журнале</dt>
                <dd>{deliveryLabels[row.delivery]}{row.delivered &&
                    <><br/><ReceiptTime value={row.delivered}/></>}</dd></div>}
        </dl>
        <p>{row.delivery
            ? 'SafeAI Desk сопоставил завершённую операцию с локальной квитанцией. Статус публикации показывает только передачу квитанции во внешний журнал.'
            : 'SafeAI Desk сверил завершённую операцию с отметкой об удалении содержимого чата. Технические сведения могут сохраняться.'}</p>
        <p className="execution-receipt-limit">Выписка сформирована без электронной подписи.
            Она не подтверждает удаление данных из резервных копий или у внешних провайдеров.</p>
    </article>
}
