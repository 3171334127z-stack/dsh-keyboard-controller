import { existsSync, readFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'

export const SPEED_MODES = Object.freeze(['FAST', 'NORMAL', 'NATURAL'])
export const DEFAULT_SPEED_CHOICES = Object.freeze(['DEVICE', 'FAST', 'NORMAL', 'NATURAL'])
export const INPUT_METHODS = Object.freeze(['auto', 'input_connection', 'set_text', 'clipboard'])
export const ENTER_MODES = Object.freeze(['auto', 'action', 'newline'])
export const ENTER_ACTIONS = Object.freeze(['send', 'search', 'go', 'done', 'next', 'previous'])

export const DEFAULT_CONFIG = Object.freeze({
  host: '127.0.0.1',
  port: 18765,
  useTls: false,
  token: '',
  tokenEnv: 'DSH_KEYBOARD_TOKEN',
  tokenFile: '',
  defaultSpeed: 'DEVICE',
  preferredMethod: 'auto',
  autoPreferInputConnection: true,
  allowClipboardFallback: true,
  allowPasswordFields: false,
  fast: Object.freeze({
    chunkSize: 24,
    chunkDelayMs: 12,
    punctuationPauseMs: 0,
    newlinePauseMs: 0,
    jitterMs: 0,
  }),
  normal: Object.freeze({
    chunkSize: 1,
    chunkDelayMs: 45,
    punctuationPauseMs: 120,
    newlinePauseMs: 180,
    jitterMs: 0,
  }),
  natural: Object.freeze({
    chunkSize: 1,
    charDelayMs: 90,
    jitterMs: 25,
    punctuationPauseMs: 260,
    newlinePauseMs: 340,
  }),
  requestTimeoutMs: 30000,
  typingTimeoutMs: 180000,
  maxTextLength: 20000,
  maxBackspaceCount: 5000,
  pollIntervalMs: 180,
})

function clampInt(value, fallback, min, max, fieldName) {
  if (value === undefined || value === null) return fallback
  const n = Number(value)
  if (!Number.isFinite(n) || !Number.isInteger(Math.round(n))) {
    throw new Error(`INVALID_CONFIG: ${fieldName} must be a finite integer`)
  }
  const rounded = Math.round(n)
  if (rounded < min || rounded > max) {
    throw new Error(`INVALID_CONFIG: ${fieldName} must be between ${min} and ${max}`)
  }
  return rounded
}

function asBool(value, fallback) {
  return typeof value === 'boolean' ? value : fallback
}

function asString(value, fallback = '') {
  return typeof value === 'string' ? value.trim() : fallback
}

export function normalizeConfig(raw = {}) {
  const input = raw && typeof raw === 'object' ? raw : {}
  const defaultSpeedRaw = asString(input.defaultSpeed, DEFAULT_CONFIG.defaultSpeed).toUpperCase()
  const defaultSpeed = DEFAULT_SPEED_CHOICES.includes(defaultSpeedRaw)
    ? defaultSpeedRaw
    : DEFAULT_CONFIG.defaultSpeed

  const preferredMethodRaw = asString(input.preferredMethod, DEFAULT_CONFIG.preferredMethod).toLowerCase()
  const preferredMethod = INPUT_METHODS.includes(preferredMethodRaw)
    ? preferredMethodRaw
    : DEFAULT_CONFIG.preferredMethod

  const fastRaw = input.fast && typeof input.fast === 'object' ? input.fast : {}
  const normalRaw = input.normal && typeof input.normal === 'object' ? input.normal : {}
  const naturalRaw = input.natural && typeof input.natural === 'object' ? input.natural : {}

  return {
    host: asString(input.host, DEFAULT_CONFIG.host) || DEFAULT_CONFIG.host,
    port: clampInt(input.port, DEFAULT_CONFIG.port, 1, 65535, 'port'),
    useTls: asBool(input.useTls, DEFAULT_CONFIG.useTls),
    token: asString(input.token, ''),
    tokenEnv: asString(input.tokenEnv, DEFAULT_CONFIG.tokenEnv) || DEFAULT_CONFIG.tokenEnv,
    tokenFile: asString(input.tokenFile, ''),
    defaultSpeed,
    preferredMethod,
    autoPreferInputConnection: asBool(
      input.autoPreferInputConnection,
      DEFAULT_CONFIG.autoPreferInputConnection,
    ),
    allowClipboardFallback: asBool(input.allowClipboardFallback, DEFAULT_CONFIG.allowClipboardFallback),
    allowPasswordFields: asBool(input.allowPasswordFields, false),
    fast: {
      chunkSize: clampInt(fastRaw.chunkSize, DEFAULT_CONFIG.fast.chunkSize, 1, 256, 'fast.chunkSize'),
      chunkDelayMs: clampInt(
        fastRaw.chunkDelayMs,
        DEFAULT_CONFIG.fast.chunkDelayMs,
        0,
        2000,
        'fast.chunkDelayMs',
      ),
      punctuationPauseMs: clampInt(
        fastRaw.punctuationPauseMs,
        DEFAULT_CONFIG.fast.punctuationPauseMs,
        0,
        5000,
        'fast.punctuationPauseMs',
      ),
      newlinePauseMs: clampInt(
        fastRaw.newlinePauseMs,
        DEFAULT_CONFIG.fast.newlinePauseMs,
        0,
        5000,
        'fast.newlinePauseMs',
      ),
      jitterMs: 0,
    },
    normal: {
      chunkSize: clampInt(normalRaw.chunkSize, DEFAULT_CONFIG.normal.chunkSize, 1, 64, 'normal.chunkSize'),
      chunkDelayMs: clampInt(
        normalRaw.chunkDelayMs,
        DEFAULT_CONFIG.normal.chunkDelayMs,
        0,
        2000,
        'normal.chunkDelayMs',
      ),
      punctuationPauseMs: clampInt(
        normalRaw.punctuationPauseMs,
        DEFAULT_CONFIG.normal.punctuationPauseMs,
        0,
        5000,
        'normal.punctuationPauseMs',
      ),
      newlinePauseMs: clampInt(
        normalRaw.newlinePauseMs,
        DEFAULT_CONFIG.normal.newlinePauseMs,
        0,
        5000,
        'normal.newlinePauseMs',
      ),
      jitterMs: 0,
    },
    natural: {
      chunkSize: 1,
      charDelayMs: clampInt(
        naturalRaw.charDelayMs,
        DEFAULT_CONFIG.natural.charDelayMs,
        0,
        2000,
        'natural.charDelayMs',
      ),
      jitterMs: clampInt(
        naturalRaw.jitterMs,
        DEFAULT_CONFIG.natural.jitterMs,
        0,
        1000,
        'natural.jitterMs',
      ),
      punctuationPauseMs: clampInt(
        naturalRaw.punctuationPauseMs,
        DEFAULT_CONFIG.natural.punctuationPauseMs,
        0,
        5000,
        'natural.punctuationPauseMs',
      ),
      newlinePauseMs: clampInt(
        naturalRaw.newlinePauseMs,
        DEFAULT_CONFIG.natural.newlinePauseMs,
        0,
        5000,
        'natural.newlinePauseMs',
      ),
    },
    requestTimeoutMs: clampInt(
      input.requestTimeoutMs,
      DEFAULT_CONFIG.requestTimeoutMs,
      1000,
      120000,
      'requestTimeoutMs',
    ),
    typingTimeoutMs: clampInt(
      input.typingTimeoutMs,
      DEFAULT_CONFIG.typingTimeoutMs,
      5000,
      600000,
      'typingTimeoutMs',
    ),
    maxTextLength: clampInt(input.maxTextLength, DEFAULT_CONFIG.maxTextLength, 1, 100000, 'maxTextLength'),
    maxBackspaceCount: clampInt(
      input.maxBackspaceCount,
      DEFAULT_CONFIG.maxBackspaceCount,
      1,
      20000,
      'maxBackspaceCount',
    ),
    pollIntervalMs: clampInt(
      input.pollIntervalMs,
      DEFAULT_CONFIG.pollIntervalMs,
      50,
      2000,
      'pollIntervalMs',
    ),
  }
}

export function resolveAuthToken(config, env = process.env) {
  if (config.token && config.token.length > 0) {
    return { token: config.token, source: 'config' }
  }
  const envName = config.tokenEnv || DEFAULT_CONFIG.tokenEnv
  const fromEnv = typeof env[envName] === 'string' ? env[envName].trim() : ''
  if (fromEnv.length > 0) {
    return { token: fromEnv, source: `env:${envName}` }
  }
  const candidates = []
  if (config.tokenFile && config.tokenFile.length > 0) {
    candidates.push(expandHome(config.tokenFile))
  }
  const dshHome = env.DSH_HOME && env.DSH_HOME.trim().length > 0 ? env.DSH_HOME.trim() : path.join(os.homedir(), '.dsh')
  candidates.push(path.join(dshHome, 'keyboard-controller-token'))

  for (const filePath of candidates) {
    try {
      if (existsSync(filePath)) {
        const value = readFileSync(filePath, 'utf8').trim()
        if (value.length > 0) {
          return { token: value, source: `file:${filePath}` }
        }
      }
    } catch {
      // Ignore unreadable candidate and continue fallback.
    }
  }
  return { token: '', source: 'missing' }
}

function expandHome(filePath) {
  if (filePath === '~') return os.homedir()
  if (filePath.startsWith('~/')) return path.join(os.homedir(), filePath.slice(2))
  return filePath
}

export function resolveSpeedProfile(speedInput, config, inlineOverrides = {}) {
  let mode = config.defaultSpeed === 'DEVICE' ? 'NORMAL' : config.defaultSpeed
  let custom = {}

  if (typeof speedInput === 'string' && speedInput.trim().length > 0) {
    const upper = speedInput.trim().toUpperCase()
    mode = upper === 'DEVICE' ? 'NORMAL' : upper
  } else if (speedInput && typeof speedInput === 'object' && !Array.isArray(speedInput)) {
    if (typeof speedInput.mode === 'string' && speedInput.mode.trim().length > 0) {
      const upper = speedInput.mode.trim().toUpperCase()
      mode = upper === 'DEVICE' ? 'NORMAL' : upper
    } else if (typeof speedInput.speed === 'string' && speedInput.speed.trim().length > 0) {
      const upper = speedInput.speed.trim().toUpperCase()
      mode = upper === 'DEVICE' ? 'NORMAL' : upper
    }
    custom = speedInput
  } else if (speedInput !== undefined && speedInput !== null) {
    throw new Error('INVALID_SPEED: speed must be FAST, NORMAL, NATURAL, DEVICE, or a speed config object')
  }

  if (!SPEED_MODES.includes(mode)) {
    throw new Error(`INVALID_SPEED: unsupported mode "${mode}". Expected FAST, NORMAL, or NATURAL.`)
  }

  const base =
    mode === 'FAST'
      ? {
          mode: 'FAST',
          chunkSize: config.fast.chunkSize,
          charDelayMs: config.fast.chunkDelayMs,
          chunkDelayMs: config.fast.chunkDelayMs,
          jitterMs: 0,
          punctuationPauseMs: config.fast.punctuationPauseMs,
          newlinePauseMs: config.fast.newlinePauseMs,
        }
      : mode === 'NATURAL'
        ? {
            mode: 'NATURAL',
            chunkSize: 1,
            charDelayMs: config.natural.charDelayMs,
            chunkDelayMs: config.natural.charDelayMs,
            jitterMs: config.natural.jitterMs,
            punctuationPauseMs: config.natural.punctuationPauseMs,
            newlinePauseMs: config.natural.newlinePauseMs,
          }
        : {
            mode: 'NORMAL',
            chunkSize: config.normal.chunkSize,
            charDelayMs: config.normal.chunkDelayMs,
            chunkDelayMs: config.normal.chunkDelayMs,
            jitterMs: 0,
            punctuationPauseMs: config.normal.punctuationPauseMs,
            newlinePauseMs: config.normal.newlinePauseMs,
          }

  const merged = { ...custom, ...filterDefined(inlineOverrides) }

  const charDelayMs =
    merged.charDelayMs !== undefined
      ? clampInt(merged.charDelayMs, base.charDelayMs, 0, 2000, 'charDelayMs')
      : base.charDelayMs
  const chunkDelayMs =
    merged.chunkDelayMs !== undefined
      ? clampInt(merged.chunkDelayMs, base.chunkDelayMs, 0, 2000, 'chunkDelayMs')
      : mode === 'FAST'
        ? base.chunkDelayMs
        : charDelayMs
  const chunkSize =
    merged.chunkSize !== undefined
      ? clampInt(merged.chunkSize, base.chunkSize, 1, 256, 'chunkSize')
      : base.chunkSize
  const jitterMs =
    merged.jitterMs !== undefined
      ? clampInt(merged.jitterMs, base.jitterMs, 0, 1000, 'jitterMs')
      : base.jitterMs
  const punctuationPauseMs =
    merged.punctuationPauseMs !== undefined
      ? clampInt(merged.punctuationPauseMs, base.punctuationPauseMs, 0, 5000, 'punctuationPauseMs')
      : base.punctuationPauseMs
  const newlinePauseMs =
    merged.newlinePauseMs !== undefined
      ? clampInt(merged.newlinePauseMs, base.newlinePauseMs, 0, 5000, 'newlinePauseMs')
      : base.newlinePauseMs

  return {
    mode,
    chunkSize,
    charDelayMs,
    chunkDelayMs,
    jitterMs,
    punctuationPauseMs,
    newlinePauseMs,
  }
}

function filterDefined(obj) {
  const out = {}
  if (!obj || typeof obj !== 'object') return out
  for (const [k, v] of Object.entries(obj)) {
    if (v !== undefined && v !== null) out[k] = v
  }
  return out
}

export function buildTypeSpeedPayload(speedInput, config, inlineOverrides = {}) {
  const inlineClean = filterDefined(inlineOverrides)
  const hasInline = Object.keys(inlineClean).length > 0

  if (speedInput === undefined || speedInput === null) {
    if (config.defaultSpeed === 'DEVICE') {
      if (!hasInline) return {}
      const overrides = validateTimingOverrides(inlineClean)
      return { speedConfig: overrides }
    }
    const profile = resolveSpeedProfile(undefined, config, inlineClean)
    return { speed: profile.mode, speedConfig: profile }
  }

  if (typeof speedInput === 'string') {
    const mode = speedInput.trim().toUpperCase()
    if (mode.length === 0 || mode === 'DEVICE') {
      if (!hasInline) return {}
      return { speedConfig: validateTimingOverrides(inlineClean) }
    }
    if (!SPEED_MODES.includes(mode)) {
      throw new Error(`INVALID_SPEED: unsupported mode "${mode}". Expected FAST, NORMAL, NATURAL, or DEVICE.`)
    }
    if (!hasInline) {
      return { speed: mode }
    }
    const overrides = validateTimingOverrides(inlineClean)
    return { speed: mode, speedConfig: overrides }
  }

  if (speedInput && typeof speedInput === 'object' && !Array.isArray(speedInput)) {
    const rawMode =
      typeof speedInput.mode === 'string' && speedInput.mode.trim().length > 0
        ? speedInput.mode.trim().toUpperCase()
        : typeof speedInput.speed === 'string' && speedInput.speed.trim().length > 0
          ? speedInput.speed.trim().toUpperCase()
          : undefined
    if (rawMode && rawMode !== 'DEVICE' && !SPEED_MODES.includes(rawMode)) {
      throw new Error(`INVALID_SPEED: unsupported mode "${rawMode}". Expected FAST, NORMAL, NATURAL, or DEVICE.`)
    }
    const merged = { ...filterDefined(speedInput), ...inlineClean }
    delete merged.mode
    delete merged.speed
    const overrides = validateTimingOverrides(merged)
    const out = {}
    if (rawMode && rawMode !== 'DEVICE') {
      out.speed = rawMode
    } else if (config.defaultSpeed !== 'DEVICE' && rawMode !== 'DEVICE') {
      out.speed = config.defaultSpeed
    }
    if (Object.keys(overrides).length > 0) {
      out.speedConfig = overrides
    }
    return out
  }

  throw new Error('INVALID_SPEED: speed must be FAST, NORMAL, NATURAL, DEVICE, or a speed config object')
}

function validateTimingOverrides(raw) {
  const out = {}
  if (raw.charDelayMs !== undefined) out.charDelayMs = clampInt(raw.charDelayMs, 0, 0, 2000, 'charDelayMs')
  if (raw.chunkDelayMs !== undefined) out.chunkDelayMs = clampInt(raw.chunkDelayMs, 0, 0, 2000, 'chunkDelayMs')
  if (raw.chunkSize !== undefined) out.chunkSize = clampInt(raw.chunkSize, 1, 1, 256, 'chunkSize')
  if (raw.jitterMs !== undefined) out.jitterMs = clampInt(raw.jitterMs, 0, 0, 1000, 'jitterMs')
  if (raw.punctuationPauseMs !== undefined) {
    out.punctuationPauseMs = clampInt(raw.punctuationPauseMs, 0, 0, 5000, 'punctuationPauseMs')
  }
  if (raw.newlinePauseMs !== undefined) {
    out.newlinePauseMs = clampInt(raw.newlinePauseMs, 0, 0, 5000, 'newlinePauseMs')
  }
  return out
}

export function isLoopbackHost(host) {
  const normalized = String(host || '').trim().toLowerCase()
  return normalized === '127.0.0.1' || normalized === 'localhost' || normalized === '::1' || normalized === '[::1]'
}
