// Touch devices do not always fire mouseleave when a chart loses focus.
export function bindChartDismissal(chart) {
  const element = chart.getDom()
  let active = false
  function activate() { active = true }
  element.addEventListener('pointermove', activate)
  element.addEventListener('pointerdown', activate)
  function dismiss(event) {
    if (!active) return
    if (event.type === 'keydown' && event.key !== 'Escape') return
    if (event.type === 'pointerdown' && element.contains(event.target)) return
    active = false
    chart.dispatchAction({ type: 'hideTip' })
  }
  document.addEventListener('pointerdown', dismiss, true)
  document.addEventListener('keydown', dismiss)
  window.addEventListener('scroll', dismiss, true)
  return () => {
    element.removeEventListener('pointermove', activate)
    element.removeEventListener('pointerdown', activate)
    document.removeEventListener('pointerdown', dismiss, true)
    document.removeEventListener('keydown', dismiss)
    window.removeEventListener('scroll', dismiss, true)
  }
}
