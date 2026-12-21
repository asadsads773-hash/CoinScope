// Conditional research scenarios. No order construction or account inputs.
export function structurePlans({zones,atr,zoneSide,close,algorithmVersion=null,dataCutoff=null,validUntil=null}) {
  const s=zones.support?.center ?? zones.support
  const r=zones.resistance?.center ?? zones.resistance
  const w=.175*atr
  if(![s,r,w].every(n=>Number.isFinite(n)&&n>0)||s+w>=r-w||s<=w)return []
  return [
    {
      side:'多',direction:'LONG',trigger:s+w,invalid:s-w,target:r-w,confirmed:zoneSide===1,
      triggerCondition:'收盘回踩支撑区上沿后收回，且收盘仍位于支撑与阻力目标之间。',
      invalidationCondition:'收盘触及或跌破失效边界，或下一根 K 线收盘后重新计算。',
    },
    {
      side:'空',direction:'SHORT',trigger:r-w,invalid:r+w,target:s+w,confirmed:zoneSide===-1,
      triggerCondition:'收盘上探阻力区下沿后回落，且收盘仍位于支撑与阻力目标之间。',
      invalidationCondition:'收盘触及或升破失效边界，或下一根 K 线收盘后重新计算。',
    },
  ].map(plan=>({...plan,confirmed:plan.confirmed && close>s+w && close<r-w,
    algorithmVersion,dataCutoff,validUntil}))
}
