export function failure(message, status) {
  const error = new Error(message)
  error.status = status
  return error
}

export function control() {
  let interrupted
  const pending = new Set()
  function abortPending(reason) {
    for (const abort of pending) abort(reason)
    pending.clear()
  }
  return {
    abortPending,
    stop(paused) {
      if (interrupted) return
      interrupted = new Error(paused ? '已暂停上传' : '已取消')
      interrupted.cancelled = true
      interrupted.paused = paused
      abortPending(interrupted)
    },
    check() {
      if (interrupted) throw interrupted
    },
    run(start) {
      this.check()
      let abort
      return new Promise((resolve, reject) => {
        const cancel = start(resolve, reject)
        abort = reason => {
          reject(reason)
          try {
            if (cancel) cancel()
          } catch (error) {
            // An already closed native request cannot block cancellation of its peers.
          }
        }
        if (interrupted) abort(interrupted)
        else pending.add(abort)
      }).finally(() => pending.delete(abort))
    },
    wait(ms) {
      return this.run(resolve => {
        const timer = setTimeout(resolve, ms)
        return () => clearTimeout(timer)
      })
    }
  }
}

function parse(response) {
  const status = response.statusCode
  if (status === 401) throw failure('登录已过期，请重新登录后重试', status)
  if (status === 403) throw failure('没有访问该附件的权限', status)
  let data = response.data
  if (typeof data === 'string') {
    try {
      data = JSON.parse(data)
    } catch (error) {
      throw failure('文件服务返回异常', status)
    }
  }
  if (status < 200 || status >= 300 || !data || data.code !== 0) {
    throw failure((data && data.message) || '文件服务请求失败', status)
  }
  return data.data
}

export function transport(runtime, baseURL, getToken, getUserId) {
  const owner = getUserId()
  return (task, path, method = 'GET', data, filePath, progress) => {
    const token = getToken()
    if (!token || getUserId() !== owner) throw failure('请重新登录后重试', 401)
    return task.run((resolve, reject) => {
      const options = {
        url: baseURL + path,
        header: { Authorization: token },
        timeout: filePath ? 300000 : 60000,
        success: resolve,
        fail: () => reject(failure('文件传输中断，请检查网络', 0))
      }
      let request
      if (filePath) {
        request = runtime.uploadFile({ ...options, name: 'file', filePath })
        if (request && request.onProgressUpdate) request.onProgressUpdate(event => progress(event.progress || 0))
      } else {
        if (data) options.header['Content-Type'] = 'application/json'
        request = runtime.request({ ...options, method, data })
      }
      return () => { if (request && request.abort) request.abort() }
    }).then(response => {
      task.check()
      if (getUserId() !== owner) throw failure('登录状态已变更，请重新登录', 401)
      return parse(response)
    })
  }
}

export function temporary(error) {
  return error.status === 0 || error.status === 408 || error.status === 429 || error.status >= 500
}

export async function retry(task, attempts, run) {
  for (let i = 0; ; i++) {
    task.check()
    try {
      return await run()
    } catch (error) {
      if (!temporary(error) || i >= attempts) throw error
      await task.wait(Math.min(3000, 500 * (i + 1)))
    }
  }
}

async function preparedFileTicket(request, task, initial, onStage) {
  const { taskId } = initial
  if (typeof taskId !== 'string' || !/^[a-zA-Z0-9_-]+$/.test(taskId)) throw new Error('下载任务编号无效')
  const path = '/packages/' + taskId
  const deadline = Date.now() + 30 * 60 * 1000
  let state = initial
  while (state && state.kind === 'FILE' && state.mode === 'ASYNC' && state.taskId === taskId) {
    if (state.expired || state.status === 'EXPIRED') throw failure('下载任务已过期，请重新下载', 410)
    if (state.status === 'COMPLETED') return request(task, path + '/access-ticket', 'POST')
    if (state.status === 'CANCELLED') throw new Error('下载任务已取消')
    if (state.status === 'FAILED') throw new Error(state.error || '文件准备失败，请重新下载')
    if (state.status !== 'PENDING' && state.status !== 'RUNNING') break
    if (Date.now() >= deadline) throw new Error('文件准备时间较长，请在电脑端「我的下载任务」查看')
    if (state === initial && onStage) onStage('preparing', state.notice)
    await task.wait(2000)
    state = await retry(task, 3, () => request(task, path))
  }
  throw new Error('下载任务信息无效')
}

// Tickets contain the authority for this one resource. Media and download
// URLs never carry the application's bearer token.
export async function ticket(request, task, baseURL, context, purpose, onStage) {
  const { scene, businessId, problemId, fileUrl } = context
  const body = { scene, businessId, problemId, fileUrl, purpose }
  if (purpose === 'download') body.mode = 'AUTO'
  let result = await request(task, '/access-ticket', 'POST', body)
  task.check()
  if (purpose === 'download' && result && result.mode === 'ASYNC') {
    result = await preparedFileTicket(request, task, result, onStage)
  }
  task.check()
  if (!result || !/^\/content\/[a-zA-Z0-9_-]+$/.test(result.path)) {
    throw new Error('文件访问地址无效')
  }
  return { url: baseURL + result.path, expiresAt: Date.now() + Number(result.expiresIn) * 1000 }
}

export function downloadFile(runtime, task, url, name, progress) {
  if (typeof document !== 'undefined' && typeof plus === 'undefined') {
    task.check()
    const link = document.createElement('a')
    link.href = url
    link.download = name
    link.rel = 'noreferrer'
    link.click()
    return Promise.resolve('')
  }
  return task.run((resolve, reject) => {
    const done = (status, path) => {
      if (status === 200 && path) resolve(path)
      else reject(failure('文件下载失败，请重试', status))
    }
    if (typeof plus !== 'undefined' && plus.downloader) {
      const filename = '_downloads/' + name.replace(/[\\/:*?"<>|\x00-\x1f]/g, '_')
      const job = plus.downloader.createDownload(url, { filename }, (item, status) => done(status, item.filename))
      job.addEventListener('statechanged', item => {
        if (item.totalSize > 0) progress(Math.floor(100 * item.downloadedSize / item.totalSize))
      })
      job.start()
      return () => job.abort()
    }
    const job = runtime.downloadFile({
      url,
      success: result => done(result.statusCode, result.tempFilePath),
      fail: () => reject(failure('文件下载失败，请重试', 0))
    })
    if (job.onProgressUpdate) job.onProgressUpdate(event => progress(event.progress))
    return () => job.abort()
  })
}
