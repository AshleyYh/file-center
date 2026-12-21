import { test } from 'node:test';
import assert from 'node:assert/strict';
import { FileCenter } from '../src/index.js';

const context = { scene: 'audit', businessId: 'case', problemId: 'problem' };
const reference = 'fc:' + 'a'.repeat(32);
const ticket = { path: '/content/sample-123', expiresIn: 600 };
const link = { url: '/api/content/sample-123', expiresIn: 600 };
const queued = { kind: 'FILE', mode: 'ASYNC', status: 'PENDING', taskId: 'new', notice: '后台处理中' };

function client(transport) {
  return new FileCenter({ baseUrl: '/api/', getUserId: () => 'owner', getToken: () => 'session', transport });
}

test('automatic download accepts a direct ticket or a single file task without changing access or preview', async () => {
  const requests = [];
  const sdk = client(({ url, method, body }) => {
    assert.equal(url, '/api/access-ticket');
    assert.equal(method, 'POST');
    requests.push(body);
    return body.fileUrl === reference && body.mode === 'AUTO' ? queued : ticket;
  });
  assert.deepEqual(await sdk.download(context, 'old'), link);
  assert.deepEqual(await sdk.download(context, reference), { task: queued });
  assert.deepEqual(await sdk.access(context, reference, 'preview'), link);
  assert.deepEqual(await sdk.access(context, reference, 'download'), link);
  assert.deepEqual(requests, [
    { ...context, fileUrl: 'old', purpose: 'download', mode: 'AUTO' },
    { ...context, fileUrl: reference, purpose: 'download', mode: 'AUTO' },
    { ...context, fileUrl: reference, purpose: 'preview' },
    { ...context, fileUrl: reference, purpose: 'download' }
  ]);
});

test('file retries use only the prior task ID and completed tasks download through the common ticket endpoint', async () => {
  const controller = new AbortController();
  const replies = [queued, ticket, ticket];
  const paths = [];
  const sdk = client(({ url, method, body, signal }) => {
    assert.equal(signal, controller.signal);
    assert.equal(method, 'POST');
    assert.equal(body, null);
    paths.push(url);
    return replies.shift();
  });
  assert.deepEqual(await sdk.retryDownload('a/b', controller.signal), { task: queued });
  assert.deepEqual(await sdk.retryDownload('old', controller.signal), link);
  assert.deepEqual(await sdk.packageTicket('new', controller.signal), link);
  assert.deepEqual(paths, ['/api/packages/a%2Fb/retry', '/api/packages/old/retry', '/api/packages/new/access-ticket']);
});

test('only valid relative tickets and active single file tasks are accepted', async () => {
  for (const reply of [null, { path: '//external/content/id' }, { path: '/content/../id' },
    { path: ['/content/id'] }, { ...queued, kind: 'PACKAGE' }, { ...queued, status: 'FAILED' },
    { ...queued, expired: true }, { ...queued, taskId: '' }]) {
    const sdk = client(() => reply);
    await assert.rejects(sdk.download(context, reference), /无效/);
    await assert.rejects(sdk.retryDownload('old'), /无效/);
  }
  await assert.rejects(client(() => queued).access(context, reference, 'preview'), /文件访问链接无效/);
});

test('automatic download and retry discard responses after cancellation, account changes or logout', async () => {
  for (const reply of [ticket, queued]) {
    const sdk = client(() => reply);
    const controller = new AbortController();
    const interrupted = sdk.download(context, reference, controller.signal);
    controller.abort();
    await assert.rejects(interrupted, /请求已中止/);
    const switched = sdk.retryDownload('old');
    sdk.getUserId = () => 'other';
    await assert.rejects(switched, /登录状态已变更/);
    const loggedOut = sdk.download(context, reference);
    sdk.getToken = () => '';
    await assert.rejects(loggedOut, /登录状态已变更/);
  }
});
