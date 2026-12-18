import { Sha256 } from './sha256.js'

const BLOCK_SIZE = 1024 * 1024
let sequence = 0

export function uniqueId() {
  if (typeof crypto !== 'undefined' && typeof crypto.getRandomValues === 'function') {
    const bytes = crypto.getRandomValues(new Uint8Array(16))
    return Array.from(bytes, value => ('0' + value.toString(16)).slice(-2)).join('')
  }
  if (typeof plus !== 'undefined' && plus.android && plus.os.name === 'Android') {
    try {
      const UUID = plus.android.importClass('java.util.UUID')
      const value = String(plus.android.invoke(UUID.randomUUID(), 'toString')).replace(/-/g, '')
      if (/^[0-9a-f]{32}$/i.test(value)) return value
    } catch (error) {
      // Native class access can be disabled in some App-Plus hosts.
    }
  }
  sequence++
  return [Date.now(), sequence, Math.random().toString(36).slice(2)].join('-')
}

function androidInput(filePath) {
  if (filePath.startsWith('content://')) {
    const invoke = plus.android.invoke
    const Uri = plus.android.importClass('android.net.Uri')
    const uri = Uri.parse(filePath)
    const resolver = plus.android.runtimeMainActivity().getContentResolver()
    const open = () => invoke(resolver, 'openAssetFileDescriptor', uri, 'r')
    const descriptor = open()
    if (!descriptor) return null
    try {
      const size = Number(invoke(descriptor, 'getLength'))
      const start = Number(invoke(descriptor, 'getStartOffset'))
      if (!(size > 0) || !(start >= 0)) return null
      return {
        size, start,
        stream() {
          const asset = open()
          try {
            // AssetFileDescriptor creates an auto-closing stream at the asset's
            // start position, which can be inside a larger container file.
            const input = invoke(asset, 'createInputStream')
            plus.android.importClass(input)
            return input
          } catch (error) {
            invoke(asset, 'close')
            throw error
          }
        }
      }
    } finally {
      invoke(descriptor, 'close')
    }
  }
  let absolute = filePath
  if (filePath.startsWith('file://')) absolute = filePath.slice(7)
  else if (!filePath.startsWith('/')) absolute = plus.io.convertLocalFileSystemURL(filePath)
  const File = plus.android.importClass('java.io.File')
  const input = new File(absolute)
  if (!input.isFile() || !input.canRead()) return null
  const FileInputStream = plus.android.importClass('java.io.FileInputStream')
  return { size: Number(input.length()), start: 0, stream: () => new FileInputStream(input) }
}

// Android uses native buffers for hashing and FileChannel for copying just the
// requested slice. No multi-MB byte arrays cross the JavaScript bridge.
function androidSource(filePath) {
  const input = androidInput(filePath)
  if (!input) return null
  const size = input.size
  const invoke = plus.android.invoke
  return {
    size,
    async sha256(check, report) {
      const MessageDigest = plus.android.importClass('java.security.MessageDigest')
      const ByteBuffer = plus.android.importClass('java.nio.ByteBuffer')
      const BigInteger = plus.android.importClass('java.math.BigInteger')
      const digest = MessageDigest.getInstance('SHA-256')
      const buffer = ByteBuffer.allocateDirect(BLOCK_SIZE)
      const stream = input.stream()
      try {
        const channel = stream.getChannel()
        let total = 0
        while (total < size) {
          check()
          invoke(buffer, 'clear')
          if (size - total < BLOCK_SIZE) invoke(buffer, 'limit', size - total)
          const count = Number(invoke(channel, 'read', buffer))
          if (!(count > 0)) throw new Error('文件读取失败，请重新选择')
          invoke(buffer, 'flip')
          invoke(digest, 'update', buffer)
          total += count
          report(total / size)
          await yieldToUI()
        }
        const value = new BigInteger(1, invoke(digest, 'digest'))
        const hex = String(invoke(value, 'toString', 16))
        if (!/^[a-f0-9]{1,64}$/.test(hex)) throw new Error('文件校验失败')
        return ('0'.repeat(64) + hex).slice(-64)
      } finally {
        stream.close()
      }
    },
    async part(start, end) {
      if (start === 0 && end === size && !filePath.startsWith('content://')) {
        return { filePath, release() {} }
      }
      const File = plus.android.importClass('java.io.File')
      const FileOutputStream = plus.android.importClass('java.io.FileOutputStream')
      const target = new File(plus.io.convertLocalFileSystemURL('_doc/fc-' + uniqueId() + '.tmp'))
      const source = input.stream()
      let dest
      let complete = false
      const release = () => invoke(target, 'delete')
      try {
        dest = new FileOutputStream(target)
        const reader = source.getChannel()
        const writer = dest.getChannel()
        let offset = start
        while (offset < end) {
          const count = Number(invoke(reader, 'transferTo', input.start + offset, end - offset, writer))
          if (!(count > 0)) throw new Error('分片读取失败')
          offset += count
        }
        if (Number(target.length()) !== end - start) throw new Error('分片长度不一致')
        const path = 'file://' + String(target.getAbsolutePath())
        complete = true
        return { filePath: path, release }
      } finally {
        source.close()
        if (dest) dest.close()
        if (!complete) release()
      }
    }
  }
}

function yieldToUI() {
  return new Promise(resolve => setTimeout(resolve, 0))
}

async function hashBlocks(size, read, check, report) {
  const hash = new Sha256()
  for (let start = 0; start < size; start += BLOCK_SIZE) {
    check()
    const end = Math.min(start + BLOCK_SIZE, size)
    const bytes = await read(start, end)
    if (bytes.length !== end - start) throw new Error('文件读取不完整')
    hash.update(bytes)
    report(end / size)
    await yieldToUI()
  }
  return hash.hex()
}

function blobSource(blob) {
  async function read(start, end) {
    const slice = blob.slice(start, end)
    if (slice.arrayBuffer) return new Uint8Array(await slice.arrayBuffer())
    return new Promise((resolve, reject) => {
      const reader = new FileReader()
      reader.onload = () => resolve(new Uint8Array(reader.result))
      reader.onerror = () => reject(new Error('读取文件失败'))
      reader.readAsArrayBuffer(slice)
    })
  }
  return {
    size: blob.size,
    sha256: (check, report) => hashBlocks(blob.size, read, check, report),
    async part(start, end) {
      const filePath = URL.createObjectURL(blob.slice(start, end))
      return { filePath, release: () => URL.revokeObjectURL(filePath) }
    }
  }
}

function entryAt(path) {
  return new Promise((resolve, reject) => plus.io.resolveLocalFileSystemURL(path, resolve, reject))
}

// Some App-Plus runtimes only expose the HTML5+ File API. Check the decoded
// length because older readers can silently ignore a slice boundary.
async function plusSource(path, runtime) {
  const entry = await entryAt(path)
  const file = await new Promise((resolve, reject) => entry.file(resolve, reject))
  const size = Number(file.size)
  function read(start, end) {
    return new Promise((resolve, reject) => {
      const reader = new plus.io.FileReader()
      reader.onerror = () => reject(new Error('分片读取失败'))
      reader.onloadend = event => {
        const value = String(event.target.result || '').split('base64,')[1]
        const length = value && value.length / 4 * 3 - (value.endsWith('==') ? 2 : value.endsWith('=') ? 1 : 0)
        if (length !== end - start) return reject(new Error('当前设备无法正确读取分片'))
        resolve(value)
      }
      reader.readAsDataURL(file.slice(start, end))
    })
  }
  return {
    size,
    sha256(check, report) {
      return hashBlocks(size, async (start, end) => {
        const data = await read(start, end)
        return new Uint8Array(runtime.base64ToArrayBuffer(data))
      }, check, report)
    },
    async part(start, end) {
      if (start === 0 && end === size && !path.startsWith('content://')) {
        return { filePath: path, release() {} }
      }
      const data = await read(start, end)
      const dir = await entryAt('_doc')
      const name = 'fc-' + uniqueId() + '.tmp'
      const temp = await new Promise((resolve, reject) => {
        dir.getFile(name, { create: true, exclusive: true }, resolve, reject)
      })
      const release = () => temp.remove(() => {}, () => {})
      try {
        const writer = await new Promise((resolve, reject) => temp.createWriter(resolve, reject))
        await new Promise((resolve, reject) => {
          writer.onwrite = resolve
          writer.onerror = reject
          writer.writeAsBinary(data)
        })
        return { filePath: temp.toLocalURL(), release }
      } catch (error) {
        release()
        throw error
      }
    }
  }
}

export async function openSource({ filePath, blob }, runtime) {
  if (blob) return blobSource(blob)
  if (/^blob:/.test(filePath)) return blobSource(await (await fetch(filePath)).blob())
  if (typeof plus === 'undefined' || !plus.io) throw new Error('请选择可读取的文件')
  if (plus.android && plus.os.name === 'Android') {
    let native
    try {
      native = androidSource(filePath)
    } catch (error) {
      // Android scoped storage can expose a path only through the plus.io API.
    }
    if (native) {
      return {
        size: native.size,
        async sha256(check, report) {
          try {
            return await native.sha256(check, report)
          } catch (error) {
            check()
            return (await plusSource(filePath, runtime)).sha256(check, report)
          }
        },
        async part(start, end) {
          try {
            return await native.part(start, end)
          } catch (error) {
            return (await plusSource(filePath, runtime)).part(start, end)
          }
        }
      }
    }
  }
  return plusSource(filePath, runtime)
}
