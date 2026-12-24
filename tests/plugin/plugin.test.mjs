import assert from 'node:assert/strict'
import http from 'node:http'
import { readFileSync, existsSync } from 'node:fs'
import path from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import plugin, { apply, inject, name } from '../../plugin/index.js'
import { buildTypeSpeedPayload, normalizeConfig, resolveAuthToken, resolveSpeedProfile } from '../../plugin/lib/config.js'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..')
const PLUGIN_DIR = path.join(ROOT, 'plugin')

function createMockCtx() {
  const tools = new Map()
  const effects = []
  let skillProviderFactory = null
  const logs = []

  const ctx = {
    logger: {
      info: (m) => logs.push(m),
      warn: (m) => logs.push(m),
    },
    tools: {
      register(def) {
        tools.set(def.name, def)
        return () => tools.delete(def.name)
      },
    },
    effect(fn) {
      const dispose = fn()
      if (typeof dispose === 'function') effects.push(dispose)
    },
    inject(deps, cb) {
      if (deps.includes('skills')) {
        cb({
          skills: {
            registerProvider(factory) {
              skillProviderFactory = factory
              return () => {
                skillProviderFactory = null
              }
            },
          },
        })
      }
    },
    get() {
      return undefined
    },
  }

  return { ctx, tools, effects, getSkillProvider: () => skillProviderFactory?.(), logs }
}

function createFakeBridgeServer({ token = 'test-token-123456' } = {}) {
  const state = {
    accessibilityEnabled: true,
    task: {
      taskId: '',
      kind: 'none',
      state: 'idle',
      typedUnits: 0,
      totalUnits: 0,
      typedChars: 0,
      totalChars: 0,
      speedMode: null,
      activeBackend: 'INPUT_CONNECTION',
      fallbackUsed: false,
      elapsedMs: 0,
      estimatedRemainingMs: 0,
      lastError: null,
    },
    lastRequests: [],
    timer: null,
    passwordMode: false,
  }

  const server = http.createServer(async (req, res) => {
    const chunks = []
    for await (const c of req) chunks.push(c)
    const raw = Buffer.concat(chunks).toString('utf8')
    const body = raw ? JSON.parse(raw) : {}
    const urlPath = (req.url || '').split('?')[0]

    const send = (status, obj) => {
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
      res.end(JSON.stringify(obj))
    }

    if (req.method === 'GET' && urlPath === '/health') {
      send(200, { ok: true, service: 'dsh-keyboard-controller', version: '1.0.0' })
      return
    }

    if (req.headers.authorization !== `Bearer ${token}`) {
      send(401, { ok: false, code: 'AUTH_FAILED', message: 'Invalid token' })
      return
    }

    state.lastRequests.push({ method: req.method, path: urlPath, body })

    if (req.method === 'GET' && urlPath === '/v1/status') {
      send(200, {
        ok: true,
        accessibilityEnabled: state.accessibilityEnabled,
        inputConnectionSupported: true,
        inputConnectionAvailable: true,
        activeIme: { id: 'com.google.android.inputmethod.latin/.LatinIME', label: 'Gboard', replacedByController: false },
        focusedEditable: !state.passwordMode,
        focus: { isPassword: state.passwordMode, editable: true, hasFocus: true },
        task: state.task,
      })
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/type') {
      if (state.passwordMode) {
        send(409, { ok: false, code: 'PASSWORD_FIELD_PROTECTED', message: '密码框受保护，拒绝输入' })
        return
      }
      clearInterval(state.timer)
      const chars = Array.from(body.text)
      state.task = {
        taskId: 'kbd-test01',
        kind: 'type',
        state: 'running',
        typedUnits: 0,
        totalUnits: chars.length,
        typedChars: 0,
        totalChars: body.text.length,
        speedMode: body.speed || 'NORMAL',
        activeBackend: 'INPUT_CONNECTION',
        fallbackUsed: false,
        elapsedMs: 0,
        estimatedRemainingMs: 120,
        lastError: null,
      }
      const stepMs = body.speed === 'NATURAL' ? 80 : 15
      state.timer = setInterval(() => {
        if (state.task.state !== 'running') return
        state.task.typedUnits = Math.min(state.task.totalUnits, state.task.typedUnits + 2)
        state.task.typedChars = Math.min(state.task.totalChars, state.task.typedChars + 2)
        state.task.elapsedMs += stepMs
        if (state.task.typedUnits >= state.task.totalUnits) {
          state.task.state = 'completed'
          state.task.estimatedRemainingMs = 0
          clearInterval(state.timer)
        }
      }, stepMs)
      send(202, { ok: true, taskId: state.task.taskId, state: state.task.state, task: state.task })
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/press') {
      send(200, { ok: true, key: body.key, repeat: body.repeat || 1, backend: 'INPUT_CONNECTION' })
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/enter') {
      send(200, { ok: true, mode: body.mode || 'auto', action: body.action || null, backend: 'INPUT_CONNECTION' })
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/backspace') {
      clearInterval(state.timer)
      state.task = {
        taskId: 'kbd-bs01',
        kind: 'backspace',
        state: 'completed',
        typedUnits: body.count,
        totalUnits: body.count,
        typedChars: body.count,
        totalChars: body.count,
        speedMode: body.speed || 'FAST',
        activeBackend: 'INPUT_CONNECTION',
        fallbackUsed: false,
        elapsedMs: 10,
        estimatedRemainingMs: 0,
        lastError: null,
      }
      send(202, { ok: true, taskId: state.task.taskId, state: 'completed', task: state.task })
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/pause') {
      if (state.task.state === 'running') {
        state.task.state = 'paused'
        send(200, { ok: true, paused: true, changed: true, task: state.task })
      } else {
        send(200, { ok: true, paused: false, changed: false, task: state.task })
      }
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/resume') {
      if (state.task.state === 'paused') {
        state.task.state = 'running'
        send(200, { ok: true, resumed: true, taskId: state.task.taskId, state: 'running', task: state.task })
      } else {
        send(200, { ok: true, resumed: false, taskId: state.task.taskId, state: state.task.state, task: state.task })
      }
      return
    }

    if (req.method === 'POST' && urlPath === '/v1/stop') {
      clearInterval(state.timer)
      const changed = state.task.state === 'running' || state.task.state === 'paused'
      state.task.state = 'stopped'
      state.task.estimatedRemainingMs = 0
      send(200, { ok: true, stopped: changed, taskId: state.task.taskId, state: 'stopped', task: state.task })
      return
    }

    send(404, { ok: false, code: 'NOT_FOUND', message: 'Not found' })
  })

  return new Promise((resolve) => {
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address()
      resolve({
        port: addr.port,
        state,
        close: () => {
          clearInterval(state.timer)
          return new Promise((r) => server.close(r))
        },
      })
    })
  })
}

test('bundle manifest declares valid dsh.bundle.patch and zero runtime dependencies', () => {
  const pkg = JSON.parse(readFileSync(path.join(PLUGIN_DIR, 'package.json'), 'utf8'))
  assert.equal(pkg.name, 'dsh-keyboard-controller')
  assert.equal(pkg.type, 'module')
  assert.ok(pkg.dsh?.bundle?.patch)
  assert.ok(existsSync(path.join(PLUGIN_DIR, pkg.dsh.bundle.patch)))
  assert.equal(pkg.dependencies, undefined)
  assert.equal(name, 'dsh-keyboard-controller')
  assert.deepEqual(inject, ['tools'])
  assert.equal(typeof plugin.apply, 'function')
})

test('registers all 8 required tools, bundled skill, and disposes cleanly', async () => {
  const { ctx, tools, effects, getSkillProvider } = createMockCtx()
  apply(ctx, { host: '127.0.0.1', port: 18765, token: 'abc' })

  const expected = [
    'keyboard_type',
    'keyboard_press',
    'keyboard_enter',
    'keyboard_backspace',
    'keyboard_pause',
    'keyboard_resume',
    'keyboard_stop',
    'keyboard_status',
  ]
  assert.deepEqual([...tools.keys()].sort(), [...expected].sort())

  for (const tool of tools.values()) {
    assert.equal(tool.parameters.type, 'object')
    assert.equal(tool.parameters.additionalProperties, false)
    assert.ok(tool.output?.schema)
    assert.equal(typeof tool.output?.render, 'function')
    assert.equal(typeof tool.execute, 'function')
    assert.equal(tool.host, 'independent')
  }

  const provider = getSkillProvider()
  assert.ok(provider)
  const skills = await provider.list()
  assert.equal(skills.length, 1)
  assert.equal(skills[0].name, 'keyboard-controller')
  const doc = await provider.get(skills[0])
  assert.ok(doc.content.includes('keyboard_type'))

  for (const dispose of effects) dispose()
  assert.equal(tools.size, 0)
})

test('config normalization and speed profiles support FAST, NORMAL, NATURAL, and custom overrides', () => {
  const cfg = normalizeConfig({ defaultSpeed: 'NATURAL', natural: { charDelayMs: 70, jitterMs: 15, punctuationPauseMs: 250, newlinePauseMs: 300 } })
  const fast = resolveSpeedProfile('fast', cfg)
  assert.equal(fast.mode, 'FAST')
  assert.equal(fast.chunkSize, 24)

  const natural = resolveSpeedProfile({ mode: 'NATURAL', charDelayMs: 90, punctuationPauseMs: 400 }, cfg)
  assert.equal(natural.mode, 'NATURAL')
  assert.equal(natural.charDelayMs, 90)
  assert.equal(natural.punctuationPauseMs, 400)
  assert.equal(natural.jitterMs, 15)

  const overridden = resolveSpeedProfile('NORMAL', cfg, { charDelayMs: 40 })
  assert.equal(overridden.mode, 'NORMAL')
  assert.equal(overridden.charDelayMs, 40)

  assert.throws(() => resolveSpeedProfile('TURBO', cfg), /INVALID_SPEED/)
  assert.deepEqual(resolveAuthToken({ token: '', tokenEnv: 'NO_SUCH_ENV_VAR', tokenFile: '/tmp/nonexistent-dsh-token-file' }, {}), {
    token: '',
    source: 'missing',
  })

  const deviceCfg = normalizeConfig({})
  assert.equal(deviceCfg.defaultSpeed, 'DEVICE')
  assert.deepEqual(buildTypeSpeedPayload(undefined, deviceCfg), {})
  assert.deepEqual(buildTypeSpeedPayload('DEVICE', deviceCfg), {})
  assert.deepEqual(buildTypeSpeedPayload('NATURAL', deviceCfg), { speed: 'NATURAL' })
  assert.deepEqual(
    buildTypeSpeedPayload({ mode: 'NATURAL', charDelayMs: 130 }, deviceCfg),
    { speed: 'NATURAL', speedConfig: { charDelayMs: 130 } },
  )
  assert.deepEqual(
    buildTypeSpeedPayload(undefined, deviceCfg, { charDelayMs: 150 }),
    { speedConfig: { charDelayMs: 150 } },
  )
  const explicitCfg = normalizeConfig({ defaultSpeed: 'NATURAL', natural: { charDelayMs: 110 } })
  assert.equal(buildTypeSpeedPayload(undefined, explicitCfg).speed, 'NATURAL')
  assert.equal(buildTypeSpeedPayload(undefined, explicitCfg).speedConfig.charDelayMs, 110)
})

test('end-to-end tool calls over loopback bridge support type, pause, resume, stop, press, enter, backspace, and status', async () => {
  const token = 'secret-test-token-abcdef'
  const bridge = await createFakeBridgeServer({ token })
  try {
    const { ctx, tools } = createMockCtx()
    apply(ctx, { host: '127.0.0.1', port: bridge.port, token, pollIntervalMs: 50 })

    // status
    const status = await tools.get('keyboard_status').execute({})
    assert.equal(status.ok, true)
    assert.equal(status.activeIme.label, 'Gboard')
    assert.equal(status.activeIme.replacedByController, false)

    // synchronous typing with Chinese, English, digits, punctuation
    const typed = await tools.get('keyboard_type').execute({
      text: '你好，DSH 2026！',
      speed: 'FAST',
    })
    assert.equal(typed.ok, true)
    assert.equal(typed.state, 'completed')
    assert.equal(typed.percent, 100)
    assert.equal(typed.speedMode, 'FAST')

    // async NATURAL typing -> pause -> resume -> stop
    const started = await tools.get('keyboard_type').execute({
      text: '这是一段很长的自然逐字输入测试，用来验证暂停恢复与停止。',
      speed: { mode: 'NATURAL', charDelayMs: 60, punctuationPauseMs: 180 },
      wait: false,
    })
    assert.equal(started.ok, true)
    assert.equal(started.async, true)
    assert.equal(started.state, 'running')

    const paused = await tools.get('keyboard_pause').execute({})
    assert.equal(paused.ok, true)
    assert.equal(paused.paused, true)

    const resumed = await tools.get('keyboard_resume').execute({ wait: false })
    assert.equal(resumed.ok, true)
    assert.equal(resumed.resumed, true)

    const stopped = await tools.get('keyboard_stop').execute({})
    assert.equal(stopped.ok, true)
    assert.equal(stopped.stopped, true)

    // press / enter / backspace
    const pressed = await tools.get('keyboard_press').execute({ key: 'left', repeat: 2, meta: ['shift'] })
    assert.equal(pressed.ok, true)
    assert.equal(pressed.key, 'left')
    assert.equal(pressed.repeat, 2)

    const entered = await tools.get('keyboard_enter').execute({ mode: 'action', action: 'search' })
    assert.equal(entered.ok, true)
    assert.equal(entered.action, 'search')

    const bs = await tools.get('keyboard_backspace').execute({ count: 3 })
    assert.equal(bs.ok, true)
    assert.equal(bs.typedUnits, 3)

    // password field protection refusal
    bridge.state.passwordMode = true
    const blocked = await tools.get('keyboard_type').execute({ text: 'secret123' })
    assert.equal(blocked.ok, false)
    assert.equal(blocked.code, 'PASSWORD_FIELD_PROTECTED')
  } finally {
    await bridge.close()
  }
})

test('reports clear errors for missing token, bad token, and unreachable bridge', async () => {
  const { ctx: noTokCtx, tools: noTokTools } = createMockCtx()
  apply(noTokCtx, { host: '127.0.0.1', port: 19999, token: '', tokenEnv: 'DSH_KBD_ABSENT_TEST_ENV' })
  const missing = await noTokTools.get('keyboard_status').execute({})
  assert.equal(missing.ok, false)
  assert.equal(missing.code, 'TOKEN_MISSING')

  const bridge = await createFakeBridgeServer({ token: 'real-token' })
  try {
    const { ctx: badCtx, tools: badTools } = createMockCtx()
    apply(badCtx, { host: '127.0.0.1', port: bridge.port, token: 'wrong-token' })
    const authErr = await badTools.get('keyboard_status').execute({})
    assert.equal(authErr.ok, false)
    assert.equal(authErr.code, 'AUTH_FAILED')
  } finally {
    await bridge.close()
  }

  const { ctx: deadCtx, tools: deadTools } = createMockCtx()
  apply(deadCtx, { host: '127.0.0.1', port: bridge.port, token: 'real-token' })
  const connErr = await deadTools.get('keyboard_status').execute({})
  assert.equal(connErr.ok, false)
  assert.equal(connErr.code, 'BRIDGE_UNREACHABLE')
})
