import { test } from 'node:test';
import assert from 'node:assert/strict';
import { FileCenter } from '../src/index.js';

const context = { scene: 'audit', businessId: 'case', problemId: 'problem' };
const fileId = 'a'.repeat(32);

function state(offset, size) {
  return { uploadId: 'task', status: 'UPLOADING', chunkSize: 8, confirmedOffset: offset, size };
}

function completed(name, size) {
  return {
    uploadId: 'task',
    status: 'COMPLETED',
    chunkSize: 8,
    confirmedOffset: size,
    file: { fileId, attName: name, attAddr: 'fc:' + fileId, size }
  };
}

function setup(config, handler) {
  const calls = [];
  const client = new FileCenter({
    baseUrl: '/api',
    getUserId: () => 'owner',
    getToken: () => 'session',
    storage: {
      getItem() { return null; },
      setItem() {},
      removeItem() {}
    },
    async transport(options) {
      const path = options.url.slice(4);
      if (path === '/config') {
        return {
          maxConcurrentFiles: 3,
          maxRetries: 1,
          extensions: ['mp4'],
          ...config
        };
      }
      calls.push({ path, options });
      return handler(path, options);
    }
  });
  return { client, calls };
}

function upload(client, file, progress = () => {}) {
  return new Promise((resolve, reject) => {
    client.upload(file, context, task => {
      if (task.status === 'uploading') progress(task.percent);
      if (task.status === 'failed') reject(task.error);
      if (task.status === 'completed') resolve(task.result);
    });
  });
}

function files(body) {
  return [...body.entries()].filter(([key]) => key === 'files');
}

test('batch parts keep slice order, report progress, and use the single endpoint for the tail', async () => {
  const file = new File(['aaaaaaaabbbbbbbbccccccccdddddddd'], 'batch.mp4');
  let confirmed = 0;
  const progress = [];
  const { client, calls } = setup({ batchUploadParts: 3 }, async (path, options) => {
    if (path === '/uploads/init') return state(0, 32);
    if (path === '/uploads/task/parts') {
      const entries = [...options.body.entries()];
      assert.deepEqual(entries.map(([key]) => key), ['startNumber', 'files', 'files', 'files']);
      assert.equal(entries[0][1], '1');
      assert.deepEqual(entries.slice(1).map(([, part]) => part.size), [8, 8, 8]);
      assert.deepEqual(await Promise.all(entries.slice(1).map(([, part]) => part.text())),
        ['aaaaaaaa', 'bbbbbbbb', 'cccccccc']);
      options.onProgress(0.5);
      confirmed = 24;
      return state(confirmed, 32);
    }
    if (path === '/uploads/task/parts/4') {
      assert.equal(options.body.get('file').size, 8);
      assert.equal(await options.body.get('file').text(), 'dddddddd');
      confirmed = 32;
      return state(confirmed, 32);
    }
    if (path === '/uploads/task/complete') return completed('batch.mp4', 32);
    throw new Error('unexpected ' + path);
  });

  assert.deepEqual(await upload(client, file, percent => progress.push(percent)), completed('batch.mp4', 32).file);
  assert.ok(progress.some(percent => percent >= 43 && percent < 100));
  assert.deepEqual(calls.map(call => call.path),
    ['/uploads/init', '/uploads/task/parts', '/uploads/task/parts/4', '/uploads/task/complete']);
});

test('configured batch size limits the request and missing advertisement stays on the old endpoint', async () => {
  const file = new File(['aaaaaaaabbbbbbbbcccccccc'], 'limit.mp4');
  let calls = 0;
  const configured = setup({ batchUploadParts: 2 }, async (path, options) => {
    if (path === '/uploads/init') return state(0, 24);
    if (path === '/uploads/task/parts') {
      calls++;
      assert.equal(options.body.get('startNumber'), '1');
      assert.equal(files(options.body).length, 2);
      return state(16, 24);
    }
    if (path === '/uploads/task/parts/3') {
      calls++;
      return state(24, 24);
    }
    if (path === '/uploads/task/complete') return completed('limit.mp4', 24);
    throw new Error('unexpected ' + path);
  });
  assert.deepEqual(await upload(configured.client, file), completed('limit.mp4', 24).file);
  assert.equal(calls, 2);

  const legacyFile = new File(['abcdefgh'], 'legacy.mp4');
  const legacyCalls = [];
  const legacy = setup({}, async path => {
    legacyCalls.push(path);
    if (path === '/uploads/init') return state(0, 8);
    if (path === '/uploads/task/parts/1') return state(8, 8);
    if (path === '/uploads/task/complete') return completed('legacy.mp4', 8);
    throw new Error('unexpected ' + path);
  });
  await upload(legacy.client, legacyFile);
  assert.deepEqual(legacyCalls,
    ['/uploads/init', '/uploads/task/parts/1', '/uploads/task/complete']);
});

test('a lost batch response resumes from the confirmed prefix without resending committed slices', async () => {
  const file = new File(['aaaaaaaabbbbbbbbccccccccdddddddd'], 'resume.mp4');
  let confirmed = 0;
  let batches = 0;
  const { client, calls } = setup({ batchUploadParts: 3 }, async (path, options) => {
    if (path === '/uploads/init') return state(0, 32);
    if (path === '/uploads/task') return state(confirmed, 32);
    if (path === '/uploads/task/parts') {
      batches++;
      assert.equal(options.body.get('startNumber'), String(batches));
      if (batches === 1) {
        assert.equal(files(options.body).length, 3);
        confirmed = 8;
        throw Object.assign(new Error('response lost'), { status: 503 });
      }
      assert.equal(files(options.body).length, 3);
      confirmed = 32;
      return state(confirmed, 32);
    }
    if (path === '/uploads/task/complete') return completed('resume.mp4', 32);
    throw new Error('unexpected ' + path);
  });

  assert.deepEqual(await upload(client, file), completed('resume.mp4', 32).file);
  assert.equal(batches, 2);
  assert.deepEqual(calls.map(call => call.path), [
    '/uploads/init',
    '/uploads/task/parts', '/uploads/task',
    '/uploads/task/parts', '/uploads/task/complete'
  ]);
});

test('a batch that includes the shorter final slice is accepted at the full file size', async () => {
  const file = new File(['aaaaaaaabbbbbbbbcc'], 'tail.mp4');
  const { client } = setup({ batchUploadParts: 3 }, async path => {
    if (path === '/uploads/init') return state(0, 18);
    if (path === '/uploads/task/parts') return state(18, 18);
    if (path === '/uploads/task/complete') return completed('tail.mp4', 18);
    throw new Error('unexpected ' + path);
  });
  assert.deepEqual(await upload(client, file), completed('tail.mp4', 18).file);
});

test('sequential tasks send one part per request even when batch uploads are configured', async () => {
  const file = new File(['aaaaaaaabbbbbbbbcccccccc'], 'sequential.mp4');
  let confirmed = 0;
  const { client, calls } = setup({ batchUploadParts: 3 }, async (path, options) => {
    if (path === '/uploads/init') {
      return { ...state(0, 24), uploadMode: 'SEQUENTIAL' };
    }
    const part = path.match(/^\/uploads\/task\/parts\/([123])$/);
    if (part) {
      assert.equal(options.body.has('files'), false);
      assert.equal(options.body.get('file').size, 8);
      confirmed += 8;
      return { ...state(confirmed, 24), uploadMode: 'SEQUENTIAL' };
    }
    if (path === '/uploads/task/complete') return completed('sequential.mp4', 24);
    throw new Error('unexpected ' + path);
  });

  assert.deepEqual(await upload(client, file), completed('sequential.mp4', 24).file);
  assert.deepEqual(calls.map(call => call.path), [
    '/uploads/init',
    '/uploads/task/parts/1',
    '/uploads/task/parts/2',
    '/uploads/task/parts/3',
    '/uploads/task/complete'
  ]);
});

test('different files still run concurrently while one file sends only one batch at a time', async () => {
  const shared = setup({ batchUploadParts: 3 }, async (path, options) => {
    if (path === '/uploads/init') {
      const id = 'task' + (++nextId);
      return { uploadId: id, status: 'UPLOADING', chunkSize: 8, confirmedOffset: 0, size: 16 };
    }
    const match = path.match(/^\/uploads\/(task\d+)(\/parts|\/complete)$/);
    if (!match) throw new Error('unexpected ' + path);
    const id = match[1];
    if (match[2] === '/parts') {
      assert.equal(active.has(id), false);
      active.add(id);
      activeCount++;
      maximum = Math.max(maximum, activeCount);
      assert.equal(options.body.get('startNumber'), '1');
      assert.equal(files(options.body).length, 2);
      await new Promise(resolve => setTimeout(resolve, 20));
      active.delete(id);
      activeCount--;
      return { uploadId: id, status: 'UPLOADING', chunkSize: 8, confirmedOffset: 16, size: 16 };
    }
    const completedId = 'f' + id.slice(4);
    return {
      uploadId: id,
      status: 'COMPLETED',
      chunkSize: 8,
      confirmedOffset: 16,
      file: { fileId: completedId, attName: 'multi.mp4', attAddr: 'fc:' + completedId, size: 16 }
    };
  });
  let nextId = 0;
  let activeCount = 0;
  let maximum = 0;
  const active = new Set();

  const filesToUpload = ['one.mp4', 'two.mp4', 'three.mp4', 'four.mp4']
    .map(name => new File(['aaaaaaaabbbbbbbb'], name));
  const results = await Promise.all(filesToUpload.map(file => upload(shared.client, file)));
  assert.equal(maximum, 3);
  assert.equal(shared.calls.filter(call => call.path.endsWith('/parts')).length, 4);
  assert.equal(results.length, 4);
});
