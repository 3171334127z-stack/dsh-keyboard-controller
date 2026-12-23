import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { KeyboardBridgeClient } from './lib/client.js'
import { normalizeConfig } from './lib/config.js'
import { createKeyboardTools } from './lib/tools.js'

export const name = 'dsh-keyboard-controller'
export const inject = ['tools']

function createSkillProvider() {
  const dir = new URL('./skills/keyboard-controller/', import.meta.url)
  const locator = fileURLToPath(new URL('SKILL.md', dir))
  const candidate = {
    name: 'keyboard-controller',
    description:
      '控制 Android 当前正在使用的手机键盘并向焦点输入框输入中英文/数字/标点：支持 FAST/NORMAL/NATURAL 速度、暂停/恢复/停止、退格、回车和进度查询，不更换用户默认输入法。',
    invocation: {
      modelInvocable: true,
      userInvocable: true,
    },
    provider: 'dsh-keyboard-controller',
    source: 'bundled',
    resourceBase: { kind: 'directory', path: fileURLToPath(dir) },
    rank: 52,
    locator,
  }

  return {
    name: 'dsh-keyboard-controller',
    async list() {
      return [candidate]
    },
    async get(target) {
      if (target?.name !== candidate.name) return undefined
      const { rank: _rank, locator: entryPath, ...summary } = candidate
      const raw = await readFile(entryPath, 'utf8')
      const body = raw.replace(/^---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/u, '').trim()
      return {
        ...summary,
        content: body,
      }
    },
  }
}

export function apply(ctx, rawConfig = {}) {
  const config = normalizeConfig(rawConfig)
  const client = new KeyboardBridgeClient(config, { logger: ctx?.logger })
  const definitions = createKeyboardTools({ client, config })

  const registerEffect = (fn, label) => {
    if (typeof ctx.effect === 'function') {
      ctx.effect(fn, label)
    } else {
      fn()
    }
  }

  for (const definition of definitions) {
    registerEffect(() => ctx.tools.register(definition), `${name}: ${definition.name}`)
  }

  // Register the bundled skill only when the active profile mounts `skills`.
  const skillProvider = createSkillProvider()
  const attachSkills = (skillsService) => {
    if (skillsService && typeof skillsService.registerProvider === 'function') {
      registerEffect(() => skillsService.registerProvider(() => skillProvider), `${name}: skill`)
    }
  }

  if (typeof ctx.inject === 'function') {
    try {
      ctx.inject(['skills'], (sctx) => attachSkills(sctx.skills))
    } catch {
      const existing = typeof ctx.get === 'function' ? ctx.get('skills') : ctx.skills
      attachSkills(existing)
    }
  } else {
    const existing = typeof ctx.get === 'function' ? ctx.get('skills') : ctx.skills
    attachSkills(existing)
  }

  ctx.logger?.info?.(
    `[${name}] loaded ${definitions.length} keyboard tools targeting ${client.baseUrl} (defaultSpeed=${config.defaultSpeed})`,
  )
}

export default {
  name,
  inject,
  apply,
}
