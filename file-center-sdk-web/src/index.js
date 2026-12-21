import { request } from './request.js';
import { UploadTask } from './upload.js';

// One instance shares the concurrency limit across every uploader on the page.
export class FileCenter {
  constructor({ baseUrl, getToken, getUserId, transport = request, storage }) {
    this.baseUrl = baseUrl.replace(/\/+$/, '');
    this.getToken = getToken;
    this.getUserId = getUserId;
    this.transport = transport;
    this.storage = storage;
    this.pending = [];
    this.running = 0;
    this.limit = 1;
    this.activeUploads = new Map();
  }

  async send(path, { method = 'GET', body, signal, onProgress, owner } = {}) {
    const token = this.getToken();
    if (!token || (owner && owner !== this.getUserId())) {
      throw new Error('登录状态已变更，请重新登录');
    }
    const data = await this.transport({
      url: this.baseUrl + path, method, token, body, signal, onProgress
    });
    if (owner && (owner !== this.getUserId() || !this.getToken())) throw new Error('登录状态已变更');
    return data;
  }

  async config() {
    const owner = this.getUserId();
    if (!this.settings || this.settings.owner !== owner || this.settings.expires <= Date.now()) {
      const current = { owner, expires: Date.now() + 60000 };
      current.promise = this.send('/config', { owner }).catch(error => {
        if (this.settings === current) this.settings = null;
        throw error;
      });
      this.settings = current;
    }
    return this.settings.promise;
  }

  upload(file, context, onChange) {
    const task = new UploadTask(this, file, context, onChange);
    this.enqueue(task);
    return task;
  }

  enqueue(task) {
    this.pending.push(task);
    this.drain();
  }

  drain() {
    while (this.running < this.limit && this.pending.length) {
      const task = this.pending.shift();
      this.running++;
      task.run().finally(() => {
        this.running--;
        this.drain();
      });
    }
  }

  async ticket(path, body, signal, allowTask = false) {
    if (signal && signal.aborted) throw new Error('请求已中止');
    const result = await this.send(path, {
      method: 'POST', body, signal, owner: this.getUserId()
    });
    if (signal && signal.aborted) throw new Error('请求已中止');
    if (allowTask && result && result.kind === 'FILE') {
      if (result.mode !== 'ASYNC' || !result.taskId || result.expired ||
          !['PENDING', 'RUNNING', 'COMPLETED'].includes(result.status)) {
        throw new Error(result.error || '下载任务信息无效');
      }
      return { task: result };
    }
    if (!result || typeof result.path !== 'string' || !/^\/content\/[a-z0-9_-]+$/i.test(result.path)) {
      throw new Error('文件访问链接无效');
    }
    return { url: this.baseUrl + result.path, expiresIn: result.expiresIn };
  }

  access(context, fileUrl, purpose, signal) {
    return this.ticket('/access-ticket', { ...context, fileUrl, purpose }, signal);
  }

  download(context, fileUrl, signal) {
    return this.ticket('/access-ticket', { ...context, fileUrl, purpose: 'download', mode: 'AUTO' }, signal, true);
  }

  retryDownload(id, signal) {
    return this.ticket('/packages/' + encodeURIComponent(id) + '/retry', null, signal, true);
  }

  createPackage(context, signal) {
    return this.send('/packages', {
      method: 'POST', body: context, signal, owner: this.getUserId()
    });
  }

  listPackages({ page = 1, size = 10, status = '' } = {}, signal) {
    const query = new URLSearchParams({ page, size, status });
    return this.send('/packages?' + query, { signal, owner: this.getUserId() });
  }

  packageStatus(id, signal) {
    return this.send('/packages/' + encodeURIComponent(id), { signal, owner: this.getUserId() });
  }

  cancelPackage(id, signal) {
    return this.send('/packages/' + encodeURIComponent(id), { method: 'DELETE', signal, owner: this.getUserId() });
  }

  packageTicket(id, signal) {
    return this.ticket('/packages/' + encodeURIComponent(id) + '/access-ticket', null, signal);
  }
}
