export class ApiError extends Error {
  constructor(status) {
    super(({
      400: 'Проверьте параметры запроса.',
      409: 'Версия или статус изменились, либо такое название уже занято. Обновите страницу.',
      413: 'Изображение слишком большое.',
      422: 'Проверьте значения полей и параметры формы.',
      401: 'Сессия отсутствует или истекла. Войдите через ClearBarn.',
      403: 'Доступ запрещён. Обновите страницу для проверки прав.',
      404: 'Запрошенные данные недоступны.',
      503: 'Сервис временно недоступен. Повторите попытку позже.',
    })[status] ?? 'Не удалось выполнить запрос.')
    this.status = status
  }
}

// Never send a session's CSRF token outside this origin or follow a redirect with it.
export async function api(path, { method = 'GET', csrfToken, body, idempotencyKey } = {}) {
  const url = new URL(path, location.origin)
  if (url.origin !== location.origin) throw new TypeError('Недопустимый адрес API.')
  const headers = { Accept: 'application/json' }
  if (!['GET', 'HEAD'].includes(method)) {
    if (!csrfToken) throw new ApiError(403)
    headers['X-CSRF-Token'] = csrfToken
  }
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey
  const multipart = body instanceof FormData
  if (!multipart && body !== undefined) headers['Content-Type'] = 'application/json'
  const response = await fetch(url, {
    method, headers, credentials: 'same-origin', cache: 'no-store', redirect: 'error',
    body: multipart ? body : JSON.stringify(body),
  })
  if (!response.ok) throw new ApiError(response.status)
  return response.status === 204 ? null : response.json()
}
