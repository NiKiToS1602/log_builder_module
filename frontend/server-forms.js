import { element, showDialog } from './ui.js'

export function button(text, run, primary = false) {
  const button = element('button', primary ? 'primary-button' : 'outline-button', text)
  button.type = 'button'
  button.onclick = run
  return button
}

export function input(type = 'text', value = '') {
  const node = element(type === 'textarea' ? 'textarea' : 'input')
  if (type !== 'textarea') node.type = type
  if (type === 'number') node.step = 'any'
  node.value = value
  return node
}

export function select(items) {
  const node = element('select')
  for (const [value, text] of items) node.add(new Option(text, value))
  return node
}

export function field(parent, title, control, required = false) {
  const label = element('label', control.type === 'checkbox' ? 'pilot-check' : 'journal-field')
  control.required = required
  control.setAttribute('aria-label', title)
  label.append(element('span', '', title), control)
  parent.append(label)
  return control
}

export function dialog(title, content, submit, save) {
  const form = element('form', 'journal-form pilot-form')
  const error = element('p', 'journal-form-error')
  error.setAttribute('role', 'alert')
  const send = element('button', 'primary-button', submit)
  form.append(content, error, send)
  form.onsubmit = async event => {
    event.preventDefault()
    if (send.disabled) return
    send.disabled = true
    error.textContent = ''
    try {
      const target = await save()
      if (target) location.assign(target)
      else location.reload()
    } catch (e) {
      send.disabled = false
      error.textContent = e.message
      if (e.status === 401) location.reload()
    }
  }
  showDialog(title, form, 'pilot')
}
