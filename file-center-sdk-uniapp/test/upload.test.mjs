import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { createFileCenter } from '../src/index.js'
import { Sha256 } from '../src/sha256.js'

const context = { scene: 'test', businessId: 'one', problemId: 'two', fileName: 'name.mp4' }
const options = { ...context, blob: new Blob(['abcdefgh']) }
const fileId = '1'.repeat(32)
const file = { fileId, attFileId: fileId, attName: context.fileName, attAddr: 'fc:' + fileId, size: 8 }
const state = { uploadId: 'test', status: 'UPLOADING', chunkSize: 4, confirmedOffset: 0 }
const completed = { ...state, status: 'COMPLETED', confirmedOffset: 8, file }

function harness(onRequest, settings = {}) {
  const storage = new Map()
  const calls = []
  const runtime = {
    getStorageSync: key => storage.get(key),
    setStorageSync: (key, value) => storage.set(key, value),
    removeStorageSync: key => storage.delete(key),
    request: send,
    uploadFile: send
  }
  function send(options) {
    const path = options.url.slice('/test'.length)
    calls.push({ path, ...options })
    const ok = data => options.success({ statusCode: 200, data: { code: 0, data } })
    const fail = statusCode => options.success({ statusCode, data: { code: -1 } })
    if (path === '/config') ok({ maxFileSize: 64, chunkSize: 4, maxRetries: 1, maxConcurrentFiles: 3, ...settings })
    else onRequest({ path, options, ok, fail })
    return { abort() {} }
  }
  const client = () => createFileCenter({ baseURL: '/test', runtime, getUserId: () => 'tester', getToken: () => 'session-' + calls.length })
  return { client, calls, storage }
}

test('incremental digest agrees with SHA-256 across block and padding boundaries', () => {
  for (const size of [0, 1, 55, 56, 63, 64, 65, 127, 1024]) {
    const input = Buffer.alloc(size, 5)
    const digest = new Sha256()
    for (let index = 0; index < size; index += 13) digest.update(input.subarray(index, index + 13))
    assert.equal(digest.hex(), createHash('sha256').update(input).digest('hex'))
  }
})

test('a single part is verified in place when parallel uploads are enabled', async () => {
  const initial = { ...state, chunkSize: file.size, uploadMode: 'AUTO' }
  const { client, calls } = harness(({ path, ok }) => {
    if (path === '/uploads/init') return ok(initial)
    if (path === '/uploads/test/parts/1') return ok({ ...initial, uploadMode: 'SEQUENTIAL', confirmedOffset: file.size })
    if (path === '/uploads/test/complete') return ok({ ...completed, chunkSize: file.size })
    throw new Error('unexpected ' + path)
  }, { parallelUploadParts: 3, chunkSize: file.size })
  assert.deepEqual(await client().upload(options).promise, file)
  assert.deepEqual(calls.filter(call => call.filePath).map(call => call.path), ['/uploads/test/parts/1'])
})

test('a lost part response and a lost completion response recover from server state', async () => {
  let offset = 0
  const { client, calls, storage } = harness(({ path, options, ok, fail }) => {
    if (path === '/uploads/init') return ok(state)
    if (path === '/uploads/test/parts/1') {
      offset = 4
      return fail(409)
    }
    if (path === '/uploads/test/parts/2') {
      offset = 8
      return options.fail()
    }
    if (path === '/uploads/test/complete') {
      offset = -1
      return options.fail()
    }
    assert.equal(path, '/uploads/test')
    ok(offset === -1 ? completed : { ...state, confirmedOffset: offset })
  })
  const values = []
  const task = client().upload({ ...options, onProgress: n => values.push(n) })
  assert.deepEqual(await task.promise, file)
  assert.equal(calls[1].data.sha256, createHash('sha256').update('abcdefgh').digest('hex'))
  assert.deepEqual(calls.filter(call => call.filePath).map(call => call.path), ['/uploads/test/parts/1', '/uploads/test/parts/2'])
  calls.forEach((call, index) => assert.equal(call.header.Authorization, 'session-' + index))
  assert.equal(values.at(-1), 100)
  assert.equal(storage.size, 0)
})

test('reopening the page requires the same digest, restores the original request and skips confirmed bytes', async () => {
  const ids = []
  let held
  const waiting = new Promise(resolve => { held = resolve })
  const { client, storage, calls } = harness(({ path, options, ok }) => {
    if (path === '/uploads/init') {
      ids.push(options.data.requestId)
      return ok({ ...state, confirmedOffset: 4 })
    }
    if (path === '/uploads/test/parts/2' && ids.length === 1) return held()
    if (path === '/uploads/test/parts/2') return ok({ ...state, confirmedOffset: 8 })
    if (path === '/uploads/test/complete') return ok({ ...state, status: 'VERIFYING' })
    assert.equal(path, '/uploads/test')
    ok(completed)
  })
  const pending = client().upload(options)
  await waiting
  pending.detach()
  await assert.rejects(pending.promise, { cancelled: true })
  assert.equal(storage.size, 1)
  assert.deepEqual(await client().upload(options).promise, file)
  assert.equal(ids[0], ids[1])
  assert.ok(!calls.find(call => call.path.endsWith('/parts/1')))
  assert.equal(storage.size, 0)
})

test('concurrent identical files use independent IDs, cancel one running and one queued', async () => {
  const held = []
  const { client, storage, calls } = harness(({ path, options, ok }) => {
    if (path === '/uploads/init') return ok({ ...state, uploadId: options.data.requestId })
    if (options.method === 'DELETE') return ok(null)
    held.push(ok)
  })
  const sdk = client()
  const tasks = Array.from({ length: 5 }, () => sdk.upload(options))
  const results = Promise.allSettled(tasks.map(job => job.promise))
  for (let i = 0; i < 50 && held.length < 3; i++) await new Promise(resolve => setTimeout(resolve, 5))
  assert.equal(held.length, 3)
  assert.equal(storage.size, 3)
  assert.equal(new Set(storage.values()).size, 3)
  tasks[4].cancel()
  tasks[1].cancel()
  for (let i = 0; i < 50 && held.length < 4; i++) await new Promise(resolve => setTimeout(resolve, 5))
  assert.equal(held.length, 4)
  tasks.forEach(task => task.cancel())
  assert.ok((await results).every(result => result.reason.cancelled))
  assert.equal(calls.filter(call => call.method === 'DELETE').length, 4)
  assert.equal(storage.size, 0)
})

test('expired task restarts with a new ID, authorization error keeps retry state, fast completion sends no bytes', async () => {
  const ids = []
  const { client, calls } = harness(({ path, options, ok, fail }) => {
    assert.equal(path, '/uploads/init')
    ids.push(options.data.requestId)
    if (ids.length === 1) return fail(410)
    if (ids.length === 2) return fail(401)
    ok(completed)
  })
  const task = client().upload(options)
  await assert.rejects(task.promise, { status: 401 })
  assert.deepEqual(await task.retry(), file)
  assert.notEqual(ids[0], ids[1])
  assert.equal(ids[1], ids[2])
  assert.equal(calls.filter(call => call.filePath).length, 0)
})

test('new and legacy preview tickets accept only a relative content path', async () => {
  const { client } = harness(({ path, options, ok }) => {
    assert.equal(path, '/access-ticket')
    assert.equal(options.data.purpose, 'preview')
    ok({ path: options.data.fileUrl === 'invalid' ? '//invalid' : '/content/key', expiresIn: 600 })
  })
  for (const fileUrl of [file.attAddr, 'group1/M00/original.mp4']) {
    assert.equal((await client().preview({ ...context, fileUrl })).url, '/test/content/key')
  }
  await assert.rejects(client().preview({ ...context, fileUrl: 'invalid' }))
})
