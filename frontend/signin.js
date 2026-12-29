import { api, ApiError } from './session.js'
import { directory } from './data.js'
import { renderLocations, renderEmployees } from './directory.js'
import { listActions } from './server-templates.js'
import { serverJournal } from './server-journal.js'
import { journalCard } from './journal-contract.js'
import { element, icon } from './ui.js'

const profile = document.querySelector('.profile')
const navigation = document.querySelector('.navigation')
const bar = document.querySelector('.action-bar')
const page = document.querySelector('#page')
const roles = { owner: 'Владелец', manager: 'Менеджер', employee: 'Сотрудник' }
const statuses = { draft: 'Черновик', active: 'Активный', archived: 'Архивный', completed: 'Завершён' }

function link(text, href, style = 'journal-link') {
  const anchor = element('a', style, text)
  anchor.href = href
  return anchor
}

function failure(error) {
  const box = element('section', 'access-message')
  const message = error instanceof ApiError ? error.message : 'Не удалось связаться с сервером.'
  box.append(element('p', '', message))
  if (error.status === 401) {
    navigation.replaceChildren()
    profile.replaceChildren()
    document.querySelector('dialog[open]')?.close()
    box.append(link('Войти через ClearBarn', '/auth/clearbarn/login?returnTo=' +
      encodeURIComponent(location.pathname), 'primary-button'))
  } else {
    box.append(link('Повторить', location.href, 'outline-button'))
  }
  bar.replaceChildren()
  page.replaceChildren(box)
}

function showProfile(session) {
  profile.classList.add('session')
  profile.replaceChildren(element('span', '', roles[session.role] + ' · № ' + session.organizationId))
  for (const [label, global] of [['Выйти', false], ['Выйти из ClearBarn', true]]) {
    const button = element('button', 'outline-button', label)
    button.onclick = async () => {
      button.disabled = true
      try {
        const result = await api('/auth/logout?global=' + global, { method: 'POST', csrfToken: session.csrfToken })
        location.replace(result?.logoutUrl ?? '/')
      } catch (error) {
        button.disabled = false
        failure(error)
      }
    }
    profile.append(button)
  }
  window.setTimeout(() => location.reload(), (session.expiresInSeconds + 1) * 1000)
}

async function journals(session) {
  const options = await api('/api/v1/directory/options')
  const locations = new Map(options.locations.map(item => [String(item.id), item.name]))
  const employees = new Map(options.employees.map(item => [item.memberUid, item.fullName]))
  function summary(journal) {
    const location = journal.locationId == null ? 'Филиал не выбран'
      : locations.get(String(journal.locationId)) ?? 'Филиал № ' + journal.locationId
    const responsible = employees.get(journal.responsibleUid)
    return [statuses[journal.status], location, responsible].filter(Boolean).join(' · ')
  }
  const id = location.pathname.match(/^\/journals\/([0-9a-f-]{36})$/)?.[1]
  if (id) {
    const card = await api('/api/v1/journals/' + id)
    const branchId = card.journal.locationId
    const branch = options.locations.find(l => l.id === branchId)
    const zone = branchId == null ? 'UTC' : branch?.timeZone ??
      (await api('/api/v1/directory/locations/' + branchId + '/time-zone')).timeZone
    const journal = journalCard(card, zone)
    bar.append(link('К списку журналов', '/journals'))
    page.append(element('h2', '', journal.name), element('p', '', summary(journal)),
      element('h3', '', 'Столбцы журнала'))
    const fields = element('ol')
    for (const field of journal.columns) fields.append(element('li', '', field.name))
    page.append(fields)
    return serverJournal({ page, bar, card, options, session, zone, failure })
  }
  const number = Number(new URLSearchParams(location.search).get('page'))
  const index = Number.isSafeInteger(number) && number >= 0 ? number : 0
  const data = await api('/api/v1/journals?includeArchived=true&page=' + index)
  bar.append(element('h2', '', 'Журналы'))
  listActions(bar, session, options, failure)
  if (index) bar.append(link('Назад', '/journals?page=' + (index - 1)))
  if (data.hasNext) bar.append(link('Далее', '/journals?page=' + (index + 1)))
  if (!data.items.length) page.append(element('p', 'empty', 'Доступных журналов пока нет.'))
  for (const journal of data.items) {
    const row = element('p')
    row.append(link(journal.name, '/journals/' + journal.id),
      ' · ' + summary(journal))
    page.append(row)
  }
}

async function start() {
  const session = await api('/api/v1/session')
  showProfile(session)
  const sections = [['Журналы', 'journals']]
  if (session.role === 'owner') sections.push(['Филиалы', 'locations'], ['Сотрудники', 'employees'])
  const current = location.pathname.split('/')[1] || 'journals'
  for (const [label, path] of sections) {
    const item = link('', '/' + path, 'nav-link')
    item.setAttribute('aria-label', label)
    if (current === path) item.setAttribute('aria-current', 'page')
    item.append(icon(path), element('span', 'nav-label', label))
    navigation.append(item)
  }
  if (current === 'journals' || current === 'index.html') return journals(session)
  if (current !== 'employees' && current !== 'locations') throw new ApiError(404)
  if (session.role !== 'owner') throw new ApiError(403)
  await directory.load()
  const render = current === 'employees' ? renderEmployees : renderLocations
  render(page, bar)
}

window.addEventListener('directory-access-lost', () => location.reload())
window.addEventListener('pageshow', event => { if (event.persisted) location.reload() })
start().catch(failure)
