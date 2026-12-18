// The caller owns the login session. Resolve credentials immediately before each request.
export function request({ url, method, token, body, signal, onProgress }) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const abort = () => xhr.abort();
    const multipart = body instanceof FormData;
    xhr.open(method, url, true);
    xhr.withCredentials = true;
    xhr.timeout = multipart ? 300000 : 60000;
    xhr.setRequestHeader('Authorization', token);
    if (body && !multipart) xhr.setRequestHeader('Content-Type', 'application/json');
    if (signal) {
      if (signal.aborted) return reject(new Error('请求已中止'));
      signal.addEventListener('abort', abort);
      xhr.onloadend = () => signal.removeEventListener('abort', abort);
    }
    if (onProgress && xhr.upload) {
      xhr.upload.onprogress = (event) => {
        if (event.lengthComputable && event.total) onProgress(event.loaded / event.total);
      };
    }
    const fail = (message) => {
      const error = new Error(message);
      error.status = xhr.status;
      reject(error);
    };
    xhr.onabort = () => fail('请求已中止');
    xhr.ontimeout = () => fail('文件服务请求超时');
    xhr.onerror = () => fail('网络连接中断，请检查网络');
    xhr.onload = () => {
      let result;
      try {
        result = JSON.parse(xhr.responseText);
      } catch (error) {
        return fail('文件服务响应异常');
      }
      if (xhr.status < 200 || xhr.status >= 300 || !result || result.code !== 0) {
        return fail((result && result.message) || '文件服务请求失败');
      }
      resolve(result.data);
    };
    xhr.send(multipart ? body : body ? JSON.stringify(body) : null);
  });
}

export function wait(ms, signal) {
  return new Promise((resolve, reject) => {
    const cancel = () => {
      clearTimeout(timer);
      reject(new Error('请求已中止'));
    };
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', cancel);
      resolve();
    }, ms);
    if (signal.aborted) cancel();
    else signal.addEventListener('abort', cancel, { once: true });
  });
}
