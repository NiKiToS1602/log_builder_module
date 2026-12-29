import { element } from './ui.js'
import { api } from './session.js'
import { button, dialog, field, input, select } from './server-forms.js'
import { maySign, editEntry } from './server-entries.js'
import { scheduleFrequencies, branchDate, isScheduledJournalDay } from './journal-schedule.js'

const events = { entry_created: 'Создание', entry_corrected: 'Исправление', entry_confirmed: 'Подпись' }

function display(ctx, column, row) {
  const state = row.states[column.id]
  if (state === 'empty') return 'Пусто'
  if (state === 'skipped') return '—'
  if (state === 'pending') return 'Ожидает подписи'
  const value = row.values[column.id]
  if (typeof value === 'boolean') return value ? 'Да' : 'Нет'
  if (column.type === 'confirmation') return value.fullName + ' · ' + ctx.time(value.confirmedAt)
  if (column.type === 'image') return value.originalName
  if (column.type === 'location') return ctx.options.locations.find(i => i.id === value)?.name ?? value
  if (column.type === 'employee') return ctx.options.employees.find(i => i.memberUid === value)?.fullName ?? value
  return String(value)
}

function renderEntry(ctx, entry) {
  const { card, path, session } = ctx
  const active = card.journal.status === 'active'
  const row = element('article', 'pilot-row')
  row.append(element('h4', '', '№ ' + entry.number + ' · ' + ctx.time(entry.createdAt)))
  const cells = element('dl')
  let signed = false
  for (const column of card.columns) {
    const cell = path + '/entries/' + entry.id + '/cells/' + column.id
    const value = element('dd', '', display(ctx, column, entry))
    if (column.type === 'image' && entry.states[column.id] === 'filled') {
      const photo = element('img', 'journal-image')
      photo.alt = value.textContent
      const view = button('Открыть фото', () => {
        photo.src = cell + '/image'
        view.replaceWith(photo)
      })
      value.append(' ', view)
    }
    if (column.type === 'confirmation' && entry.states[column.id] === 'filled') signed = true
    if (active && entry.states[column.id] === 'pending' && maySign(session, column, entry.authorUid)) {
      const idempotencyKey = crypto.randomUUID()
      value.append(' ', button('Подписать', () => {
        dialog('Подписать поле?', element('p', '', '№ ' + entry.number + ' · ' + column.name), 'Подтвердить', async () => {
          await api(cell + '/confirm', { method: 'POST', csrfToken: session.csrfToken, idempotencyKey })
        })
      }))
    }
    cells.append(element('dt', '', column.name), value)
  }
  row.append(cells)
  for (const warning of entry.warnings) {
    const column = card.columns.find(c => c.id === warning.columnId)
    row.append(element('p', 'journal-form-error', column.name + ' вне диапазона'))
  }
  if (active && !signed && session.role === 'manager' &&
      card.columns.some(c => c.fillMode === 'manual' && !['confirmation', 'sequence'].includes(c.type))) {
    row.append(button('Исправить', () => editEntry(ctx, entry)))
  }
  return row
}

function renderEvent(ctx, event) {
  const row = element('article', 'pilot-row')
  const column = ctx.card.columns.find(c => c.id === event.columnId)
  row.append(element('h4', '', ['№ ' + event.entry.number, events[event.eventType], column?.name,
    event.actorName, ctx.time(event.occurredAt)].filter(Boolean).join(' · ')))
  if (event.eventType === 'entry_corrected') {
    row.append(element('p', '', 'Версия ' + event.after.version + ' · ' + event.after.reason))
    for (const c of ctx.card.columns) {
      const before = display(ctx, c, event.before)
      const after = display(ctx, c, event.after)
      if (before !== after) row.append(element('p', '', c.name + ' · ' + before + ' → ' + after))
    }
  }
  return row
}

async function rows(ctx, parent, endpoint, render, query = '') {
  const url = ctx.path + endpoint + '?' + query
  const more = button('Показать ещё', () => load(more.value).catch(ctx.failure))
  async function load(cursor) {
    more.disabled = true
    const data = await api(url + (cursor ? '&cursor=' + encodeURIComponent(cursor) : ''))
    for (const item of data.items) parent.append(render(ctx, item))
    if (!cursor && !data.items.length) parent.append(element('p', '', 'Нет данных'))
    if (data.nextCursor) {
      more.disabled = false
      more.value = data.nextCursor
      parent.append(more)
    } else more.remove()
  }
  await load()
}

async function history(ctx) {
  const filters = element('form', 'pilot-actions')
  const from = field(filters, 'С даты', input('date'))
  const to = field(filters, 'По дату', input('date'))
  const type = field(filters, 'Событие', select([['', 'Все события'], ...Object.entries(events)]))
  const people = [['', 'Все'], ...ctx.options.employees.map(user => [user.memberUid, user.fullName])]
  const actor = field(filters, 'Участник события', select(people))
  const author = field(filters, 'Автор записи', select(people))
  filters.append(element('button', 'outline-button', 'Применить'))
  const result = element('div')
  ctx.page.append(element('h3', '', 'История и выгрузка'), filters, result)
  async function refresh() {
    const params = new URLSearchParams()
    if (from.value) params.set('from', from.value)
    if (to.value) params.set('to', to.value)
    if (type.value) params.set('eventType', type.value)
    if (actor.value) params.set('actorUid', actor.value)
    if (author.value) params.set('authorUid', author.value)
    const list = element('div')
    const links = element('div', 'pilot-actions')
    for (const [format, title] of [['xlsx', 'Excel'], ['pdf', 'PDF']]) {
      const link = element('a', 'journal-link', title)
      link.href = ctx.path + '/history/export.' + format + '?' + params
      links.append(link)
    }
    result.replaceChildren(links, list)
    await rows(ctx, list, '/history', renderEvent, params.toString())
  }
  filters.onsubmit = event => {
    event.preventDefault()
    refresh().catch(error => result.replaceChildren(element('p', 'journal-form-error', error.message)))
  }
  await refresh()
}

export async function serverJournal(ctx) {
  const { page, bar, card, session, zone } = ctx
  const { status, id, version, name } = card.journal
  ctx.path = '/api/v1/journals/' + id
  const formatter = new Intl.DateTimeFormat('ru-RU', { timeZone: zone, dateStyle: 'medium', timeStyle: 'medium' })
  ctx.time = value => formatter.format(new Date(value))
  if (status === 'draft') return
  const schedule = card.schedule
  const frequency = scheduleFrequencies[schedule?.frequency ?? 'none'] ?? 'Ежегодно'
  const today = branchDate(new Date(), zone)
  const planned = isScheduledJournalDay({ ...card, status }, today)
  page.append(element('p', '', [zone, frequency, planned && 'Сегодня по графику'].filter(Boolean).join(' · ')))
  if (status === 'active') bar.append(button('Добавить запись', () => editEntry(ctx), true))
  if (session.role !== 'employee') {
    const transitions = { active: ['complete', 'Завершить'], completed: ['resume', 'Возобновить'],
      archived: ['restore', 'Восстановить'] }
    function action([operation, label]) {
      bar.append(button(label, () => dialog(label + ' журнал?', element('p', '', name), label, async () => {
        const csrfToken = session.csrfToken
        if (operation === 'archive') await api(ctx.path + '?version=' + version, { method: 'DELETE', csrfToken })
        else await api(ctx.path + '/' + operation, { method: 'POST', csrfToken, body: { version } })
      })))
    }
    action(transitions[status])
    if (status !== 'archived') action(['archive', 'Архивировать'])
  }
  const entries = element('div')
  page.append(element('h3', '', 'Записи'), entries)
  await rows(ctx, entries, '/entries', renderEntry)
  await history(ctx)
}
