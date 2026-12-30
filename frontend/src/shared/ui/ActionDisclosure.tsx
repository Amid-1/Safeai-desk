// frontend/src/shared/ui/ActionDisclosure.tsx
import {useEffect, useId, useRef, useState, type MouseEvent, type ReactNode} from 'react'

type Props = {
    label: string
    text: ReactNode
    className: string
    active?: boolean
    children: ReactNode
}

/** One set of interactive actions with keyboard and pointer dismissal. */
export default function ActionDisclosure({label, text, className, active, children}: Props) {
    const [open, setOpen] = useState(false)
    const container = useRef<HTMLDivElement>(null)
    const button = useRef<HTMLButtonElement>(null)
    const id = useId()
    const close = () => setOpen(false)
    // Native action activation, never the render function, owns focus restoration.
    function choose(event: MouseEvent<HTMLDivElement>) {
        if (event.defaultPrevented || event.button !== 0 || !(event.target instanceof Element)) return
        const action = event.target.closest('button, a[href]')
        if (!action || !event.currentTarget.contains(action) || action.matches(':disabled, [aria-disabled="true"]')) return
        if (action.matches('a[href]') && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return
        button.current?.focus()
        close()
    }

    useEffect(() => {
        if (!open) return
        function outside(event: PointerEvent) {
            if (event.target instanceof Node && !container.current?.contains(event.target)) setOpen(false)
        }
        document.addEventListener('pointerdown', outside)
        return () => document.removeEventListener('pointerdown', outside)
    }, [open])

    return <div ref={container} className={className}
        onBlur={event => {
            if (!container.current?.contains(event.relatedTarget)) close()
        }}
        onKeyDown={event => {
            if (!open || event.key !== 'Escape') return
            event.preventDefault()
            event.stopPropagation()
            close()
            button.current?.focus()
        }}>
        <button ref={button} className={active ? 'action-disclosure-toggle active' : 'action-disclosure-toggle'}
            type="button" aria-label={label} aria-expanded={open} aria-controls={id}
            onClick={() => setOpen(value => !value)}>{text}</button>
        <div id={id} role="group" aria-label={label} className="action-disclosure-panel" hidden={!open}
            onClickCapture={choose}>
            {open && children}
        </div>
    </div>
}
