import { test } from 'node:test';
import assert from 'node:assert/strict';
import { FileCenter } from '../src/index.js';

const context = { scene: 'audit', businessId: 'case', problemId: 'problem' };
const fileId = 'a'.repeat(32);

function partLength(number, size, chunkSize) {
  return Math.min(chunkSize, size - (number - 1) * chunkSize);
}

function uploadState(size, chunkSize, numbers, values = {}) {
  const uploadedParts = [...new Set(numbers)].sort((left, right) => left - right);
  let confirmedOffset = 0;
  let uploadedBytes = 0;
  for (const number of uploadedParts) {
    uploadedBytes += partLength(number, size, chunkSize);
  }
  let next = 1;
  const uploaded = new Set(uploadedParts);
  while (uploaded.has(next)) {
    confirmedOffset += partLength(next, size, chunkSize);
    next++;
  }
  return {
    uploadId: 'task',
    status: 'UPLOADING',
    chunkSize,
    confirmedOffset,
    uploadedParts,
    uploadedBytes,
    uploadMode: uploadedParts.length ? 'STAGED' : 'AUTO',
    ...values
  };
}

function completed(name, size) {
  return {
    uploadId: 'task',
    status: 'COMPLETED',
    chunkSize: 8,
    confirmedOffset: size,
    uploadedBytes: size,
    uploadedParts: [],
    uploadMode: 'STAGED',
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
          instantUploadEnabled: false,
          resumeEnabled: false,
          batchUploadParts: 3,
          parallelUploadParts: 3,
          ...config
        };
      }
      calls.push({ path, options });
      return handler(path, options);
    }
  });
  return { client, calls };
}

function upload(client, file, trace = () => {}) {
  return new Promise((resolve, reject) => {
    const task = client.upload(file, context, current => {
      trace(current);
      if (current.status === 'failed') reject(current.error);
      if (current.status === 'completed') resolve(current.result);
      if (current.status === 'cancelled') resolve(null);
    });
    trace(task);
  });
}

function stagedNumber(path) {
  return Number(path.match(/\/staged-parts\/(\d+)$/)?.[1]);
}

function delay(milliseconds) {
  return new Promise(resolve => setTimeout(resolve, milliseconds));
}

test('one full part uses the in-place upload path even when parallel uploads are enabled', async () => {
  const file = new File(['abcdefgh'], 'small.mp4');
  const { client, calls } = setup({}, path => {
    if (path === '/uploads/init') return uploadState(file.size, 8, []);
    if (path === '/uploads/task/parts/1') {
      return uploadState(file.size, 8, [], { confirmedOffset: file.size, uploadMode: 'SEQUENTIAL' });
    }
    if (path === '/uploads/task/complete') return completed(file.name, file.size);
    throw new Error('unexpected ' + path);
  });
  await upload(client, file);
  assert.deepEqual(calls.map(call => call.path), ['/uploads/init', '/uploads/task/parts/1', '/uploads/task/complete']);
});

test('staged parts run concurrently, finish out of order, and complete by part number', async () => {
  const content = 'abcdefghijklmnopqrstuvwxyz123456';
  const file = new File([content], 'parallel.mp4');
  const size = content.length;
  const chunkSize = 8;
  const uploaded = new Set();
  const started = [];
  const finished = [];
  let active = 0;
  let peak = 0;
  const delays = { 1: 70, 2: 10, 3: 30, 4: 20 };
  const { client, calls } = setup({}, async (path, options) => {
    if (path === '/uploads/init') return uploadState(size, chunkSize, uploaded);
    if (path.startsWith('/uploads/task/staged-parts/')) {
      const number = stagedNumber(path);
      started.push(number);
      assert.equal(await options.body.get('file').text(),
        content.slice((number - 1) * chunkSize, number * chunkSize));
      active++;
      peak = Math.max(peak, active);
      await delay(delays[number]);
      uploaded.add(number);
      finished.push(number);
      active--;
      return uploadState(size, chunkSize, uploaded);
    }
    if (path === '/uploads/task/complete') {
      assert.equal(uploaded.size, 4);
      return completed('parallel.mp4', size);
    }
    throw new Error('unexpected ' + path);
  });

  assert.deepEqual(await upload(client, file), completed('parallel.mp4', size).file);
  assert.equal(peak, 3);
  assert.deepEqual(started, [1, 2, 3, 4]);
  assert.notEqual(finished[0], 1);
  assert.deepEqual(calls.filter(call => call.path.includes('/staged-parts/'))
    .map(call => stagedNumber(call.path)).sort(), [1, 2, 3, 4]);
  assert.equal(calls.at(-1).path, '/uploads/task/complete');
});

test('resume skips uploaded staged parts and uploadedBytes fallback skips its prefix', async () => {
  const firstFile = new File(['aaaaaaaa' + 'bbbbbbbb' + 'cccccccc' + 'dddddddd'], 'resume.mp4');
  const firstUploaded = new Set([2]);
  const firstStarted = [];
  const first = setup({}, (path, options) => {
    if (path === '/uploads/init') return uploadState(32, 8, firstUploaded);
    if (path.startsWith('/uploads/task/staged-parts/')) {
      const number = stagedNumber(path);
      firstStarted.push(number);
      firstUploaded.add(number);
      return uploadState(32, 8, firstUploaded);
    }
    if (path === '/uploads/task/complete') return completed('resume.mp4', 32);
    throw new Error('unexpected ' + path);
  });
  await upload(first.client, firstFile);
  assert.deepEqual([...firstStarted].sort(), [1, 3, 4]);

  const secondFile = new File(['eeeeeeee' + 'ffffffff' + 'gggggggg' + 'hhhhhhhh'], 'fallback.mp4');
  const secondStarted = [];
  const secondUploaded = new Set([1, 2]);
  const second = setup({ parallelUploadParts: 2 }, (path, options) => {
    if (path === '/uploads/init') {
      return uploadState(32, 8, [], { uploadedParts: undefined, uploadedBytes: 16 });
    }
    if (path.startsWith('/uploads/task/staged-parts/')) {
      const number = stagedNumber(path);
      secondStarted.push(number);
      assert.ok(number >= 3);
      secondUploaded.add(number);
      return uploadState(32, 8, secondUploaded);
    }
    if (path === '/uploads/task/complete') return completed('fallback.mp4', 32);
    throw new Error('unexpected ' + path);
  });
  await upload(second.client, secondFile);
  assert.deepEqual([...secondStarted].sort(), [3, 4]);
});

test('a lost staged response checks uploadedParts and does not rewrite the part', async () => {
  const file = new File(['abcdefgh' + 'ijklmnop'], 'lost-response.mp4');
  const uploaded = new Set();
  const attempts = new Map();
  const { client, calls } = setup({ parallelUploadParts: 2 }, async (path, options) => {
    if (path === '/uploads/init') return uploadState(16, 8, uploaded);
    if (path === '/uploads/task') return uploadState(16, 8, uploaded);
    if (path.startsWith('/uploads/task/staged-parts/')) {
      const number = stagedNumber(path);
      attempts.set(number, (attempts.get(number) || 0) + 1);
      uploaded.add(number);
      if (number === 1 && attempts.get(1) === 1) {
        throw Object.assign(new Error('response lost'), { status: 0 });
      }
      return uploadState(16, 8, uploaded);
    }
    if (path === '/uploads/task/complete') return completed('lost-response.mp4', 16);
    throw new Error('unexpected ' + path);
  });

  await upload(client, file);
  assert.equal(attempts.get(1), 1);
  assert.equal(attempts.get(2), 1);
  assert.deepEqual(calls.map(call => call.path), [
    '/uploads/init',
    '/uploads/task/staged-parts/1',
    '/uploads/task/staged-parts/2',
    '/uploads/task',
    '/uploads/task/complete'
  ]);
});

test('a 409 for an uncommitted closed part retries the same part after refresh', async () => {
  const file = new File(['abcdefgh' + 'ijklmnop'], 'retry.mp4');
  const uploaded = new Set();
  const attempts = new Map();
  const { client } = setup({ parallelUploadParts: 2, maxRetries: 1 }, (path) => {
    if (path === '/uploads/init') return uploadState(16, 8, uploaded);
    if (path === '/uploads/task') return uploadState(16, 8, uploaded);
    if (path === '/uploads/task/staged-parts/1') {
      attempts.set(1, (attempts.get(1) || 0) + 1);
      if (attempts.get(1) === 1) throw Object.assign(new Error('conflict'), { status: 409 });
      uploaded.add(1);
      return uploadState(16, 8, uploaded);
    }
    if (path === '/uploads/task/staged-parts/2') {
      uploaded.add(2);
      return uploadState(16, 8, uploaded);
    }
    if (path === '/uploads/task/complete') return completed('retry.mp4', 16);
    throw new Error('unexpected ' + path);
  });

  await upload(client, file);
  assert.equal(attempts.get(1), 2);
});

test('a permanent staged error aborts every in-flight request and stops scheduling', async () => {
  const file = new File(['12345678' + 'abcdefgh' + 'ijklmnop' + 'qrstuvwx'], 'fail.mp4');
  const signals = [];
  let started = 0;
  let allowFailure;
  const allStarted = new Promise(resolve => { allowFailure = resolve; });
  const { client, calls } = setup({}, (path, options) => {
    if (path === '/uploads/init') return uploadState(32, 8, []);
    if (!path.startsWith('/uploads/task/staged-parts/')) throw new Error('unexpected ' + path);
    const number = stagedNumber(path);
    signals[number] = options.signal;
    started++;
    if (started === 3) allowFailure();
    if (number === 1) {
      return allStarted.then(() => {
        throw Object.assign(new Error('part rejected'), { status: 422 });
      });
    }
    return new Promise((resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(
        Object.assign(new Error('request aborted'), { status: 0 })
      ));
    });
  });

  await assert.rejects(upload(client, file), /part rejected/);
  assert.ok(signals[1].aborted);
  assert.ok(signals[2].aborted);
  assert.ok(signals[3].aborted);
  assert.equal(calls.some(call => call.path.endsWith('/staged-parts/4')), false);
});

test('pause aborts all active staged part requests without scheduling remaining parts', async () => {
  const file = new File(['12345678' + 'abcdefgh' + 'ijklmnop' + 'qrstuvwx'], 'pause.mp4');
  const signals = [];
  let started = 0;
  let releaseStart;
  const allStarted = new Promise(resolve => { releaseStart = resolve; });
  const { client, calls } = setup({}, (path, options) => {
    if (path === '/uploads/init') return uploadState(32, 8, []);
    if (path === '/uploads/task' && options.method === 'DELETE') return null;
    if (!path.startsWith('/uploads/task/staged-parts/')) throw new Error('unexpected ' + path);
    signals.push(options.signal);
    started++;
    if (started === 3) releaseStart();
    return new Promise((resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(
        Object.assign(new Error('request aborted'), { status: 0 })
      ));
    });
  });

  let task;
  const pending = upload(client, file, current => { task = current; });
  await allStarted;
  task.pause();
  await delay(10);
  assert.equal(task.status, 'paused');
  assert.equal(signals.length, 3);
  assert.ok(signals.every(signal => signal.aborted));
  assert.equal(calls.some(call => call.path.endsWith('/staged-parts/4')), false);
  await task.cancel();
  await pending.catch(() => {});
});

test('cancel aborts all active staged part requests', async () => {
  const file = new File(['12345678' + 'abcdefgh'], 'cancel.mp4');
  const signals = [];
  let started = 0;
  let releaseStart;
  const allStarted = new Promise(resolve => { releaseStart = resolve; });
  const { client } = setup({ parallelUploadParts: 2 }, (path, options) => {
    if (path === '/uploads/init') return uploadState(16, 8, []);
    if (path === '/uploads/task' && options.method === 'DELETE') return null;
    if (!path.startsWith('/uploads/task/staged-parts/')) throw new Error('unexpected ' + path);
    signals.push(options.signal);
    started++;
    if (started === 2) releaseStart();
    return new Promise((resolve, reject) => {
      options.signal.addEventListener('abort', () => reject(
        Object.assign(new Error('request aborted'), { status: 0 })
      ));
    });
  });

  let task;
  const pending = upload(client, file, current => { task = current; });
  await allStarted;
  await task.cancel();
  assert.equal(task.status, 'cancelled');
  assert.equal(signals.length, 2);
  assert.ok(signals.every(signal => signal.aborted));
  await pending.catch(() => {});
});

test('aggregated progress includes multiple in-flight parts and stays monotonic', async () => {
  const file = new File(['abcdefghijklmnopqrstuvwxyz1234567890ABCD'], 'progress.mp4');
  const size = file.size;
  const uploaded = new Set();
  const controls = new Map();
  let autoResolve = false;
  const { client } = setup({}, (path, options) => {
    if (path === '/uploads/init') return uploadState(size, 8, uploaded);
    if (path.startsWith('/uploads/task/staged-parts/')) {
      const number = stagedNumber(path);
      if (autoResolve) {
        uploaded.add(number);
        return uploadState(size, 8, uploaded);
      }
      return new Promise(resolve => controls.set(number, { resolve, options }));
    }
    if (path === '/uploads/task/complete') return completed('progress.mp4', size);
    throw new Error('unexpected ' + path);
  });

  const percentages = [];
  const pending = upload(client, file, task => {
    if (task.status === 'uploading') percentages.push(task.percent);
  });
  while (controls.size < 3) await delay(1);
  const initial = percentages.at(-1);
  controls.get(1).options.onProgress(0.5);
  const first = percentages.at(-1);
  controls.get(2).options.onProgress(0.5);
  const second = percentages.at(-1);
  controls.get(3).options.onProgress(0.5);
  const third = percentages.at(-1);
  assert.ok(first > initial);
  assert.ok(second > first);
  assert.ok(third > second);
  assert.ok(percentages.every((value, index) => index === 0 || value >= percentages[index - 1]));

  autoResolve = true;
  for (const [number, control] of controls) {
    uploaded.add(number);
    control.resolve(uploadState(size, 8, uploaded));
  }
  await pending;
  assert.ok(percentages.every((value, index) => index === 0 || value >= percentages[index - 1]));
});

test('a response that confirms another in-flight part counts its bytes only once', async () => {
  const file = new File(['abcdefghABCDEFGHabcdefgh'], 'overlap.mp4');
  let release;
  const pendingResponses = new Promise(resolve => { release = resolve; });
  const { client } = setup({}, async (path, options) => {
    if (path === '/uploads/init') return uploadState(file.size, 8, []);
    if (path === '/uploads/task/complete') return completed(file.name, file.size);
    const number = stagedNumber(path);
    if (number <= 2) options.onProgress(1);
    if (number === 1) return uploadState(file.size, 8, [1, 2]);
    await pendingResponses;
    return uploadState(file.size, 8, number === 2 ? [2] : [1, 2, 3]);
  });

  let percent;
  const pending = upload(client, file, task => { percent = task.percent; });
  await delay(0);
  const beforeThird = percent;
  release();
  await pending;
  assert.equal(beforeThird, Math.floor(10 + 88 * 16 / file.size));
  assert.equal(percent, 100);
});

test('a 409 followed by SEQUENTIAL stops staged requests and resumes at the confirmed offset', async () => {
  const file = new File(['abcdefghABCDEFGHabcdefghABCDEFGH'], 'fallback.mp4');
  const aborted = [];
  const { client, calls } = setup({}, (path, options) => {
    if (path === '/uploads/init') return uploadState(file.size, 8, []);
    if (path === '/uploads/task/staged-parts/1') throw Object.assign(new Error('conflict'), { status: 409 });
    if (path.startsWith('/uploads/task/staged-parts/')) {
      return new Promise((resolve, reject) => {
        options.signal.addEventListener('abort', () => {
          aborted.push(stagedNumber(path));
          reject(new Error('aborted'));
        });
      });
    }
    if (path === '/uploads/task') {
      return uploadState(file.size, 8, [], { uploadMode: 'SEQUENTIAL', confirmedOffset: 8 });
    }
    const part = path.match(/^\/uploads\/task\/parts\/([234])$/);
    if (part) {
      assert.deepEqual([...aborted].sort(), [2, 3]);
      assert.equal(options.body.has('files'), false);
      const number = Number(part[1]);
      assert.equal(options.body.get('file').size, 8);
      return uploadState(file.size, 8, [], {
        uploadMode: 'SEQUENTIAL',
        confirmedOffset: number * 8
      });
    }
    if (path === '/uploads/task/complete') return completed(file.name, file.size);
    throw new Error('unexpected ' + path);
  });

  await upload(client, file);
  assert.deepEqual(calls.filter(call => call.path.includes('/staged-parts/')).map(call => stagedNumber(call.path)),
    [1, 2, 3]);
});

test('SEQUENTIAL upload mode never mixes staged and sequential part endpoints', async () => {
  const file = new File(['abcdefgh' + 'ijklmnop'], 'sequential.mp4');
  const { client, calls } = setup({ parallelUploadParts: 3 }, (path, options) => {
    if (path === '/uploads/init') {
      return uploadState(16, 8, [], { uploadMode: 'SEQUENTIAL' });
    }
    const part = path.match(/^\/uploads\/task\/parts\/([12])$/);
    if (part) {
      assert.equal(options.body.has('files'), false);
      assert.equal(options.body.get('file').size, 8);
      const number = Number(part[1]);
      return uploadState(16, 8, [], {
        uploadMode: 'SEQUENTIAL',
        confirmedOffset: number * 8
      });
    }
    if (path === '/uploads/task/complete') {
      return { ...completed('sequential.mp4', 16), uploadMode: 'SEQUENTIAL' };
    }
    throw new Error('unexpected ' + path);
  });

  await upload(client, file);
  assert.equal(calls.some(call => call.path.includes('/staged-parts/')), false);
  assert.deepEqual(calls.map(call => call.path), [
    '/uploads/init',
    '/uploads/task/parts/1',
    '/uploads/task/parts/2',
    '/uploads/task/complete'
  ]);
});

test('STAGED resume stays on staged parts when parallelism is disabled', async () => {
  const file = new File(['abcdefgh' + 'ijklmnop'], 'resume-disabled.mp4');
  const uploaded = new Set([1]);
  const { client, calls } = setup({ parallelUploadParts: 1 }, (path) => {
    if (path === '/uploads/init') {
      return uploadState(16, 8, uploaded, { uploadMode: 'STAGED' });
    }
    if (path === '/uploads/task/staged-parts/2') {
      uploaded.add(2);
      return uploadState(16, 8, uploaded, { uploadMode: 'STAGED' });
    }
    if (path === '/uploads/task/complete') return completed('resume-disabled.mp4', 16);
    throw new Error('unexpected ' + path);
  });

  await upload(client, file);
  assert.equal(calls.some(call => call.path.includes('/parts/')), false);
  assert.deepEqual(calls.map(call => call.path), [
    '/uploads/init', '/uploads/task/staged-parts/2', '/uploads/task/complete'
  ]);
});
