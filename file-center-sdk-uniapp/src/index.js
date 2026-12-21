import { control, downloadFile, failure, retry, ticket, transport } from './transport.js'
import { openSource } from './source.js'
import { reservations, uploadParts } from './upload.js'

// One client shares the file queue across pickers. Each file has a separate
// request limit negotiated with the server for staged uploads.
export function createFileCenter({ baseURL, getToken, getUserId, runtime = uni, source = openSource, concurrency = 3 }) {
  baseURL = baseURL.replace(/\/+$/, '')
  const reserve = reservations(runtime, baseURL)
  const requestForUser = () => transport(runtime, baseURL, getToken, getUserId)
  const queue = []
  let active = 0
  let configPromise
  let limit = 1

  function pump() {
    while (queue.length && active < limit) {
      const start = queue.shift()
      active++
      start().finally(() => {
        active--
        if (!active && !queue.length) {
          configPromise = null
          limit = 1
        }
        pump()
      })
    }
  }

  async function config(request) {
    if (!configPromise) {
      configPromise = request(control(), '/config').then(settings => {
        if (!settings || !(settings.chunkSize > 0) || !(settings.maxFileSize > 0)) {
          throw new Error('文件服务配置无效')
        }
        limit = Math.max(1, Math.floor(Math.min(concurrency, Number(settings.maxConcurrentFiles) || 1)))
        pump()
        return settings
      })
    }
    return configPromise
  }

  function upload(options) {
    const { fileName, scene, businessId, problemId, onProgress } = options
    const owner = getUserId()
    const request = requestForUser()
    let reservation
    let previous
    let uploadId
    let current
    let last = -1
    let completed = false
    let removed = false
    let paused = false

    function release(remove) {
      if (reservation) reservation.release(remove)
      reservation = null
      uploadId = null
    }

    function stop(pauseOnly) {
      if (removed || completed) return
      paused = pauseOnly
      removed = !pauseOnly
      if (current) current.stop(pauseOnly)
      if (!pauseOnly && uploadId) {
        const path = '/uploads/' + encodeURIComponent(uploadId)
        // Local cancellation must also work offline. Server expiry handles any
        // unacknowledged delete, and this client will not reuse a cancelled ID.
        Promise.resolve().then(() => request(control(), path, 'DELETE')).catch(() => {})
      }
      if (!pauseOnly) release(true)
    }

    async function transfer(task) {
      function report(percent, stage) {
        if (removed || paused || !onProgress || task !== current) return
        const value = Math.floor(percent)
        if (value > last) {
          last = value
          onProgress(value, stage)
        }
      }
      task.check()
      const settings = await config(request)
      task.check()
      const retries = Math.max(0, Number(settings.maxRetries) || 0)
      const requestedParts = Number(settings.parallelUploadParts)
      const parallel = Number.isSafeInteger(requestedParts) && requestedParts > 1 ? Math.min(50, requestedParts) : 1
      const file = await source(options, runtime)
      const size = file.size
      if (!Number.isSafeInteger(size) || size <= 0) throw new Error('文件为空或无法读取')
      if (size > settings.maxFileSize) throw new Error('文件超出上传大小限制')
      if (settings.extensions && !settings.extensions.includes(fileName.split('.').pop().toLowerCase())) {
        throw new Error('不支持此文件格式')
      }
      task.check()
      report(0, 'hashing')
      let sha256 = ''
      if (file.sha256 && (settings.instantUploadEnabled !== false || settings.resumeEnabled !== false)) {
        sha256 = await file.sha256(task.check, ratio => report(10 * ratio, 'hashing'))
      }
      task.check()
      const metadata = { scene, businessId, problemId, fileName, size, sha256 }
      if (reservation && (!sha256 || previous !== sha256)) release(true)
      previous = sha256
      for (let attempt = 0; attempt < 2; attempt++) {
        if (!reservation) reservation = reserve(settings.resumeEnabled === false ? '' : owner, metadata)
        const body = { ...metadata, requestId: reservation.requestId }
        let initial
        try {
          initial = await retry(task, retries, () => request(task, '/uploads/init', 'POST', body))
          task.check()
          if (!initial || !initial.uploadId) throw new Error('无法创建上传任务')
          uploadId = initial.uploadId
          const result = await uploadParts({ task, request, source: file, initial, retries, parallel, report })
          task.check()
          completed = true
          release(true)
          return result
        } catch (error) {
          const stale = error.status === 410 || (!initial && error.status === 409) ||
            (initial && ['CANCELLED', 'FAILED'].includes(initial.status))
          if (stale || error.terminal) release(true)
          if (!stale || attempt) throw error
        }
      }
    }

    function enqueue() {
      if (removed || completed || current) return handle.promise
      paused = false
      const task = control()
      current = task
      handle.promise = new Promise((resolve, reject) => {
        const queued = async () => {
          try {
            resolve(await transfer(task))
          } catch (error) {
            reject(error)
          } finally {
            current = null
          }
        }
        const interrupt = task.stop
        task.stop = paused => {
          interrupt(paused)
          const index = queue.indexOf(queued)
          if (index >= 0) {
            queue.splice(index, 1)
            queued()
          }
        }
        queue.push(queued)
        pump()
      })
      return handle.promise
    }

    const handle = {
      cancel: () => stop(false),
      pause: () => stop(true),
      retry: enqueue,
      // Leaving the page releases this in-memory slot for a reselected file.
      detach() {
        stop(true)
        removed = true
        release(false)
      }
    }
    enqueue()
    return handle
  }

  function preview(context) {
    return ticket(requestForUser(), control(), baseURL, context, 'preview')
  }

  function download(context, onProgress = () => {}, onStage = () => {}) {
    const task = control()
    const owner = getUserId()
    const request = requestForUser()
    let active = true
    const cancel = () => {
      active = false
      task.stop(false)
    }
    const checkSession = () => {
      task.check()
      if (owner !== getUserId() || !getToken()) throw failure('登录状态已变更，请重新登录', 401)
    }
    const progress = percent => {
      if (!active) return
      if (owner !== getUserId()) return cancel()
      onProgress(percent)
    }
    const run = async () => {
      const result = await ticket(request, task, baseURL, context, 'download', onStage)
      checkSession()
      onStage('downloading')
      const path = await downloadFile(runtime, task, result.url, context.fileName || 'attachment', progress)
      checkSession()
      return path
    }
    return { promise: run().finally(() => { active = false }), cancel }
  }

  return { upload, preview, download }
}
