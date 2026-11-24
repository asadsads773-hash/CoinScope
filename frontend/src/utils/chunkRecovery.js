const recoveryKey = 'coinscope:chunk-recovery'
const chunkError = /failed to fetch dynamically imported module|error loading dynamically imported module|importing a module script failed|unable to preload css|loading chunk .+ failed/i

export function installChunkRecovery(router) {
  let handled = false

  function recover(path) {
    if (handled) return
    handled = true
    const target = new URL(path, window.location.origin)
    if (target.origin !== window.location.origin) return

    try {
      const previous = JSON.parse(sessionStorage.getItem(recoveryKey) || 'null')
      if (previous?.url !== target.href || Date.now() - previous.at > 60_000) {
        sessionStorage.setItem(recoveryKey, JSON.stringify({ url: target.href, at: Date.now() }))
        window.location.replace(target.href)
        return
      }
    } catch {
      // Show a manual refresh when storage is disabled.
    }

    const notice = document.createElement('div')
    notice.className = 'chunk-recovery'
    notice.setAttribute('role', 'alert')
    notice.append('页面资源加载失败，请刷新后重试。')
    const button = document.createElement('button')
    button.type = 'button'
    button.textContent = '刷新页面'
    button.addEventListener('click', () => window.location.replace(target.href))
    notice.append(button)
    document.body.append(notice)
  }

  router.onError((error, to) => {
    if (chunkError.test(error?.message || '')) recover(to.fullPath)
  })
  window.addEventListener('vite:preloadError', () => {
    // The router can supply the failed destination before the fallback runs.
    window.setTimeout(() => recover(window.location.href), 0)
  })
}
