import { element } from './ui.js'
import { api } from './session.js'
import { button, input, field, select, dialog } from './server-forms.js'
import { createPayload } from './journal-contract.js'
import { branchDate, weekdays } from './journal-schedule.js'

const templates = '/api/v1/templates'
const types = [
  ['text', 'Текст'], ['comment', 'Комментарий'], ['select', 'Список вариантов'], ['checkbox', 'Чекбокс'],
  ['sequence', 'Номер'], ['number', 'Число'], ['date', 'Дата'], ['next_entry_date', 'Дата следующей записи'],
  ['employee', 'Сотрудник'], ['location', 'Филиал'], ['image', 'Изображение'], ['confirmation', 'Подпись'],
]

function newTemplate(csrfToken) {
  const box = element('div', 'journal-form')
  const name = field(box, 'Название шаблона', input(), true)
  const columns = element('div', 'journal-form')
  function add() {
    const row = element('fieldset', 'journal-form')
    const type = field(row, 'Тип поля', select(types))
    const title = field(row, 'Название поля', input(), true)
    const description = field(row, 'Описание поля', input())
    const required = field(row, 'Обязательное поле', input('checkbox'))
    const extra = element('div', 'journal-form')
    let settings
    type.onchange = () => {
      extra.replaceChildren()
      title.disabled = type.value === 'sequence'
      settings = () => ({})
      if (type.value === 'select') {
        const options = field(extra, 'Варианты в нужном порядке, каждый с новой строки', input('textarea'), true)
        settings = () => ({ options: options.value.split('\n').map(s => s.trim()).filter(Boolean) })
      } else if (type.value === 'confirmation') {
        const rule = field(extra, 'Кто подписывает', select([
          ['manager', 'Менеджер'], ['owner', 'Владелец'], ['manager_or_owner', 'Менеджер или владелец'],
          ['anyone', 'Любой сотрудник'], ['author', 'Автор'], ['anyone_except_author', 'Кроме автора'],
        ]))
        const timing = field(extra, 'Когда подписывают', select([['deferred', 'После записи'], ['on_entry', 'При заполнении']]))
        settings = () => ({ confirmationRule: rule.value, confirmationTiming: timing.value })
      } else if (['date', 'employee', 'location'].includes(type.value)) {
        const auto = field(extra, 'Заполнять автоматически', input('checkbox'))
        const mode = { date: 'current_date', employee: 'author', location: 'author_primary_location' }[type.value]
        settings = () => ({ fillMode: auto.checked ? mode : 'manual' })
      }
    }
    type.onchange()
    row.append(extra, button('Убрать поле', () => row.remove()))
    row.column = () => ({
      type: type.value, name: title.disabled ? '№' : title.value.trim(), required: required.checked,
      description: description.value.trim() || null, ...settings(),
    })
    columns.append(row)
  }
  add()
  box.append(columns, button('Добавить поле', add))
  dialog('Новый шаблон', box, 'Сохранить шаблон', async () => {
    if (!columns.children.length) throw new Error('Добавьте хотя бы одно поле.')
    const body = { name: name.value, columns: Array.from(columns.children, row => row.column()) }
    await api(templates, { method: 'POST', csrfToken, body })
  })
}

async function library(csrfToken, locations) {
  const box = element('div', 'journal-form')
  const editions = await api(templates + '/system')
  const choices = editions.map(item => ({ ...item, system: true }))
  for (let page = 0; ; page++) {
    const result = await api(templates + '?size=100&page=' + page)
    choices.push(...result.items)
    if (!result.hasNext) break
  }
  const source = field(box, 'Шаблон и версия', select(choices.map((item, index) =>
    [index, (item.system ? 'Системный · ' : 'Свой · ') + item.name + ' · v' + item.version])), true)
  const note = element('small')
  const archive = button('Архивировать шаблон', () => {
    const item = choices[source.value]
    if (item.system) return
    dialog('Архивировать шаблон?', element('p', '', item.name), 'В архив', async () => {
      await api(templates + '/' + item.id + '?version=' + item.version, { method: 'DELETE', csrfToken })
    })
  })
  source.onchange = () => {
    const item = choices[source.value]
    note.textContent = item.description || ''
    archive.hidden = Boolean(item.system)
  }
  if (choices.length) source.onchange()
  box.append(note, archive)
  const name = field(box, 'Название журнала', input(), true)
  const branch = field(box, 'Филиал', select(locations.map(item => [item.id, item.name])), true)
  const start = field(box, 'Дата начала', input('date'), true)
  branch.onchange = () => {
    start.value = branch.value ? branchDate(new Date(), locations[branch.selectedIndex].timeZone) : ''
  }
  branch.onchange()
  const frequency = field(box, 'График', select([['none', 'По необходимости'], ['daily', 'Ежедневно'], ['weekly', 'По дням недели']]))
  const days = element('div', 'pilot-actions')
  const checks = weekdays.map(day => field(days, day, input('checkbox')))
  frequency.onchange = () => { days.hidden = frequency.value !== 'weekly' }
  frequency.onchange()
  box.append(days)
  dialog('Журнал из шаблона', box, 'Создать журнал', async () => {
    const item = choices[source.value]
    const schedule = { frequency: frequency.value }
    if (frequency.value !== 'none') schedule.interval = 1
    if (frequency.value === 'weekly') {
      schedule.weekdays = checks.flatMap((c, i) => c.checked ? [i + 1] : [])
      if (!schedule.weekdays.length) throw new Error('Выберите дни недели.')
    }
    const body = createPayload(item, {
      name: name.value, locationId: branch.value, startDate: start.value, schedule,
    })
    const result = await api('/api/v1/journals', { method: 'POST', csrfToken, body })
    return '/journals/' + result.journal.id
  })
}

function zoneSettings(csrfToken, locations) {
  const box = element('div', 'journal-form')
  const branch = field(box, 'Филиал', select(locations.map(item => [item.id, item.name])), true)
  const zone = field(box, 'Часовой пояс IANA', input(), true)
  branch.onchange = () => { zone.value = locations[branch.selectedIndex].timeZone }
  branch.onchange()
  const reset = field(box, 'Вернуть значение справочника или UTC', input('checkbox'))
  reset.onchange = () => { zone.disabled = reset.checked }
  dialog('Часовой пояс филиала', box, 'Сохранить', async () => {
    const path = '/api/v1/directory/locations/' + branch.value + '/time-zone'
    await api(path, { csrfToken, method: reset.checked ? 'DELETE' : 'PUT',
      body: reset.checked ? undefined : { timeZone: zone.value.trim() } })
  })
}

export function listActions(bar, { role, csrfToken }, { locations }, failure) {
  if (role === 'employee') return
  bar.append(button('Новый журнал', () => library(csrfToken, locations).catch(failure), true),
    button('Новый шаблон', () => newTemplate(csrfToken)))
  if (role === 'owner' && locations.length) {
    bar.append(button('Часовой пояс', () => zoneSettings(csrfToken, locations)))
  }
}
