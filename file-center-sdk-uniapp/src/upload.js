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

async function uploadStaged({ task, request, source, path, state, retries, parallel, report, status }) {
  const size = source.size
  const chunk = Number(state.chunkSize)
  const count = Math.ceil(size / chunk)
  const length = number => Math.min(chunk, size - (number - 1) * chunk)
  const completed = new Set()
  const active = new Map()
  let completedBytes = 0
  let prefix = 0
  let next = 1
  let current = state
  let stopped = false
  let failure

  function confirm(number) {
    if (!Number.isSafeInteger(number) || number < 1 || number > count || completed.has(number)) return
    completed.add(number)
    completedBytes += length(number)
  }

  function progress() {
    let sent = completedBytes
    for (const [number, bytes] of active) {
      if (!completed.has(number)) sent += bytes
    }
    report(10 + 88 * Math.min(sent, size) / size, 'uploading')
  }

  // Responses may arrive out of order. Only the contiguous prefix permits
  // completion, but any individually confirmed part can be skipped on resume.
  function merge(updated) {
    if (!updated || updated.uploadId !== state.uploadId) throw new Error('上传任务信息不一致')
    if (updated.status !== 'UPLOADING' || updated.uploadMode === 'SEQUENTIAL') {
      current = updated
      stopped = true
      task.abortPending(new Error('已停止分片上传'))
      return
    }
    if (Number(updated.chunkSize) !== chunk) throw new Error('分片大小已变更，请重试')
    const offset = validOffset(updated, size)
    if (offset >= Number(current.confirmedOffset)) current = updated
    let covered = offset
    if (Array.isArray(updated.uploadedParts)) {
      for (const number of updated.uploadedParts) confirm(Number(number))
    } else {
      const bytes = Number(updated.uploadedBytes)
      if (Number.isSafeInteger(bytes) && bytes <= size) covered = Math.max(covered, bytes)
    }
    while (prefix < count && Math.min((prefix + 1) * chunk, size) <= covered) confirm(++prefix)
    progress()
  }

  async function send(number, part) {
    const update = percent => {
      if (stopped || !active.has(number) || completed.has(number)) return
      const bytes = length(number) * Math.min(100, Number(percent) || 0) / 100
      active.set(number, Math.max(active.get(number), bytes))
      progress()
    }
    active.set(number, 0)
    for (let attempt = 0; !stopped && !completed.has(number); attempt++) {
      let result
      try {
        result = await request(task, path + '/staged-parts/' + number, 'POST', null, part.filePath, update)
      } catch (error) {
        if (stopped) return
        if (error.status !== 409 && !temporary(error)) throw error
        const snapshot = await status()
        if (stopped) return
        merge(snapshot)
        if (stopped || completed.has(number)) return
        if (attempt >= retries) throw error
        await task.wait(Math.min(3000, 500 * (attempt + 1)))
        continue
      }
      if (stopped) return
      confirm(number)
      merge(result)
    }
  }

  async function worker() {
    try {
      while (!stopped && next <= count) {
        task.check()
        const number = next++
        if (completed.has(number)) continue
        const start = (number - 1) * chunk
        const part = await source.part(start, start + length(number))
        try {
          await send(number, part)
        } finally {
          active.delete(number)
          part.release()
        }
      }
    } catch (error) {
      if (stopped) return
      stopped = true
      failure = error
      task.abortPending(new Error('已停止分片上传'))
    }
  }

  merge(state)
  await Promise.all(Array.from({ length: Math.min(parallel, count) }, worker))
  task.check()
  if (failure) throw failure
  if (!stopped && Number(current.confirmedOffset) < size) {
    merge(await status())
    if (!stopped && Number(current.confirmedOffset) < size) throw new Error('分片未确认，请重试')
  }
  return current
}

export async function uploadParts({ task, request, source, initial, retries, parallel = 1, report }) {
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
    const parallelFile = state.uploadMode !== 'SEQUENTIAL' && parallel > 1 && total > Number(state.chunkSize)
    if (offset < total && (state.uploadMode === 'STAGED' || parallelFile)) {
      state = await uploadStaged({ task, request, source, path, state, retries, parallel, report, status })
      continue
    }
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
