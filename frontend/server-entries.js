import { element } from './ui.js'
import { api } from './session.js'
import { imageTypes, prepareImage } from './image.js'
import { field, input, select, dialog } from './server-forms.js'

export function maySign(session, column, author) {
  switch (column.confirmationRule) {
    case 'anyone': return true
    case 'author': return session.memberUid === author
    case 'anyone_except_author': return session.memberUid !== author
    case 'manager_or_owner': return ['owner', 'manager'].includes(session.role)
    case 'selected_members': return column.approverUids.includes(session.memberUid)
    default: return session.role === column.confirmationRule
  }
}

function control(column, options) {
  switch (column.type) {
    case 'select': return select([['', 'Выберите вариант'], ...column.options.map(v => [v, v])])
    case 'employee': return select([['', 'Выберите сотрудника'], ...options.employees.map(e => [e.memberUid, e.fullName])])
    case 'location': return select([['', 'Выберите филиал'], ...options.locations.map(l => [l.id, l.name])])
    case 'comment': return input('textarea')
    case 'number': return input('number')
    case 'image': return Object.assign(input('file'), { accept: imageTypes.join(',') })
    case 'date':
    case 'next_entry_date': return input('date')
    case 'checkbox':
    case 'boolean':
    case 'confirmation': return input('checkbox')
    default: return input()
  }
}

function editor(box, column, options, entry, session) {
  const { id, type, required, name } = column
  const auto = column.fillMode !== 'manual' || column.confirmationTiming === 'deferred'
  const group = element('fieldset', 'journal-form')
  group.append(element('legend', '', name + (required ? ' *' : '')))
  if (column.description) group.append(element('small', '', column.description))
  const states = [['filled', auto ? 'Автоматически' : 'Заполнить'], ['skipped', 'Прочерк']]
  if (!required && !auto) states.push(['empty', 'Пусто'])
  const mode = field(group, 'Состояние', select(states))
  const node = auto ? null : control(column, options)
  const restricted = column.confirmationTiming === 'on_entry' && !maySign(session, column, session.memberUid)
  if (restricted) {
    group.append(element('small', '', 'По правилу поля вы не можете поставить эту подпись. Доступен прочерк.'))
  }
  const old = entry?.values[id]
  if (node) {
    field(group, type === 'confirmation' ? 'Подписать поле «' + name + '»' : name, node,
      type === 'confirmation' || (required && node.type !== 'checkbox' && !(type === 'image' && old)))
    if (node.type === 'checkbox') node.checked = old === true
    else if (node.type !== 'file') node.value = old ?? ''
    if (column.placeholder) node.placeholder = column.placeholder
    if (type === 'image' && old) group.append(element('small', '', old.originalName))
    mode.onchange = () => { node.disabled = restricted || mode.value !== 'filled' }
    if (entry) mode.value = entry.states[id]
    else if (!required && node.type === 'checkbox' && type !== 'confirmation') mode.value = 'empty'
    mode.onchange()
  }
  box.append(group)
  let changed = !entry
  group.addEventListener('change', () => { changed = true })
  group.addEventListener('input', () => { changed = true })
  let source, prepared
  return async ({ values, skippedColumns }, files) => {
    if (!changed) return
    if (mode.value === 'skipped') return skippedColumns.push(id)
    if (mode.value === 'empty') {
      values[id] = null
      return
    }
    if (restricted) throw new Error('Для поля «' + name + '» требуется другой подписант или прочерк.')
    if (!node) return
    if (type === 'image') {
      const file = node.files[0]
      if (!file) return
      if (file !== source) {
        prepared = await prepareImage(file)
        source = file
      }
      files.set(id, prepared)
    } else if (node.type === 'checkbox') values[id] = node.checked
    else if (!node.value) values[id] = null
    else values[id] = ['number', 'location'].includes(type) ? Number(node.value) : node.value
  }
}

export function editEntry({ path, card, options, session }, entry) {
  const box = element('div', 'journal-form')
  const reason = entry && field(box, 'Причина исправления', input('textarea'), true)
  const fields = card.columns.filter(c => c.type !== 'sequence' &&
    (!entry || (c.fillMode === 'manual' && c.type !== 'confirmation')))
  const readers = fields.map(c => editor(box, c, options, entry, session))
  const key = crypto.randomUUID()
  dialog(entry ? 'Исправление записи № ' + entry.number : 'Новая запись', box, 'Сохранить', async () => {
    const payload = entry ? { version: entry.version, reason: reason.value.trim() }
      : { schemaVersion: card.journal.templateVersion }
    payload.values = {}
    payload.skippedColumns = []
    const files = new Map()
    for (const read of readers) await read(payload, files)
    if (entry && !files.size && !payload.skippedColumns.length && !Object.keys(payload.values).length) {
      throw new Error('Измените хотя бы одно поле.')
    }
    let body = payload
    if (files.size) {
      body = new FormData()
      body.append('entry', new Blob([JSON.stringify(payload)], { type: 'application/json' }), 'entry.json')
      for (const [id, file] of files) body.append(id, file)
    }
    await api(path + '/entries' + (entry ? '/' + entry.id : ''), {
      method: entry ? 'PATCH' : 'POST', csrfToken: session.csrfToken, body,
      idempotencyKey: entry ? undefined : key,
    })
  })
}
