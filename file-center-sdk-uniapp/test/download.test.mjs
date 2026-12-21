import { test } from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate as tick } from 'node:timers/promises'
import { createFileCenter } from '../src/index.js'

const context = { scene: 'audit', businessId: 'case', problemId: 'one', fileUrl: 'fc:ref', fileName: '现场视频.mp4' }
const pending = { taskId: 'task-1', kind: 'FILE', mode: 'ASYNC', status: 'PENDING', notice: '文件准备中' }
const ready = { ...pending, status: 'COMPLETED' }
const direct = { path: '/content/opaque', expiresIn: 600 }

function harness(responses) {
  const user = { id: 'owner' }
  const calls = []
  const aborted = []
  const runtime = {
    request(options) {
      calls.push(options)
      const data = responses.shift()
      if (data === 'unavailable') options.fail()
      else if (data) options.success({ statusCode: 200, data: { code: 0, data } })
      return { abort() { aborted.push(options.url) } }
    },
    downloadFile(options) {
      calls.push(options)
      return {
        abort() { aborted.push(options.url) },
        onProgressUpdate(callback) { options.progress = callback }
      }
    }
  }
  const client = createFileCenter({ baseURL: '/api', getUserId: () => user.id, getToken: () => user.id + '-token', runtime })
  return { calls, client, user, aborted }
}

test('direct download accepts an old ticket, passes progress and leaves preview on its original request', async () => {
  const { client, calls } = harness([direct, direct])
  const preview = await client.preview(context)
  assert.equal(preview.url, '/api/content/opaque')
  assert.equal(calls[0].data.mode, undefined)
  const progress = []
  const download = client.download(context, percent => progress.push(percent))
  await tick()
  assert.deepEqual(calls[1].data, { scene: 'audit', businessId: 'case', problemId: 'one', fileUrl: 'fc:ref', purpose: 'download', mode: 'AUTO' })
  assert.equal(calls[2].url, '/api/content/opaque')
  assert.equal(calls[2].header, undefined)
  calls[2].progress({ progress: 35 })
  calls[2].success({ statusCode: 200, tempFilePath: 'local/video.mp4' })
  assert.equal(await download.promise, 'local/video.mp4')
  assert.deepEqual(progress, [35])
})

test('large files poll only their own task, retry a transient read, then use a fresh ticket and the original name', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const { client, calls } = harness([pending, 'unavailable', { ...pending, status: 'RUNNING' }, ready, direct])
  const stages = []
  const progress = []
  globalThis.plus = { downloader: {
    createDownload(url, { filename }, done) {
      assert.equal(url, '/api/content/opaque')
      assert.equal(filename, '_downloads/' + context.fileName)
      return {
        addEventListener(name, callback) { callback({ totalSize: 100, downloadedSize: 25 }) },
        start() { done({ filename }, 200) }
      }
    }
  } }
  t.after(() => { delete globalThis.plus })
  const download = client.download(context, n => progress.push(n), (...stage) => stages.push(stage))
  await tick()
  assert.deepEqual(stages, [['preparing', pending.notice]])
  for (const delay of [2000, 500, 2000]) {
    t.mock.timers.tick(delay)
    await tick()
  }
  assert.equal(await download.promise, '_downloads/' + context.fileName)
  assert.deepEqual(calls.map(call => call.method + ' ' + call.url), [
    'POST /api/access-ticket', 'GET /api/packages/task-1', 'GET /api/packages/task-1',
    'GET /api/packages/task-1', 'POST /api/packages/task-1/access-ticket'
  ])
  assert.ok(calls.every(call => call.header.Authorization === 'owner-token'))
  assert.deepEqual(stages[1], ['downloading'])
  assert.deepEqual(progress, [25])
})

test('cancelling during a poll aborts it and discards its late completion', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const { client, calls, aborted } = harness([pending])
  const download = client.download(context)
  await tick()
  t.mock.timers.tick(2000)
  await tick()
  download.cancel()
  await assert.rejects(download.promise, { cancelled: true })
  assert.deepEqual(aborted, ['/api/packages/task-1'])
  calls[1].success({ statusCode: 200, data: { code: 0, data: ready } })
  await tick()
  assert.equal(calls.length, 2)
})

test('a different user cannot continue a pending poll or open a completed local download', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const { client, calls, user } = harness([pending, direct])
  const queued = client.download(context)
  await tick()
  user.id = 'next'
  t.mock.timers.tick(2000)
  await assert.rejects(queued.promise, { status: 401 })
  assert.equal(calls.length, 1)
  const directDownload = client.download(context)
  await tick()
  user.id = 'other'
  calls[2].success({ statusCode: 200, tempFilePath: 'previous-user.mp4' })
  await assert.rejects(directDownload.promise, { status: 401 })
})

test('a stalled task stops polling after 30 minutes and points to the desktop download list', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] })
  const { client, calls } = harness([pending, { ...pending, status: 'RUNNING' }])
  const transfer = client.download(context)
  await tick()
  t.mock.timers.tick(30 * 60 * 1000)
  await assert.rejects(transfer.promise, /电脑端「我的下载任务」/)
  assert.equal(calls.length, 2)
})

test('expired, failed, cancelled or mismatched tasks and invalid tickets never start a file transfer', async () => {
  for (const result of [
    { ...ready, expired: true }, { ...pending, status: 'FAILED' }, { ...pending, status: 'CANCELLED' },
    { ...ready, kind: 'PACKAGE' }, { ...ready, taskId: '../invalid' }, ready
  ]) {
    const { client, calls } = harness([result, { path: '//invalid' }])
    await assert.rejects(client.download(context).promise)
    assert.equal(calls.length, result === ready ? 2 : 1)
  }
})
