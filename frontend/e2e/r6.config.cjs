// SafeAI-Desk/frontend/e2e/r6.config.cjs
const {defineConfig} = require('@playwright/test')
const baseURL = 'http://127.0.0.1:5186'
module.exports = defineConfig({
    testDir: './tests', testMatch: ['**/account-r6.drill.cjs', '**/navigation-r6.drill.cjs'], workers: 1, retries: 0,
    webServer: {cwd:require('node:path').resolve(__dirname,'..'),command: 'node node_modules/vite/bin/vite.js --host 127.0.0.1 --port 5186 --strictPort',
        env: {VITE_R6_LAB:'true'},port:5186,reuseExistingServer:false,timeout:60000},
    use: {baseURL, browserName:'chromium',launchOptions:{executablePath:process.env.R6_CHROMIUM}},
    outputDir: './test-results/r6'
})
