import test from 'node:test'
import assert from 'node:assert/strict'
import { createPayload, updatePayload, journalCard, formColumn } from '../journal-contract.js'
import { maySign } from '../server-entries.js'
import { eligibleSigners, isJournalArchived } from '../journal-data.js'
import { normalizeJournalSchedule } from '../journal-schedule.js'

const template = { id: 'edb38c99-b24a-46db-a872-50644f212301', version: 0 }
const fields = {
  name: ' Уборка ', locationId: '10', employeeId: 'ad23a503-7226-421b-b7c1-d75e10b65a06',
  startDate: '2026-12-01', schedule: normalizeJournalSchedule({ frequency: 'weekly', interval: 2, weekdays: ['5', '1'] }),
  status: 'draft', columns: [], entries: [], organizationId: 88,
}

test('create and update use separate versions and never copy local state or the tenant', () => {
  const settings = { name: 'Уборка', responsibleUid: fields.employeeId, startDate: fields.startDate,
    schedule: { frequency: 'weekly', interval: 2, weekdays: [1, 5], times: [] } }
  assert.deepEqual(createPayload(template, fields), { ...settings, locationId: 10, templateId: template.id, templateVersion: 0 })
  assert.deepEqual(updatePayload({ version: 7 }, { ...fields, employeeId: '' }), { ...settings, version: 7, responsibleUid: null })
  assert.throws(() => createPayload({ id: template.id }, fields))
  for (const locationId of ['demo-north', '0', '1.5', '9007199254740993']) {
    assert.throws(() => createPayload(template, { ...fields, locationId }))
  }
})

test('a draft can be saved before choosing a location and assigned later', () => {
  const draft = createPayload(template, { name: ' Черновик ' }, { draft: true })
  assert.equal(draft.status, 'draft')
  assert.equal(draft.locationId, null)
  const card = journalCard({ journal: { ...draft, version: 3 }, columns: [] })
  assert.equal(card.locationId, undefined)
  assert.equal(updatePayload(card, fields).locationId, 10)
  assert.equal(updatePayload(card, { name: card.name }).locationId, null)
  assert.throws(() => createPayload(template, { name: 'Без филиала' }))
})

test('journal fields retain server IDs, order, zero bounds and the distinction between card and entries', () => {
  const card = journalCard({
    journal: { locationId: 10, responsibleUid: fields.employeeId, status: 'archived', archivedAt: '2026-12-02T12:00:00Z' },
    columns: [{ position: 1, type: 'number', minValue: 0 }, { position: 0, id: 'copy', sourceFieldId: 'original', type: 'next_entry_date' }],
    startDate: null, schedule: null,
  })
  assert.equal(card.locationId, '10')
  assert.equal(card.employeeId, fields.employeeId)
  assert.equal(card.columns[0].id, 'copy')
  assert.equal(card.columns[0].type, 'next-date')
  assert.equal(card.columns[1].min, 0)
  assert.equal(card.columns[1].max, undefined)
  assert.equal(card.completedDate, '2026-12-02')
  assert.ok(isJournalArchived(card))
  assert.ok(!Object.hasOwn(card, 'entries'))
})

test('all seven confirmation rules match the existing form and distinguish manager from owner', () => {
  const employees = ['employee', 'manager', 'owner'].map(role => ({ role, member_uid: role }))
  for (const [confirmationRule, expected] of Object.entries({
    anyone: ['employee', 'manager', 'owner'], author: ['employee'], anyone_except_author: ['manager', 'owner'],
    manager: ['manager'], owner: ['owner'], manager_or_owner: ['manager', 'owner'], selected_members: ['owner'],
  })) {
    const column = formColumn({ type: 'confirmation', confirmationRule, confirmationTiming: 'deferred', approverUids: ['owner'] })
    const apiColumn = { confirmationRule, approverUids: ['owner'] }
    assert.deepEqual(employees.filter(({ role }) => maySign({ role, memberUid: role }, apiColumn, 'employee'))
      .map(e => e.role), expected)
    assert.equal(column.mode, 'later')
    assert.deepEqual(eligibleSigners(column, 'employee', employees).map(e => e.role), expected)
  }
  assert.throws(() => formColumn({ type: 'confirmation', confirmationRule: 'unknown', confirmationTiming: 'on_entry' }))
})

test('server forms preserve template source, options and description', () => {
  const request = createPayload({ ...template, system: true, version: 2 }, fields)
  assert.equal(request.systemTemplateId, template.id)
  assert.equal(request.templateVersion, 2)
  assert.ok(!Object.hasOwn(request, 'templateId'))
  const column = { type: 'select', options: ['Б', 'А'], description: 'Категория' }
  const form = formColumn(column)
  assert.equal(form.description, column.description)
  assert.deepEqual(form.options, column.options)
  form.options.pop()
  assert.equal(column.options.length, 2)
})
