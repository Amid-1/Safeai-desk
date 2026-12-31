// SafeAI-Desk/frontend/e2e/r6-live.config.cjs
const {defineConfig}=require('@playwright/test')
const {URL}=require('node:url')
const env=process.env
const url=new URL(env.R6_LIVE_ORIGIN)
if(env.SAFEAI_R6_ISOLATED!=='true'||url.protocol!=='https:'||url.origin!==env.R6_LIVE_ORIGIN||
    !env.R6_LIVE_STATE)throw new Error('Isolated TLS origin and browser session required')
module.exports=defineConfig({
    testDir:'./tests',testMatch:'**/account-r6-live.drill.cjs',workers:1,retries:0,
    use:{baseURL:url.origin,storageState:env.R6_LIVE_STATE,trace:'off',screenshot:'off',video:'off',
        launchOptions:{executablePath:env.R6_CHROMIUM}},
    outputDir:'./test-results/r6-live'
})
