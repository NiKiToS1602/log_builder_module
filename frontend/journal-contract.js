import { branchDate } from './journal-schedule.js'

// Boundary between the browser form model and /api/v1/journals.
// These projections never invent a server version or upload browser-only entries.
function integer(value, minimum) {
  if (!Number.isSafeInteger(value) || value < minimum) throw new Error('Некорректный ID или версия.')
  return value
}

function settings({ name, employeeId, startDate, schedule }) {
  return { name: name.trim(), responsibleUid: employeeId || null, startDate: startDate || null, schedule }
}

function locationId(fields, draft) {
  if (draft && (fields.locationId == null || fields.locationId === '')) return null
  const location = String(fields.locationId)
  if (!/^[1-9]\d*$/.test(location)) throw new Error('Укажите числовой ID филиала.')
  return integer(Number(location), 1)
}

export function createPayload(template, fields, { draft = false } = {}) {
  return {
    ...settings(fields),
    [template.system ? 'systemTemplateId' : 'templateId']: template.id,
    templateVersion: integer(template.version, 0),
    locationId: locationId(fields, draft),
    ...(draft ? { status: 'draft' } : {}),
  }
}

export function updatePayload(journal, fields) {
  return {
    ...settings(fields), version: integer(journal.version, 0),
    ...(journal.status === 'draft' ? { locationId: locationId(fields, true) } : {}),
  }
}

const signerRules = new Map([
  ['anyone', 'any'], ['author', 'author'], ['anyone_except_author', 'other'],
  ['manager', 'manager-only'], ['owner', 'owner'], ['manager_or_owner', 'manager-or-owner'],
  ['selected_members', 'specific'],
])

export function formColumn(column) {
  const { id, name, type, required, placeholder, minValue, maxValue, fillMode } = column
  const result = { id, name, type: type === 'next_entry_date' ? 'next-date' : type, required }
  if (column.description != null) result.description = column.description
  if (column.options != null) result.options = [...column.options]
  if (placeholder != null) result.placeholder = placeholder
  if (minValue != null) result.min = minValue
  if (maxValue != null) result.max = maxValue
  if (['employee', 'location', 'date'].includes(type)) {
    result.mode = fillMode === 'manual' ? 'manual' : 'auto'
  }
  if (type === 'confirmation') {
    result.signerRule = signerRules.get(column.confirmationRule)
    if (!result.signerRule || !['deferred', 'on_entry'].includes(column.confirmationTiming)) {
      throw new Error('Неизвестное правило подтверждения.')
    }
    result.mode = column.confirmationTiming === 'deferred' ? 'later' : 'inline'
    result.signerUids = column.approverUids
  }
  return result
}

export function journalCard({ journal, columns, startDate, schedule }, zone = 'UTC') {
  const closed = journal.completedAt ?? journal.archivedAt
  return {
    ...journal, locationId: journal.status === 'draft' && journal.locationId == null
      ? undefined : String(integer(journal.locationId, 1)), employeeId: journal.responsibleUid,
    startDate, schedule, columns: columns.toSorted((a, b) => a.position - b.position).map(formColumn),
    completedDate: closed ? branchDate(new Date(closed), zone) : undefined,
  }
}
