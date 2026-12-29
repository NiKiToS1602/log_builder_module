import test from 'node:test'
import assert from 'node:assert/strict'
import { branchDate, isScheduledJournalDay } from '../journal-schedule.js'

test('the same instant falls on different schedule days in two branches', () => {
  const moment = new Date('2026-12-01T19:00:00Z')
  const journal = { startDate: '2026-12-02', status: 'active', schedule: { frequency: 'once' } }
  assert.equal(isScheduledJournalDay(journal, branchDate(moment, 'Asia/Yekaterinburg')), true)
  assert.equal(isScheduledJournalDay(journal, branchDate(moment, 'Europe/Moscow')), false)
  assert.equal(branchDate(moment, 'invalid'), '2026-12-01')
})
