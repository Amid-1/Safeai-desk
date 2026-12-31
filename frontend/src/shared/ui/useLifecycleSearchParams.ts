// frontend/src/shared/ui/useLifecycleSearchParams.ts
import { useLocation, useSearchParams } from 'react-router-dom'
import { safeReturn } from './workspaceReturnPolicy'

// Keep only the validated lifecycle origin across filter and pagination changes.
export function useLifecycleSearchParams() {
    const [params, setParams] = useSearchParams()
    const back = safeReturn(useLocation().state)
    const update: typeof setParams = (next, options) => {
        if (back?.to.split('?')[0] === '/admin/erasure/lifecycle' && options?.state === undefined) {
            setParams(next, { ...options, state: { from: back.to, scroll: back.scroll } })
        } else {
            setParams(next, options)
        }
    }
    return [params, update] as const
}
