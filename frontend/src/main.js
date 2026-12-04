import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import { installChunkRecovery } from './utils/chunkRecovery.js'
import { installSessionSync } from './utils/authSession.js'
import './style.css'
import './terminal-design.css'

installSessionSync()
installChunkRecovery(router)
createApp(App).use(createPinia()).use(router).mount('#app')
