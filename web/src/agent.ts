export function parseAgentFilters(text: string): Record<string, unknown> {
  const value = JSON.parse(text)
  if (!value || Array.isArray(value) || typeof value !== 'object') throw new Error('过滤条件必须是 JSON 对象')
  return value
}

export function agentInput(version: number, currentDomain: string, nextDomain: string, text: string) {
  return { expectedVersion: version, filters: parseAgentFilters(text), ...(currentDomain === 'AUTO' ? { domain: nextDomain } : {}) }
}

export type Preset = 'biz' | 'order' | 'sys' | 'mq' | 'order_mq' | 'sys_mq' | 'advanced'
export type PresetFields = { from: string; to: string; orderKind: string; orderId: string; eventId: string; mqKind: string }
export function buildPreset(preset: Preset, fields: PresetFields, advancedDomain: string, advanced: string) {
  const required = (s: string, name: string) => { if (!s.trim()) throw new Error(`请填写${name}`); return s.trim() }
  const order = () => ({kind: fields.orderKind, orderId: required(fields.orderId, '订单 ID')})
  const mq = () => fields.eventId.trim() ? {eventId: fields.eventId.trim()} : {kind: fields.mqKind}
  if (preset === 'advanced') return {domain: advancedDomain, filters: parseAgentFilters(advanced)}
  if (preset === 'biz') return {domain: 'BIZ', filters: {from: required(fields.from, '起始 UTC 时间'), to: required(fields.to, '结束 UTC 时间')}}
  if (preset === 'order') return {domain: 'ORDER', filters: order()}
  if (preset === 'sys') return {domain: 'SYS', filters: {}}
  if (preset === 'mq') return {domain: 'MQ', filters: mq()}
  return {domain: 'AUTO', filters: {domains: preset === 'order_mq' ? [{domain: 'ORDER', filters: order()}, {domain: 'MQ', filters: mq()}] : [{domain: 'SYS', filters: {}}, {domain: 'MQ', filters: mq()}]}}
}

export function displayStatus(authoritative: string, runtime?: string) {
  return authoritative === 'CANCELLED' ? authoritative : runtime || authoritative
}
export function reportEntries(result: Record<string, unknown> | undefined, domain: string): [string, Record<string, unknown>][] {
  if (!result) return []
  const reports = result.reports
  if (reports && typeof reports === 'object' && !Array.isArray(reports)) return Object.entries(reports).filter((entry): entry is [string, Record<string, unknown>] => !!entry[1] && typeof entry[1] === 'object' && !Array.isArray(entry[1]))
  return [[domain, result]]
}
