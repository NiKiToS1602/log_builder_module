export const imageTypes = ['image/png', 'image/jpeg', 'image/webp', 'image/gif', 'image/avif']

const maxBytes = 1024 * 1024

export async function prepareImage(file) {
  if (!file?.size || !imageTypes.includes(file.type)) {
    throw new Error('Выберите изображение PNG, JPEG, WebP, GIF или AVIF.')
  }
  const bitmap = await createImageBitmap(file)
  try {
    const { width, height } = bitmap
    if (file.size <= maxBytes && width * height <= 16_000_000) return file
    const canvas = document.createElement('canvas')
    const ctx = canvas.getContext('2d')
    for (let edge = 2400; edge >= 300; edge = Math.floor(edge * 0.75)) {
      const scale = Math.min(1, edge / Math.max(width, height))
      canvas.width = Math.max(1, Math.round(width * scale))
      canvas.height = Math.max(1, Math.round(height * scale))
      ctx.fillStyle = 'white'
      ctx.fillRect(0, 0, canvas.width, canvas.height)
      ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
      const blob = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', 0.86))
      if (blob?.size && blob.size <= maxBytes) {
        return new File([blob], file.name.replace(/\.[^.]*$/, '').slice(0, 245) + '.jpg', { type: blob.type })
      }
    }
    throw new Error('Не удалось уменьшить изображение до 1 МБ.')
  } finally {
    bitmap.close()
  }
}
