// frontend/src/shared/ui/ActionDisclosure.test.tsx
import {fireEvent, render, screen} from '@testing-library/react'
import {describe, expect, it, vi} from 'vitest'
import ActionDisclosure from './ActionDisclosure'

function mount() {
    const action = vi.fn()
    render(<>
        <ActionDisclosure label="Действия" text="⋯" className="fixture">
            <button type="button" onClick={action}>Выбрать</button>
            <button type="button" disabled>Недоступно</button>
            <a href="/destination" onClick={event => event.preventDefault()}><span>Ссылка</span></a>
        </ActionDisclosure>
        <button type="button">Снаружи</button>
    </>)
    const toggle = screen.getByRole('button', {name: 'Действия'})
    fireEvent.click(toggle)
    return {toggle, action, item: screen.getByRole('button', {name: 'Выбрать'})}
}
describe('ActionDisclosure', () => {
    it('does not close for unavailable actions or modified link clicks', () => {
        const {toggle, action} = mount()
        fireEvent.click(screen.getByRole('button', {name: 'Недоступно'}))
        fireEvent.click(screen.getByText('Ссылка'), {metaKey: true})
        expect(toggle).toHaveAttribute('aria-expanded', 'true')
        expect(action).not.toHaveBeenCalled()
        fireEvent.click(screen.getByText('Ссылка'))
        expect(toggle).toHaveAttribute('aria-expanded', 'false')
        expect(toggle).toHaveFocus()
    })
    it('dismisses by Escape and restores focus', () => {
        const {toggle, item, action} = mount()
        item.focus()
        fireEvent.keyDown(item, {key: 'Escape'})
        expect(toggle).toHaveFocus()
        expect(toggle).toHaveAttribute('aria-expanded', 'false')
        expect(action).not.toHaveBeenCalled()
    })
    it('dismisses on outside pointer without activating an action', () => {
        const {toggle, action} = mount()
        fireEvent.pointerDown(screen.getByRole('button', {name: 'Снаружи'}))
        expect(toggle).toHaveAttribute('aria-expanded', 'false')
        expect(action).not.toHaveBeenCalled()
    })
    it('dismisses when focus leaves and when an action is chosen', () => {
        const {toggle, item, action} = mount()
        fireEvent.blur(item, {relatedTarget: screen.getByRole('button', {name: 'Снаружи'})})
        expect(toggle).toHaveAttribute('aria-expanded', 'false')
        fireEvent.click(toggle)
        fireEvent.click(screen.getByRole('button', {name: 'Выбрать'}))
        expect(action).toHaveBeenCalledOnce()
        expect(toggle).toHaveFocus()
        expect(toggle).toHaveAttribute('aria-expanded', 'false')
    })
})
