import http from 'node:http'
import https from 'node:https'
import { randomUUID } from 'node:crypto'
import { isLoopbackHost, resolveAuthToken } from './config.js'

const TERMINAL_STATES = new Set(['completed', 'stopped', 'failed', 'idle'])

function sleep(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(signal.reason ?? new Error('ABORTED'))
      return
    }
    const timer = setTimeout(() => {
      signal?.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    function onAbort() {
      clearTimeout(timer)
      reject(signal.reason ?? new Error('ABORTED'))
    }
    signal?.addEventListener('abort', onAbort, { once: true })
  })
}

export class KeyboardBridgeClient {
  constructor(config, { env = process.env, logger = null } = {}) {
    this.config = config
    this.env = env
    this.logger = logger
  }

  get baseUrl() {
    const scheme = this.config.useTls ? 'https' : 'http'
    const host = this.config.host.includes(':') && !this.config.host.startsWith('[')
      ? `[${this.config.host}]`
      : this.config.host
    return `${scheme}://${host}:${this.config.port}`
  }

  tokenInfo() {
    const resolved = resolveAuthToken(this.config, this.env)
    return {
      configured: resolved.token.length > 0,
      source: resolved.source,
      isLoopback: isLoopbackHost(this.config.host),
      useTls: this.config.useTls,
    }
  }

  async request(method, pathname, body = undefined, { timeoutMs = this.config.requestTimeoutMs, signal, auth = true } = {}) {
    const headers = {
      Accept: 'application/json',
      'X-Request-Id': randomUUID(),
    }
    if (auth) {
      const { token } = resolveAuthToken(this.config, this.env)
      if (!token) {
        return {
          ok: false,
          code: 'TOKEN_MISSING',
          message:
            `未找到认证令牌。请在 Android 伴随应用「DSH Keyboard Controller」中复制令牌，` +
            `设置环境变量 ${this.config.tokenEnv}，或写入 tokenFile（默认 ~/.dsh/keyboard-controller-token）。`,
        }
      }
      headers.Authorization = `Bearer ${token}`
    }

    let payload = null
    if (body !== undefined) {
      payload = Buffer.from(JSON.stringify(body), 'utf8')
      headers['Content-Type'] = 'application/json; charset=utf-8'
      headers['Content-Length'] = String(payload.byteLength)
    }

    const transport = this.config.useTls ? https : http

    return new Promise((resolve) => {
      let settled = false
      const finish = (result) => {
        if (settled) return
        settled = true
        cleanup()
        resolve(result)
      }

      const req = transport.request(
        {
          protocol: this.config.useTls ? 'https:' : 'http:',
          hostname: this.config.host.replace(/^\[|\]$/g, ''),
          port: this.config.port,
          path: pathname,
          method,
          headers,
          timeout: timeoutMs,
        },
        (res) => {
          const chunks = []
          let size = 0
          const maxBytes = 1024 * 1024
          res.on('data', (chunk) => {
            size += chunk.byteLength
            if (size <= maxBytes) {
              chunks.push(chunk)
            } else {
              req.destroy(new Error('RESPONSE_TOO_LARGE'))
            }
          })
          res.on('end', () => {
            const raw = Buffer.concat(chunks).toString('utf8')
            let parsed
            try {
              parsed = raw.length > 0 ? JSON.parse(raw) : {}
            } catch {
              finish({
                ok: false,
                code: 'INVALID_RESPONSE',
                status: res.statusCode ?? 0,
                message: `伴随服务返回了非 JSON 响应 (HTTP ${res.statusCode ?? 0})`,
              })
              return
            }
            if ((res.statusCode ?? 500) >= 400 || parsed.ok === false) {
              finish({
                ok: false,
                status: res.statusCode ?? 0,
                code: parsed.code || (res.statusCode === 401 ? 'AUTH_FAILED' : 'BRIDGE_ERROR'),
                message: parsed.message || parsed.error || `HTTP ${res.statusCode ?? 0}`,
                ...parsed,
              })
              return
            }
            finish({ ok: true, status: res.statusCode ?? 200, ...parsed })
          })
        },
      )

      const onAbort = () => {
        req.destroy(new Error('ABORTED'))
        finish({
          ok: false,
          code: 'ABORTED',
          message: '调用已取消',
        })
      }

      const onTimeout = () => {
        req.destroy(new Error('TIMEOUT'))
        finish({
          ok: false,
          code: 'TIMEOUT',
          message: `请求 Android 伴随服务超时 (${timeoutMs} ms): ${this.baseUrl}${pathname}`,
        })
      }

      const cleanup = () => {
        signal?.removeEventListener('abort', onAbort)
        req.removeListener('timeout', onTimeout)
      }

      if (signal?.aborted) {
        onAbort()
        return
      }
      signal?.addEventListener('abort', onAbort, { once: true })
      req.on('timeout', onTimeout)
      req.on('error', (err) => {
        const code = err?.code || ''
        if (code === 'ECONNREFUSED' || code === 'EHOSTUNREACH' || code === 'ENETUNREACH') {
          finish({
            ok: false,
            code: 'BRIDGE_UNREACHABLE',
            message:
              `无法连接 Android 伴随服务 ${this.baseUrl} (${code})。` +
              `请确认已在手机上打开「DSH Keyboard Controller」，启动本地桥接服务并开启无障碍权限。`,
          })
          return
        }
        finish({
          ok: false,
          code: err?.message === 'ABORTED' ? 'ABORTED' : 'NETWORK_ERROR',
          message: `连接 Android 伴随服务失败: ${err?.message || String(err)}`,
        })
      })

      if (payload) req.write(payload)
      req.end()
    })
  }

  health(options) {
    return this.request('GET', '/health', undefined, { ...options, auth: false })
  }

  status(options) {
    return this.request('GET', '/v1/status', undefined, options)
  }

  startType(payload, options) {
    return this.request('POST', '/v1/type', payload, options)
  }

  press(payload, options) {
    return this.request('POST', '/v1/press', payload, options)
  }

  enter(payload, options) {
    return this.request('POST', '/v1/enter', payload, options)
  }

  startBackspace(payload, options) {
    return this.request('POST', '/v1/backspace', payload, options)
  }

  pause(options) {
    return this.request('POST', '/v1/pause', {}, options)
  }

  resume(options) {
    return this.request('POST', '/v1/resume', {}, options)
  }

  stop(options) {
    return this.request('POST', '/v1/stop', {}, options)
  }

  async waitForTask(taskId, { signal, returnOnPause = true, timeoutMs = this.config.typingTimeoutMs, onProgress } = {}) {
    const deadline = Date.now() + timeoutMs
    let lastProgress = null
    let consecutiveErrors = 0

    while (Date.now() < deadline) {
      if (signal?.aborted) {
        await this.stop({ timeoutMs: 3000 })
        return {
          ok: false,
          code: 'ABORTED',
          taskId,
          state: 'stopping',
          message: '任务已因调用取消而请求停止',
          progress: lastProgress,
        }
      }

      const res = await this.status({ signal, timeoutMs: Math.min(this.config.requestTimeoutMs, 5000) })
      if (!res.ok) {
        consecutiveErrors += 1
        if (consecutiveErrors >= 3) {
          return {
            ok: false,
            code: res.code || 'STATUS_POLL_FAILED',
            taskId,
            message: res.message || '轮询输入进度失败',
            progress: lastProgress,
          }
        }
        try {
          await sleep(this.config.pollIntervalMs, signal)
        } catch {
          await this.stop({ timeoutMs: 3000 })
          return {
            ok: false,
            code: 'ABORTED',
            taskId,
            state: 'stopping',
            message: '任务已取消',
            progress: lastProgress,
          }
        }
        continue
      }

      consecutiveErrors = 0
      const task = res.task ?? {}
      lastProgress = task
      if (typeof onProgress === 'function') {
        try {
          onProgress(task)
        } catch {
          // Never break polling because of progress observer errors.
        }
      }

      // If another task replaced this taskId, stop waiting for the old one.
      if (taskId && task.taskId && task.taskId !== taskId) {
        return {
          ok: true,
          taskId,
          supersededBy: task.taskId,
          state: 'completed',
          task,
          status: res,
        }
      }

      const state = String(task.state || 'idle').toLowerCase()
      if (TERMINAL_STATES.has(state)) {
        const isFailure = state === 'failed'
        return {
          ok: !isFailure,
          ...(isFailure ? { code: task.lastError?.code || 'TYPING_FAILED', message: task.lastError?.message || '输入任务失败' } : {}),
          taskId: task.taskId || taskId,
          state,
          task,
          status: res,
        }
      }

      if (returnOnPause && state === 'paused') {
        return {
          ok: true,
          paused: true,
          taskId: task.taskId || taskId,
          state: 'paused',
          message: '输入已暂停，可调用 keyboard_resume 继续或 keyboard_stop 停止',
          task,
          status: res,
        }
      }

      try {
        await sleep(this.config.pollIntervalMs, signal)
      } catch {
        await this.stop({ timeoutMs: 3000 })
        return {
          ok: false,
          code: 'ABORTED',
          taskId,
          state: 'stopping',
          message: '任务已因调用取消而请求停止',
          progress: lastProgress,
        }
      }
    }

    return {
      ok: false,
      code: 'TYPING_TIMEOUT',
      taskId,
      state: lastProgress?.state || 'running',
      message: `等待输入完成超时 (${timeoutMs} ms)，任务可能仍在运行，请调用 keyboard_status 或 keyboard_stop 查看/停止。`,
      task: lastProgress,
    }
  }
}
