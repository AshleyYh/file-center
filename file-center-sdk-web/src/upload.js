import { Sha256 } from './sha256.js';
import { wait } from './request.js';

const MAX_PARALLEL_UPLOAD_PARTS = 50;

function newId() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  return Array.from(bytes, value => ('0' + value.toString(16)).slice(-2)).join('');
}

function readBytes(blob) {
  if (blob.arrayBuffer) return blob.arrayBuffer();
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result);
    reader.onerror = () => reject(new Error('文件读取失败，请重新选择'));
    reader.readAsArrayBuffer(blob);
  });
}

async function digest(file, signal, onProgress) {
  const hash = new Sha256();
  // Small reads keep the UI responsive and avoid allocating a multi-GB ArrayBuffer.
  const readSize = 512 * 1024;
  for (let start = 0; start < file.size; start += readSize) {
    const end = Math.min(start + readSize, file.size);
    const bytes = await readBytes(file.slice(start, end));
    if (signal.aborted) throw new Error('读取已中止');
    if (bytes.byteLength !== end - start) throw new Error('文件已发生变化，请重新选择');
    hash.update(new Uint8Array(bytes));
    onProgress(Math.floor(end * 100 / file.size));
  }
  return hash.hex();
}

// The local checkpoint contains IDs only. Confirm the offset with the server on every resume.
function checkpointKey(client, owner, context, file, sha256) {
  const fields = [client.baseUrl, owner, context.scene, context.businessId,
    context.problemId, file.name, file.size, sha256];
  const bytes = new TextEncoder().encode(JSON.stringify(fields));
  return 'file-center:upload:' + new Sha256().update(bytes).hex();
}

function validate(file, config) {
  if (!file.size) throw new Error('文件为空');
  if (file.size > config.maxFileSize) throw new Error('文件超过允许的大小');
  const extension = file.name.split('.').pop().toLowerCase();
  if (config.extensions && !config.extensions.includes(extension)) {
    throw new Error('不支持此文件格式');
  }
}

function partSize(number, fileSize, chunkSize) {
  const start = (number - 1) * chunkSize;
  return Math.min(chunkSize, fileSize - start);
}

function uploadedPartNumbers(task, fileSize, chunkSize) {
  const totalParts = Math.ceil(fileSize / chunkSize);
  const numbers = new Set();
  if (Array.isArray(task.uploadedParts)) {
    for (const value of task.uploadedParts) {
      const number = Number(value);
      if (Number.isInteger(number) && number >= 1 && number <= totalParts) {
        numbers.add(number);
      }
    }
  } else {
    const uploadedBytes = Number(task.uploadedBytes);
    if (Number.isSafeInteger(uploadedBytes) && uploadedBytes >= 0) {
      let covered = 0;
      for (let number = 1; number <= totalParts; number++) {
        covered += partSize(number, fileSize, chunkSize);
        if (uploadedBytes < covered) break;
        numbers.add(number);
      }
    }
  }
  const confirmedOffset = Number(task.confirmedOffset);
  if (Number.isSafeInteger(confirmedOffset) && confirmedOffset > 0) {
    let end = 0;
    for (let number = 1; number <= totalParts; number++) {
      end += partSize(number, fileSize, chunkSize);
      if (end > confirmedOffset) break;
      numbers.add(number);
    }
  }
  return numbers;
}

export class UploadTask {
  constructor(client, file, context, onChange) {
    this.client = client;
    this.file = file;
    this.context = { ...context };
    this.owner = client.getUserId();
    this.onChange = onChange;
    this.status = 'queued';
    this.percent = 0;
    this.hashPercent = 0;
    this.retries = 3;
    this.batchUploadParts = 1;
    this.parallelUploadParts = 1;
    this.activeControllers = new Set();
  }

  update(status, values = {}) {
    this.status = status;
    Object.assign(this, values);
    if (this.onChange) this.onChange(this);
  }

  pause() {
    if (['cancelled', 'completed', 'paused', 'failed'].includes(this.status)) return;
    this.stop();
    this.update('paused');
  }

  resume() {
    if (this.status !== 'paused' && this.status !== 'failed') return;
    this.update('queued', { error: null });
    this.client.enqueue(this);
  }

  stop() {
    const index = this.client.pending.indexOf(this);
    if (index >= 0) this.client.pending.splice(index, 1);
    if (this.controller) this.controller.abort();
    for (const controller of this.activeControllers) controller.abort();
  }

  // A paused task keeps its own slot until its form is closed or it is cancelled.
  detach() {
    this.onChange = null;
    this.pause();
    this.releaseSlot();
  }

  releaseSlot() {
    if (this.client.activeUploads.get(this.key) === this) this.client.activeUploads.delete(this.key);
    this.key = null;
  }

  async cancel() {
    if (this.status === 'completed' || this.status === 'cancelled') return;
    this.stop();
    this.update('cancelled');
    this.clearCheckpoint();
    this.releaseSlot();
    if (this.uploadId) {
      await this.client.send(this.path, { method: 'DELETE', owner: this.owner });
    }
  }

  get path() {
    return '/uploads/' + encodeURIComponent(this.uploadId);
  }

  readCheckpoint() {
    if (!this.client.storage || !this.persist) return {};
    try {
      return JSON.parse(this.client.storage.getItem(this.key)) || {};
    } catch (error) {
      return {};
    }
  }

  saveCheckpoint() {
    if (!this.client.storage || !this.persist) return;
    try {
      this.client.storage.setItem(this.key, JSON.stringify({ requestId: this.requestId }));
    } catch (error) {
      // In private mode, the same task can still resume from its in-memory IDs.
    }
  }

  clearCheckpoint() {
    if (this.requestId && this.readCheckpoint().requestId === this.requestId) {
      try {
        this.client.storage.removeItem(this.key);
      } catch (error) {
        // Unavailable storage does not invalidate a completed upload.
      }
    }
    this.requestId = null;
  }

  async send(signal, path, options = {}) {
    for (let attempt = 0; ; attempt++) {
      try {
        return await this.client.send(path, { ...options, owner: this.owner, signal });
      } catch (error) {
        const transient = [0, 408, 429].includes(error.status) || error.status >= 500;
        // A missing response does not imply a failed write. Query progress before resending.
        if (!signal.aborted && options.offset !== undefined &&
            (transient || error.status === 409)) {
          const current = await this.send(signal, this.path);
          if (current.status !== 'UPLOADING' || current.confirmedOffset > options.offset) return current;
        }
        if (signal.aborted || !transient || attempt >= this.retries) throw error;
        await wait(Math.min(8000, 500 * Math.pow(2, attempt)), signal);
      }
    }
  }

  async queryState(signal) {
    for (let attempt = 0; ; attempt++) {
      try {
        const task = await this.client.send(this.path, { owner: this.owner, signal });
        if (!task || task.uploadId !== this.uploadId) throw new Error('上传任务信息不一致');
        return task;
      } catch (error) {
        const transient = [0, 408, 429].includes(error.status) || error.status >= 500;
        if (signal.aborted || !transient || attempt >= this.retries) throw error;
        await wait(Math.min(8000, 500 * Math.pow(2, attempt)), signal);
      }
    }
  }

  partUploaded(task, number) {
    if (task.status === 'COMPLETED') return true;
    return uploadedPartNumbers(task, this.file.size, Number(task.chunkSize)).has(number);
  }

  async uploadStagedPart(signal, number, chunkSize, onProgress) {
    const start = (number - 1) * chunkSize;
    const end = Math.min(start + chunkSize, this.file.size);
    for (let attempt = 0; ; attempt++) {
      if (signal.aborted) throw new Error('请求已中止');
      const body = new FormData();
      body.append('file', this.file.slice(start, end), this.file.name);
      try {
        const task = await this.client.send(this.path + '/staged-parts/' + number, {
          method: 'POST', body, onProgress, owner: this.owner, signal
        });
        if (!task || task.uploadId !== this.uploadId) throw new Error('上传任务信息不一致');
        return task;
      } catch (error) {
        const transient = [0, 408, 429].includes(error.status) || error.status >= 500;
        if (signal.aborted) throw error;
        if (!transient && error.status !== 409) throw error;
        const current = await this.queryState(signal);
        if (this.partUploaded(current, number) ||
            current.uploadMode === 'SEQUENTIAL' || current.status !== 'UPLOADING') {
          return current;
        }
        if (attempt >= this.retries) throw error;
        await wait(Math.min(8000, 500 * Math.pow(2, attempt)), signal);
      }
    }
  }

  async uploadStagedParts(signal, task) {
    const size = this.file.size;
    const chunkSize = Number(task.chunkSize);
    const totalParts = Math.ceil(size / chunkSize);
    const completed = new Set();
    let completedBytes = 0;
    const confirm = number => {
      if (completed.has(number)) return;
      completed.add(number);
      completedBytes += partSize(number, size, chunkSize);
    };
    for (const number of uploadedPartNumbers(task, size, chunkSize)) confirm(number);
    const missing = [];
    for (let number = 1; number <= totalParts; number++) {
      if (!completed.has(number)) missing.push(number);
    }
    if (!missing.length) {
      if (task.status === 'UPLOADING' && Number(task.confirmedOffset) < size) {
        throw new Error('分片未确认，请重试');
      }
      return task;
    }

    const batch = new AbortController();
    const abortBatch = () => batch.abort();
    if (signal.aborted) batch.abort();
    else signal.addEventListener('abort', abortBatch, { once: true });
    this.activeControllers.add(batch);

    let next = 0;
    let fatalError = null;
    let stoppedTask = null;
    let current = task;
    const activeProgress = new Map();

    const reportProgress = () => {
      if (signal.aborted || batch.signal.aborted) return;
      let sent = completedBytes;
      for (const [number, fraction] of activeProgress) {
        if (!completed.has(number)) sent += fraction * partSize(number, size, chunkSize);
      }
      const percent = Math.floor(10 + 88 * Math.min(size, sent) / size);
      if (percent > this.percent) this.update('uploading', { percent });
    };

    const claim = () => {
      while (next < missing.length) {
        const number = missing[next++];
        if (!completed.has(number)) return number;
      }
      return null;
    };

    const uploadWorker = async () => {
      while (!batch.signal.aborted) {
        const number = claim();
        if (number === null) return;
        activeProgress.set(number, 0);
        reportProgress();
        try {
          const updated = await this.uploadStagedPart(batch.signal, number, chunkSize, fraction => {
            if (signal.aborted || batch.signal.aborted) return;
            const value = Math.max(0, Math.min(1, Number(fraction) || 0));
            activeProgress.set(number, Math.max(activeProgress.get(number) || 0, value));
            reportProgress();
          });
          activeProgress.delete(number);
          if (fatalError || stoppedTask || signal.aborted || batch.signal.aborted) return;
          if (updated.uploadMode === 'SEQUENTIAL' || updated.status !== 'UPLOADING') {
            stoppedTask = updated;
            batch.abort();
            return;
          }
          // A response may also confirm a peer whose own response is still in flight.
          confirm(number);
          for (const saved of uploadedPartNumbers(updated, size, chunkSize)) confirm(saved);
          if (Number(updated.confirmedOffset) >= Number(current.confirmedOffset)) current = updated;
          reportProgress();
        } catch (error) {
          activeProgress.delete(number);
          if (signal.aborted || batch.signal.aborted || fatalError || stoppedTask) return;
          fatalError = error;
          batch.abort();
        }
      }
    };

    try {
      const workers = Math.min(this.parallelUploadParts, missing.length);
      await Promise.all(Array.from({ length: workers }, () => uploadWorker()));
    } finally {
      signal.removeEventListener('abort', abortBatch);
      this.activeControllers.delete(batch);
    }

    if (signal.aborted) return null;
    if (fatalError) throw fatalError;
    if (stoppedTask) return stoppedTask;
    if (!missing.every(number => completed.has(number))) {
      throw new Error('分片未确认，请重试');
    }
    if (current.status === 'UPLOADING' && Number(current.confirmedOffset) < size) {
      current = await this.queryState(signal);
      if (current.uploadMode !== 'SEQUENTIAL' && current.status === 'UPLOADING' &&
          Number(current.confirmedOffset) < size) {
        throw new Error('分片未确认，请重试');
      }
    }
    return current;
  }

  async initialize(signal) {
    // Reuse the idempotent init endpoint so recovered IDs are checked against the
    // file digest, name and business context before any request can write bytes.
    this.requestId = this.requestId || this.readCheckpoint().requestId || newId();
    for (let attempt = 0; attempt < 2; attempt++) {
      if (signal.aborted) return;
      this.saveCheckpoint();
      try {
        const task = await this.send(signal, '/uploads/init', {
          method: 'POST',
          body: {
            ...this.context,
            fileName: this.file.name,
            size: this.file.size,
            sha256: this.sha256,
            requestId: this.requestId
          }
        });
        if (signal.aborted) return;
        if (!task.uploadId) throw new Error('未获取上传任务');
        if (attempt || !['FAILED', 'CANCELLED', 'EXPIRED'].includes(task.status)) {
          this.uploadId = task.uploadId;
          return task;
        }
      } catch (error) {
        if (signal.aborted || attempt || ![409, 410].includes(error.status)) throw error;
      }
      // This session expired, ended, or is no longer resumable.
      this.uploadId = null;
      this.requestId = newId();
    }
  }

  async transfer(signal, task) {
    const size = this.file.size;
    let verificationStarted;
    while (!signal.aborted) {
      if (!task || task.uploadId !== this.uploadId) throw new Error('上传任务信息不一致');
      if (task.status === 'COMPLETED') {
        const { file } = task;
        if (!file || !file.fileId || file.attAddr !== 'fc:' + file.fileId ||
            !file.attName || Number(file.size) !== size) {
          throw new Error('上传结果缺少文件信息');
        }
        this.clearCheckpoint();
        this.releaseSlot();
        this.update('completed', { percent: 100, result: task.file });
        return;
      }
      if (task.status === 'VERIFYING') {
        if (!verificationStarted) verificationStarted = Date.now();
        if (Date.now() - verificationStarted > 30 * 60 * 1000) {
          throw new Error('校验时间较长，请重试以查询进度');
        }
        this.update('verifying', { percent: 99 });
        await wait(1500, signal);
        task = await this.send(signal, this.path);
        continue;
      }
      if (task.status !== 'UPLOADING') throw new Error(task.error || '上传任务已结束，请重试');
      const offset = Number(task.confirmedOffset);
      const chunkSize = Number(task.chunkSize);
      if (!Number.isSafeInteger(offset) || offset < 0 || offset > size ||
          !Number.isSafeInteger(chunkSize) || chunkSize <= 0 || (offset < size && offset % chunkSize)) {
        throw new Error('上传进度异常，请重试');
      }
      if (offset === size) {
        this.update('verifying', { percent: 99 });
        task = await this.send(signal, this.path + '/complete', { method: 'POST', offset });
        if (task.status === 'UPLOADING') throw new Error('文件尚未完成，请重试');
        continue;
      }
      // A new single-part file can be verified in place without a staging copy.
      if (task.uploadMode === 'STAGED' ||
          (task.uploadMode !== 'SEQUENTIAL' && this.parallelUploadParts > 1 && size > chunkSize)) {
        task = await this.uploadStagedParts(signal, task);
        continue;
      }
      const remaining = Math.ceil((size - offset) / chunkSize);
      // Sequential providers use one HTTP request per part. Older servers rely on the
      // advertised batch size, so new tasks also keep the default configured to one.
      const count = task.uploadMode === 'SEQUENTIAL'
        ? 1 : Math.min(this.batchUploadParts, remaining);
      const end = Math.min(size, offset + count * chunkSize);
      const onProgress = fraction => {
        if (signal.aborted) return;
        const sent = offset + fraction * (end - offset);
        const percent = Math.floor(10 + 88 * sent / size);
        this.update('uploading', { percent: Math.max(this.percent, percent) });
      };
      onProgress(0);
      const number = offset / chunkSize + 1;
      const body = new FormData();
      let path = this.path + '/parts/' + number;
      if (count > 1) {
        body.append('startNumber', String(number));
        for (let index = 0; index < count; index++) {
          const start = offset + index * chunkSize;
          body.append('files', this.file.slice(start, Math.min(start + chunkSize, size)), this.file.name);
        }
        path = this.path + '/parts';
      } else {
        body.append('file', this.file.slice(offset, end), this.file.name);
      }
      task = await this.send(signal, path, { method: 'POST', body, onProgress, offset });
      if (task.status === 'UPLOADING') {
        const confirmed = Number(task.confirmedOffset);
        // A lost batch response may have committed only the first few slices. Resume from that
        // confirmed prefix instead of discarding or retrying slices the server already wrote.
        if (!Number.isSafeInteger(confirmed) || confirmed <= offset || confirmed > end ||
            confirmed !== size && confirmed % chunkSize) {
          throw new Error('分片未确认，请重试');
        }
      }
    }
  }

  async run() {
    let signal;
    try {
      this.controller = new AbortController();
      signal = this.controller.signal;
      if (!this.owner || this.owner !== this.client.getUserId()) throw new Error('请重新登录');
      const config = await this.client.config();
      if (signal.aborted) return;
      this.client.limit = Math.max(1, Number(config.maxConcurrentFiles) || 3);
      this.client.drain();
      this.retries = Number.isInteger(config.maxRetries) ? config.maxRetries : 3;
      const batchUploadParts = Number(config.batchUploadParts);
      // An older server does not advertise batch support, so keep using the single-part endpoint.
      this.batchUploadParts = Number.isSafeInteger(batchUploadParts) && batchUploadParts > 1
        ? Math.min(batchUploadParts, 50)
        : 1;
      const parallelUploadParts = Number(config.parallelUploadParts);
      // An older server does not advertise parallel staged parts, so retain the sequential flow.
      this.parallelUploadParts = Number.isSafeInteger(parallelUploadParts) && parallelUploadParts > 1
        ? Math.min(parallelUploadParts, MAX_PARALLEL_UPLOAD_PARTS)
        : 1;
      validate(this.file, config);
      this.persist = config.resumeEnabled !== false;
      if (!this.sha256 && (this.persist || config.instantUploadEnabled !== false)) {
        this.update('hashing', { hashPercent: 0 });
        this.sha256 = await digest(this.file, signal, hashPercent => {
          if (hashPercent !== this.hashPercent) this.update('hashing', {
            hashPercent, percent: Math.floor(hashPercent / 10)
          });
        });
      }
      if (signal.aborted) return;
      if (!this.key) {
        const prefix = checkpointKey(this.client, this.owner, this.context, this.file, this.sha256) + ':';
        let slot = 0;
        while (this.client.activeUploads.has(prefix + slot)) slot++;
        this.key = prefix + slot;
        this.client.activeUploads.set(this.key, this);
      }
      this.update('uploading');
      const task = await this.initialize(signal);
      if (!signal.aborted) await this.transfer(signal, task);
    } catch (error) {
      if (!signal || !signal.aborted) this.update('failed', { error });
    }
  }
}
