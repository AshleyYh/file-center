export function failure(message, status) {
  const error = new Error(message)
  error.status = status
  return error
}

export function control() {
  let interrupted
  let abort
  return {
    stop(paused) {
      if (interrupted) return
      interrupted = new Error(paused ? '已暂停上传' : '已取消')
      interrupted.cancelled = true
      interrupted.paused = paused
      if (abort) abort()
    },
    check() {
      if (interrupted) throw interrupted
    },
    run(start) {
      this.check()
      return new Promise((resolve, reject) => {
        const cancel = start(resolve, reject)
        abort = () => {
          reject(interrupted)
          if (cancel) cancel()
        }
      }).finally(() => { abort = null })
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
    if (!token || (owner && getUserId() !== owner)) throw failure('请重新登录后重试', 401)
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
      if (owner && getUserId() !== owner) throw failure('登录状态已变更，请重新登录', 401)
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

// Tickets contain the authority for this one resource. Media and download
// URLs never carry the application's bearer token.
export async function ticket(request, task, baseURL, context, purpose) {
  const { scene, businessId, problemId, fileUrl } = context
  const result = await request(task, '/access-ticket', 'POST', { scene, businessId, problemId, fileUrl, purpose })
  task.check()
  if (!result || !/^\/content\/[a-zA-Z0-9_-]+$/.test(result.path)) {
    throw new Error('文件访问地址无效')
  }
  return { url: baseURL + result.path, expiresAt: Date.now() + Number(result.expiresIn) * 1000 }
}

export function downloadFile(runtime, task, url, name, progress) {
  if (typeof document !== 'undefined' && typeof plus === 'undefined') {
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
