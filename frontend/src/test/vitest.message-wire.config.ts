// frontend/src/test/vitest.message-wire.config.ts
import { defineConfig } from 'vitest/config'

// This contract requires a fresh backend export. Ordinary frontend tests stay self-contained.
export default defineConfig({
    test: {
        include: ['src/test/messageWire.contract.ts'],
        environment: 'jsdom',
        setupFiles: ['./src/test/setup.ts'],
        passWithNoTests: false,
    },
})
