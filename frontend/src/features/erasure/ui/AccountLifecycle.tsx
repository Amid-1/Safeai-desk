// SafeAI-Desk/frontend/src/features/erasure/ui/AccountLifecycle.tsx
import {useEffect, useState} from 'react'
import {apiRequest} from '../../../shared/api/http'
import {expectRecord} from '../../../shared/api/runtime'

const endpoint = '/api/erasure/requests/account'
const uuid = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i
const labels = {
    PENDING: 'Ожидает согласования', LOGOUT_PENDING: 'Локальный доступ закрыт. Ожидается ответ Keycloak',
    LOGOUT_CONFIRMED: 'Keycloak подтвердил закрытие доступа', EXPIRED: 'Срок истёк', NEEDS_REVIEW: 'Требуется проверка'
}
function id(value: unknown) {
    if (typeof value !== 'string' || !uuid.test(value)) throw new Error('UUID')
    return value
}
function count(value: unknown) {
    if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < 0) throw new Error('count')
    return value
}
function readPlan(raw: unknown, expectedId: string) {
    const d = expectRecord(raw, 'r6')
    const planId = id(d.id)
    if (planId !== expectedId.toLowerCase()) throw new Error('plan')
    if (typeof d.digest !== 'string' || !/^[a-f0-9]{64}$/.test(d.digest)
        || typeof d.status !== 'string' || !Object.hasOwn(labels,d.status)) throw new Error('plan')
    if (typeof d.ownerName!=='string' || !d.ownerName.trim() || typeof d.nextName!=='string' || !d.nextName.trim()
        || typeof d.reviewName!=='string' || !d.reviewName.trim() || typeof d.canApprove!=='boolean'
        || count(d.consents)>2) throw new Error('parties')
    return {ownerName:d.ownerName,nextName:d.nextName,reviewName:d.reviewName,canApprove:d.canApprove,
        id:planId, subject:id(d.subject), successor:id(d.successor), reviewer:id(d.reviewer),
        request:id(d.request), digest:d.digest, owned:count(d.owned), messages:count(d.messages),
        consents:count(d.consents), status:d.status as keyof typeof labels}
}
function encode(data: Uint8Array) {
    return btoa(String.fromCharCode(...data)).replaceAll('+','-').replaceAll('/','_').replace(/=+$/,'')
}
async function approve(plan: ReturnType<typeof readPlan>) {
    const popup = window.open('about:blank','_blank','popup,width=520,height=680')
    if (!popup) throw new Error('popup')
    try {
        const path = endpoint+'/'+plan.id
        const c = expectRecord(await apiRequest(path+'/challenge',{method:'POST',json:{digest:plan.digest}}),'challenge')
        if (typeof c.issuer !== 'string' || !/^https:\/\/[a-zA-Z0-9.:-]+\/realms\/[\w-]+$/.test(c.issuer)
            || typeof c.client !== 'string' || typeof c.nonce !== 'string') throw new Error('issuer')
        const base = c.issuer+'/protocol/openid-connect/'
        const verifier = encode(crypto.getRandomValues(new Uint8Array(32)))
        const challenge = encode(new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(verifier))))
        const state = crypto.randomUUID()
        const redirect = location.origin+'/r6-callback.html'
        const params = new URLSearchParams({client_id:c.client,redirect_uri:redirect,response_type:'code',
            scope:'openid',prompt:'login',max_age:'0',acr_values:'2',nonce:c.nonce,state,
            code_challenge_method:'S256',code_challenge:challenge})
        popup.opener = null
        popup.location.replace(base+'auth?'+params.toString())
        const until = Date.now()+120000
        while (!popup.closed && Date.now()<until) {
            await new Promise(resolve=>window.setTimeout(resolve,300))
            let url: URL
            try { url = new URL(popup.location.href) } catch { continue }
            if (url.origin+url.pathname!==redirect) continue
            const code = url.searchParams.get('code')
            if (!code || url.searchParams.get('state')!==state) throw new Error('state')
            popup.close()
            const response = await fetch(base+'token',{method:'POST',redirect:'error',credentials:'omit',
                body:new URLSearchParams({grant_type:'authorization_code',code,code_verifier:verifier,
                    client_id:c.client,redirect_uri:redirect})})
            if (!response.ok) throw new Error('token')
            const token = expectRecord(await response.json(),'oidc').id_token
            if (typeof token!=='string') throw new Error('token')
            await apiRequest(path+'/approve',{method:'POST',json:{digest:plan.digest,token}})
            return
        }
        throw new Error('timeout')
    } finally { popup.close() }
}

function choices(input: unknown) {
    if (!Array.isArray(input)) throw new Error('list')
    return input.map(value => {
        const d = expectRecord(value, 'option')
        if (typeof d.label !== 'string' || !d.label.trim()) throw new Error('label')
        return {id:id(d.id),label:d.label}
    })
}

function readOptions(raw: unknown) {
    const data = expectRecord(raw,'options')
    return {requests:choices(data.requests), admins:choices(data.admins), plans:choices(data.plans)}
}

function AccountLifecycle() {
    const [options,setOptions] = useState<ReturnType<typeof readOptions>>()
    const [request,setRequest] = useState('')
    const [successor,setSuccessor] = useState('')
    const [selected,setSelected] = useState('')
    const [plan,setPlan] = useState<ReturnType<typeof readPlan>>()
    const [busy,setBusy] = useState(false)
    const [failed,setFailed] = useState(false)
    const [revision,refresh] = useState(0)
    useEffect(()=>{
        const controller = new AbortController()
        const {signal} = controller
        void apiRequest(endpoint+'/options',{method:'GET',signal}).then(value=>{
            if (!signal.aborted) setOptions(readOptions(value))
        }).catch(()=>{ if (!signal.aborted) setFailed(true) })
        return ()=>controller.abort()
    },[revision])
    async function run(action:'create'|'open'|'approve') {
        setBusy(true)
        setFailed(false)
        try {
            let key = selected
            if (action==='create') {
                const raw=await apiRequest(endpoint,{method:'POST',json:{request:id(request),successor:id(successor)}})
                key=id(expectRecord(raw,'proposal').id)
                setSelected(key)
                refresh(v=>v+1)
            } else if (action==='approve' && plan && plan.id===key && plan.canApprove) {
                await approve(plan)
            }
            const raw = await apiRequest(endpoint+'/'+id(key),{method:'GET'})
            setPlan(readPlan(raw, key))
        } catch { setPlan(undefined); setFailed(true) }
        finally { setBusy(false) }
    }
    return <fieldset disabled={busy} aria-busy={busy}>
        <legend>Передача владения и закрытие доступа</legend>
        {!options && !failed && <p role="status">Проверяем доступные заявки…</p>}
        {options && <>
            {options.requests.length>0 && <>
                <label>Согласованная заявка<select value={request} onChange={event=>{
                    setRequest(event.target.value); setPlan(undefined)
                }}>
                    <option value="">Выберите заявку</option>
                    {options.requests.map(item=><option key={item.id} value={item.id}>{item.label}</option>)}
                </select></label>
                <label>Преемник<select value={successor} onChange={event=>{
                    setSuccessor(event.target.value); setPlan(undefined)
                }}>
                    <option value="">Выберите администратора</option>
                    {options.admins.map(item=><option key={item.id} value={item.id}>{item.label}</option>)}
                </select></label>
                <button type="button" disabled={!request||!successor} onClick={()=>void run('create')}>Создать план</button>
            </>}
            {options.plans.length>0 && <>
                <label>Доступные планы<select value={selected} onChange={event=>{
                    setSelected(event.target.value); setPlan(undefined)
                }}>
                    <option value="">Выберите план</option>
                    {options.plans.map(item=><option key={item.id} value={item.id}>{item.label}</option>)}
                </select></label>
                <button type="button" disabled={!selected} onClick={()=>void run('open')}>Проверить план</button>
            </>}
            {!options.requests.length && !options.plans.length && <p>Нет заявок, готовых к передаче.</p>}
        </>}
        <button type="button" onClick={()=>{setFailed(false); setPlan(undefined); setOptions(undefined); refresh(v=>v+1)}}>Обновить список</button>
        {plan && <section>
            <p role="status">{labels[plan.status]} · Согласований {plan.consents} из 2</p>
            <p>Сотрудник — {plan.ownerName}. Преемник — {plan.nextName}. Согласующий — {plan.reviewName}.</p>
            <p>Передача баз знаний — {plan.owned}. Сообщения сохраняются — {plan.messages}.</p>
            {plan.status==='PENDING' && plan.canApprove && <button type="button" onClick={()=>void run('approve')}>
                Подтвердить передачу и закрытие доступа через MFA</button>}
        </section>}
        {failed && <p role="alert">Операция не подтверждена. Обновите план и проверьте полномочия.</p>}
    </fieldset>
}

export default AccountLifecycle
