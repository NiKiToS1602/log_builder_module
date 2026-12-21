let current = { employees: [], locations: [], syncedAt: null }
let loaded = false
let pending

export const directory = {
  getEmployees: () => current.employees,
  getLocations: () => current.locations,
  getPositions: () => {
    const positions = new Map()
    for (const employee of current.employees) {
      for (const position of employee.positions ?? []) positions.set(String(position.id), position)
    }
    return [...positions.values()].sort((a, b) => a.name.localeCompare(b.name, 'ru'))
  },
  getSyncedAt: () => current.syncedAt,
  async load({ force = false } = {}) {
    if (pending) return pending
    if (loaded && !force) return current
    pending = (async () => {
      let response
      try {
        response = await fetch('/api/v1/directory', { credentials: 'same-origin', cache: 'no-store' })
      } catch {
        throw new Error('Не удалось связаться с сервером. Повторите загрузку.')
      }
      if (!response.ok) {
        if (response.status === 401 || response.status === 403) {
          current = { employees: [], locations: [], syncedAt: null }
          loaded = false
          globalThis.dispatchEvent?.(new Event('directory-access-lost'))
        }
        const messages = {
          401: 'Для просмотра справочника требуется вход.',
          403: 'Нет доступа к справочнику.',
          503: 'Справочник ещё загружается. Повторите через несколько секунд.',
        }
        throw new Error(messages[response.status] ?? 'Не удалось загрузить справочник. Повторите позже.')
      }
      let data
      try { data = await response.json() } catch { throw new Error('Сервер вернул некорректный справочник.') }
      if (!Array.isArray(data.employees) || !Array.isArray(data.locations)) {
        throw new Error('Сервер вернул некорректный справочник.')
      }
      current = { employees: data.employees, locations: data.locations, syncedAt: data.syncedAt }
      loaded = true
      return current
    })().finally(() => { pending = null })
    return pending
  },
}

export function journalDirectory() {
  return {
    locations: current.locations.filter(({ status }) => status === 'active'),
    employees: current.employees.filter(({ status }) => status === 'active'),
  }
}
