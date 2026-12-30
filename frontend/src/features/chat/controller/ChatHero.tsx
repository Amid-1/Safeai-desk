// frontend/src/features/chat/controller/ChatHero.tsx
import type {ChatTrustItem} from './chatTrustInfo'
import {CHAT_TRUST_ITEMS} from './chatTrustInfo'
import ActionDisclosure from '../../../shared/ui/ActionDisclosure'

export default function ChatHero({onSelectTrustItem}: {onSelectTrustItem: (item: ChatTrustItem) => void}) {
    return <ActionDisclosure label="О защите данных" text="О защите данных" className="chat-trust-disclosure">
        {CHAT_TRUST_ITEMS.map(item => (
            <button key={item.id} type="button" aria-label={`${item.label}: открыть объяснение`}
                onClick={() => onSelectTrustItem(item)}>{item.label}</button>
        ))}
    </ActionDisclosure>
}
