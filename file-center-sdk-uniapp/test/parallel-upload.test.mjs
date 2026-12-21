import { test } from 'node:test'
import assert from 'node:assert/strict'
import { resolveObjectURL } from 'node:buffer'
import { setImmediate as tick } from 'node:timers/promises'
import { createFileCenter } from '../src/index.js'

const content = 'abcdefghijklmnopqr'
const file = { fileId: 'abc', attAddr: 'fc:abc', attName: 'demo.mp4', size: content.length }
const percent = bytes => Math.floor(10 + 88 * bytes / file.size)

// Hold the native requests until the test decides which part the server commits next.
async function start({ settings = { parallelUploadParts: 3 }, uploaded = [], mode = 'AUTO' } = {}) {
  const stored = new Set(uploaded)
  const active = new Map()
  const trace = { parts: [], paths: [], urls: [], progress: [], aborted: [], peak: 0, queries: 0, deletes: 0 }
  const length = number => Math.min(4, file.size - (number - 1) * 4)
  function state() {
    let confirmedOffset = 0
    for (let i = 1; stored.has(i); i++) confirmedOffset += length(i)
    const uploadedParts = [...stored]
    const uploadedBytes = uploadedParts.reduce((sum, n) => sum + length(n), 0)
    return { uploadId: 'id', status: 'UPLOADING', uploadMode: mode, chunkSize: 4, confirmedOffset, uploadedParts, uploadedBytes }
  }
  function finish(number, status = 200, committed = status === 200) {
    const { options, endpoint } = active.get(number)
    active.delete(number)
    if (committed) {
      stored.add(number)
      mode = endpoint === 'staged-parts' ? 'STAGED' : 'SEQUENTIAL'
    }
    if (!status) return options.fail()
    const data = status === 200 ? { code: 0, data: state() } : { code: -1 }
    options.success({ statusCode: status, data: JSON.stringify(data) })
  }
  const runtime = {
    request({ url, method, success }) {
      const ok = data => success({ statusCode: 200, data: { code: 0, data } })
      if (url === '/api/config') return ok({
        chunkSize: 4, maxFileSize: 100, maxRetries: 1, instantUploadEnabled: false, resumeEnabled: false, ...settings
      })
      if (url === '/api/uploads/init') return ok(state())
      if (url === '/api/uploads/id/complete') {
        assert.equal(state().confirmedOffset, file.size)
        assert.equal(active.size, 0)
        return ok({ ...state(), status: 'COMPLETED', file })
      }
      assert.equal(url, '/api/uploads/id')
      if (method === 'DELETE') trace.deletes++
      else trace.queries++
      ok(state())
    },
    uploadFile(options) {
      const [, endpoint, part] = options.url.match(/^\/api\/uploads\/id\/(staged-parts|parts)\/(\d+)$/)
      const number = Number(part)
      assert.equal(active.has(number), false)
      const item = { options, endpoint }
      active.set(number, item)
      trace.peak = Math.max(trace.peak, active.size)
      trace.urls.push(options.filePath)
      trace.paths.push(endpoint)
      // Automatically acknowledge retries after the SDK's backoff timer fires.
      if (trace.parts.includes(number)) queueMicrotask(() => finish(number))
      trace.parts.push(number)
      return {
        onProgressUpdate(callback) { item.progress = callback },
        abort() {
          trace.aborted.push(number)
          active.delete(number)
          options.fail()
        }
      }
    }
  }
  const client = createFileCenter({ baseURL: '/api', runtime, getUserId: () => 'owner', getToken: () => 'token' })
  const task = client.upload({ fileName: file.attName, blob: new Blob([content]), onProgress: n => trace.progress.push(n) })
  await tick()
  return { task, trace, active, finish }
}

test('three concurrent requests finish out of order and count bytes including a short final part', async () => {
  const { task, active, trace, finish } = await start()
  assert.deepEqual(trace.parts, [1, 2, 3])
  for (const number of [1, 2, 3]) {
    active.get(number).progress({ progress: 50 })
    assert.equal(trace.progress.at(-1), percent(number * 2))
  }
  for (const number of [3, 4, 5, 2, 1]) {
    const blob = resolveObjectURL(active.get(number).options.filePath)
    assert.equal(await blob.text(), content.slice((number - 1) * 4, number * 4))
    if (number === 5) {
      active.get(number).progress({ progress: 50 })
      assert.equal(trace.progress.at(-1), percent(13))
    }
    finish(number)
    await tick()
  }
  assert.deepEqual(await task.promise, file)
  assert.equal(trace.peak, 3)
  assert.deepEqual(trace.parts, [1, 2, 3, 4, 5])
  assert.ok(trace.paths.every(path => path === 'staged-parts'))
  assert.equal(trace.progress.at(-1), 100)
  assert.deepEqual(trace.progress, [...trace.progress].sort((a, b) => a - b))
  assert.ok(trace.urls.every(url => !resolveObjectURL(url)))
})

test('resuming skips sparse uploadedParts and counts the already committed short tail', async () => {
  const { task, trace, finish } = await start({ uploaded: [5, 1, 3], mode: 'STAGED' })
  assert.deepEqual(trace.parts, [2, 4])
  assert.equal(trace.progress.at(-1), percent(10))
  finish(4)
  finish(2)
  assert.deepEqual(await task.promise, file)
})

test('a lost response, conflict and 503 each query the server and only the missing part is retried', async () => {
  const { task, trace, finish } = await start({ uploaded: [4, 5], mode: 'STAGED' })
  finish(2, 0, true)
  await tick()
  finish(3, 409, true)
  await tick()
  finish(1, 503)
  assert.deepEqual(await task.promise, file)
  assert.equal(trace.queries, 3)
  assert.deepEqual(trace.parts, [1, 2, 3, 1])
  assert.ok(trace.urls.every(url => !resolveObjectURL(url)))
})

for (const action of ['pause', 'cancel', 'permanent error']) {
  test(action + ' aborts all outstanding requests and releases every slice', async () => {
    const { task, trace, finish } = await start()
    finish(2)
    await tick()
    const failure = action === 'permanent error'
    if (failure) finish(1, 422)
    else task[action]()
    await assert.rejects(task.promise, failure ? { status: 422 } : { cancelled: true, paused: action === 'pause' })
    assert.deepEqual(trace.parts, [1, 2, 3, 4])
    assert.deepEqual(trace.aborted.sort(), failure ? [3, 4] : [1, 3, 4])
    assert.equal(trace.deletes, action === 'cancel' ? 1 : 0)
    assert.ok(trace.urls.every(url => !resolveObjectURL(url)))
  })
}

for (const [mode, settings, endpoint] of [
  [null, {}, 'parts'],
  ['AUTO', { parallelUploadParts: 1 }, 'parts'],
  ['SEQUENTIAL', { parallelUploadParts: 3 }, 'parts'],
  ['STAGED', { parallelUploadParts: 1 }, 'staged-parts']
]) {
  test((mode || 'legacy') + ' uses a single request at a time on /' + endpoint, async () => {
    const { task, trace, finish } = await start({ mode, settings, uploaded: [1, 2, 3] })
    assert.deepEqual(trace.parts, [4])
    finish(4)
    await tick()
    finish(5)
    assert.deepEqual(await task.promise, file)
    assert.deepEqual(trace.paths, [endpoint, endpoint])
    assert.equal(trace.peak, 1)
  })
}
