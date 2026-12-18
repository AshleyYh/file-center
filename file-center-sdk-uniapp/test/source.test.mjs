import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { openSource } from '../src/source.js'

// Simulate the Native.js boundary. No file I/O, handset or server is required.
test('Android digest reads bounded blocks and the last part does not truncate a 64-bit position', async t => {
  const input = Buffer.alloc(1024 * 1024 + 9, 12)
  const chunks = new Map()
  let size = input.length
  let open = 0
  let partPosition = 2 ** 31 + 4
  class File {
    constructor(path) { this.path = path }
    length() { return chunks.get(this.path) || size }
    isFile() { return true }
    canRead() { return true }
    getAbsolutePath() { return this.path }
    delete() { chunks.delete(this.path) }
  }
  class Stream {
    constructor(file) {
      this.file = file
      this.position = 0
      open++
    }
    getChannel() { return this }
    close() { open-- }
    read(buffer) {
      buffer.data = input.subarray(this.position, this.position + buffer.capacity)
      this.position += buffer.data.length
      return buffer.data.length
    }
    transferTo(offset, remaining, out) {
      const path = out.file.getAbsolutePath()
      const written = chunks.get(path) || 0
      assert.equal(offset, partPosition + written)
      const count = Math.min(3, remaining)
      chunks.set(path, written + count)
      return count
    }
  }
  const java = {
    'java.io.File': File,
    'java.io.FileInputStream': Stream,
    'java.io.FileOutputStream': Stream,
    'android.net.Uri': { parse: uri => uri },
    'java.security.MessageDigest': {
      getInstance() {
        const hash = createHash('sha256')
        return { update: buffer => hash.update(buffer.data), digest: () => hash.digest() }
      }
    },
    'java.nio.ByteBuffer': {
      allocateDirect: capacity => ({ capacity, clear() {}, flip() {}, limit(n) { this.capacity = n } })
    },
    'java.math.BigInteger': class {
      constructor(sign, bytes) { this.value = BigInt('0x' + bytes.toString('hex')) }
      toString(radix) { return this.value.toString(radix) }
    }
  }
  globalThis.plus = {
    os: { name: 'Android' },
    android: {
      importClass: name => java[name],
      runtimeMainActivity: () => ({ getContentResolver: () => ({
        openAssetFileDescriptor: () => ({
          getLength: () => 9,
          getStartOffset: () => 5,
          createInputStream() {
            const stream = new Stream()
            stream.position = 5
            return stream
          },
          close() {}
        })
      }) }),
      invoke: (target, method, ...args) => target[method](...args)
    },
    io: { convertLocalFileSystemURL: name => '/local/' + name }
  }
  t.after(() => { delete globalThis.plus })
  const file = await openSource({ filePath: 'file:///file.mp4' })
  const progress = []
  const digest = await file.sha256(() => {}, ratio => progress.push(ratio))
  assert.equal(digest, createHash('sha256').update(input).digest('hex'))
  assert.equal(progress.length, 2)
  assert.equal(progress.at(-1), 1)
  assert.equal(open, 0)
  size = 2 ** 31 + 14
  const large = await openSource({ filePath: 'file:///large.mp4' })
  const part = await large.part(large.size - 10, large.size)
  assert.equal(chunks.get(part.filePath.slice(7)), 10)
  assert.equal(open, 0)
  part.release()
  assert.equal(chunks.size, 0)
  partPosition = 5
  const asset = await openSource({ filePath: 'content://test/asset' })
  const assetDigest = await asset.sha256(() => {}, () => {})
  assert.equal(assetDigest, createHash('sha256').update(input.subarray(5, 14)).digest('hex'))
  const slice = await asset.part(0, 9)
  assert.equal(chunks.get(slice.filePath.slice(7)), 9)
  slice.release()
  assert.equal(open, 0)
})
