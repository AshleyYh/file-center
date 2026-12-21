import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { FileCenter } from '../src/index.js';

const context = { scene: 'audit', businessId: 'case', problemId: 'problem' };
const file = new File(['abcdefgh'], 'same.mp4');
const initial = { status: 'UPLOADING', uploadId: 'task', chunkSize: 4, confirmedOffset: 0 };
const fileId = 'a'.repeat(32);
const completed = {
  ...initial,
  status: 'COMPLETED',
  file: { fileId, attName: file.name, attAddr: 'fc:' + fileId, size: 8 }
};

function setup(handler) {
  const cache = new Map();
  const calls = [];
  function client(owner = 'first') {
    return new FileCenter({
      baseUrl: '/api',
      getUserId: () => owner,
      getToken: () => 'current-session',
      storage: {
        getItem: key => cache.get(key),
        setItem: (key, value) => cache.set(key, value),
        removeItem: key => cache.delete(key)
      },
      async transport(options) {
        const path = options.url.slice(4);
        if (path === '/config') return { maxConcurrentFiles: 3, maxRetries: 1, extensions: ['mp4'] };
        calls.push(path);
        return handler(path, options);
      }
    });
  }
  return { client, calls, cache };
}

function upload(client) {
  return new Promise((resolve, reject) => {
    client.upload(file, context, task => {
      if (task.status === 'failed') reject(task.error);
      if (task.status === 'completed') resolve(task.result);
    });
  });
}

test('lost part and complete responses use the confirmed server offset', async () => {
  let state = initial;
  const { client, calls, cache } = setup((path, options) => {
    if (path === '/uploads/init') {
      assert.equal(options.body.sha256, createHash('sha256').update('abcdefgh').digest('hex'));
      return state;
    }
    if (path === '/uploads/task') return state;
    if (path === '/uploads/task/parts/1') state = { ...initial, confirmedOffset: 4 };
    if (path === '/uploads/task/parts/2') return { ...initial, confirmedOffset: 8 };
    if (path === '/uploads/task/complete') state = completed;
    throw Object.assign(new Error('interrupted'), { status: 0 });
  });
  assert.deepEqual(await upload(client()), completed.file);
  assert.deepEqual(calls, [
    '/uploads/init', '/uploads/task/parts/1', '/uploads/task',
    '/uploads/task/parts/2', '/uploads/task/complete', '/uploads/task'
  ]);
  assert.equal(cache.size, 0);
});

test('same-name tasks use independent cancellation handles and at most three run at once', async () => {
  const ids = new Set();
  let active = 0;
  let maximum = 0;
  const { client } = setup(async (path, { body }) => {
    assert.equal(path, '/uploads/init');
    ids.add(body.requestId);
    active++;
    maximum = Math.max(maximum, active);
    await new Promise(resolve => setTimeout(resolve, 20));
    active--;
    return completed;
  });
  const shared = client();
  await Promise.all(Array.from({ length: 5 }, () => upload(shared)));
  assert.equal(maximum, 3);
  assert.equal(ids.size, 5);
});

test('reselection resumes only under the original user and retries retain the request ID', async () => {
  const ids = [];
  const { client, cache } = setup((path, { body }) => {
    assert.equal(path, '/uploads/init');
    ids.push(body.requestId);
    if (ids.length === 1) throw new Error('interrupted');
    return completed;
  });
  await assert.rejects(upload(client()), /interrupted/);
  assert.equal(cache.size, 1);
  await upload(client('another'));
  await upload(client());
  assert.notEqual(ids[0], ids[1]);
  assert.equal(ids[0], ids[2]);
  assert.equal(cache.size, 0);
});

test('cancelling a running part aborts the request and prevents subsequent writes', async () => {
  let started;
  const part = new Promise(resolve => { started = resolve; });
  const { client, calls, cache } = setup((path, { signal, method }) => {
    if (method === 'DELETE') return null;
    if (path === '/uploads/init') return initial;
    return new Promise((resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('cancelled')));
      started(signal);
    });
  });
  const task = client().upload(file, context);
  const signal = await part;
  await task.cancel();
  assert.ok(signal.aborted);
  assert.equal(task.status, 'cancelled');
  assert.equal(cache.size, 0);
  assert.deepEqual(calls, ['/uploads/init', '/uploads/task/parts/1', '/uploads/task']);
});

test('a completed task requires valid file metadata', async () => {
  const { client } = setup(() => ({ ...completed, file: null }));
  await assert.rejects(upload(client()), /上传结果缺少文件信息/);
});

test('package listing uses only the paging and status filters and forwards cancellation', async () => {
  const controller = new AbortController();
  const result = { page: 1, size: 10, total: 1, items: [{ taskId: 'archive', status: 'RUNNING' }] };
  const { client, calls } = setup((path, { method, signal }) => {
    assert.equal(method, 'GET');
    if (!signal) return result;
    assert.equal(signal, controller.signal);
    return new Promise((resolve, reject) => {
      signal.addEventListener('abort', () => reject(new Error('aborted')));
    });
  });
  const sdk = client();
  assert.deepEqual(await sdk.listPackages(), result);
  const pending = sdk.listPackages({ page: 2, size: 20, status: 'RUNNING&other=1', owner: 'other' }, controller.signal);
  controller.abort();
  await assert.rejects(pending, /aborted/);
  assert.deepEqual(calls, ['/packages?page=1&size=10&status=', '/packages?page=2&size=20&status=RUNNING%26other%3D1']);
});

test('a package list response is discarded when the signed-in account changes', async () => {
  const { client } = setup(() => ({ items: [{ taskId: 'private' }] }));
  const sdk = client();
  const pending = sdk.listPackages({ status: 'EXPIRED' });
  sdk.getUserId = () => 'another';
  await assert.rejects(pending, /登录状态已变更/);
});
