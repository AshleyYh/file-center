import { Sha256 } from './sha256.js'
import { uniqueId } from './source.js'
import { retry, temporary } from './transport.js'

// Store only opaque request IDs, never credentials, file names or local paths.
// Independent slots keep simultaneous uploads of identical bytes cancellable.
export function reservations(runtime, baseURL) {
  const occupied = new Set()
  return function reserve(owner, metadata) {
    const encoded = encodeURIComponent(JSON.stringify([baseURL, owner, metadata]))
    const bytes = new Uint8Array(encoded.length)
    for (let i = 0; i < encoded.length; i++) bytes[i] = encoded.charCodeAt(i)
    const prefix = 'fc-upload:' + new Sha256().update(bytes).hex() + ':'
    let index = 0
    while (occupied.has(prefix + index)) index++
    const key = prefix + index
    occupied.add(key)
    const persist = owner && metadata.sha256
    let requestId
    if (persist) {
      try {
        requestId = runtime.getStorageSync(key)
      } catch (error) {
        // A disabled local store still allows the current upload to finish.
      }
    }
    if (!requestId) {
      requestId = uniqueId()
      if (persist) {
        try {
          runtime.setStorageSync(key, requestId)
        } catch (error) {
          // The ID remains available to retry this task in memory.
        }
      }
    }
    let released = false
    return {
      requestId,
      release(remove) {
        if (released) return
        released = true
        occupied.delete(key)
        if (remove && persist) {
          try {
            if (runtime.getStorageSync(key) === requestId) runtime.removeStorageSync(key)
          } catch (error) {
            // Each resumed request is also checked by the server.
          }
        }
      }
    }
  }
}

function validOffset(state, size) {
  const offset = Number(state.confirmedOffset)
  const chunk = Number(state.chunkSize)
  if (!Number.isSafeInteger(offset) || offset < 0 || offset > size || !Number.isSafeInteger(chunk) || chunk <= 0 ||
      (offset !== size && offset % chunk !== 0)) throw new Error('服务器返回的分片位置无效')
  return offset
}

export async function uploadParts({ task, request, source, initial, retries, report }) {
  const path = '/uploads/' + encodeURIComponent(initial.uploadId)
  const status = () => retry(task, retries, () => request(task, path))
  const total = source.size
  let state = initial
  let stalled = 0
  let verificationStart
  while (state && state.uploadId === initial.uploadId) {
    task.check()
    if (state.status === 'COMPLETED') {
      const file = state.file
      if (!file || !file.fileId || !file.attName || file.attAddr !== 'fc:' + file.fileId || Number(file.size) !== total) {
        throw new Error('文件服务未返回完整附件信息')
      }
      report(100, 'completed')
      return file
    }
    if (state.status === 'VERIFYING') {
      if (!verificationStart) verificationStart = Date.now()
      if (Date.now() - verificationStart > 30 * 60 * 1000) {
        throw new Error('文件校验时间较长，请重试以查询进度')
      }
      report(99, 'verifying')
      await task.wait(1500)
      state = await status()
      continue
    }
    if (state.status === 'FAILED' || state.status === 'CANCELLED') {
      const error = new Error(state.error || '上传已终止，请重试')
      error.terminal = true
      throw error
    }
    if (state.status !== 'UPLOADING') break
    const offset = validOffset(state, total)
    const end = Math.min(offset + Number(state.chunkSize), total)
    const progress = percent => report(10 + 88 * (offset + percent * (end - offset) / 100) / total, 'uploading')
    progress(0)
    try {
      if (offset === total) {
        state = await request(task, path + '/complete', 'POST')
      } else {
        const number = offset / state.chunkSize + 1
        const part = await source.part(offset, end)
        try {
          state = await request(task, path + '/parts/' + number, 'POST', null, part.filePath, progress)
        } finally {
          part.release()
        }
      }
    } catch (error) {
      if (error.status !== 409 && !temporary(error)) throw error
      // A lost response can mean the part (or complete) already committed.
      state = await status()
    }
    if (state && state.status === 'UPLOADING' && validOffset(state, total) <= offset) {
      if (++stalled > retries) throw new Error('上传进度未更新，请重试')
      await task.wait(Math.min(3000, 500 * stalled))
    } else {
      stalled = 0
    }
  }
  throw new Error('服务器返回的上传任务无效')
}
