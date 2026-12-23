#!/usr/bin/env node
/**
 * Local smoke demo for invoking DSH Keyboard Controller plugin tools directly
 * against a running Android companion APK bridge (default http://127.0.0.1:18765).
 *
 * Usage:
 *   DSH_KEYBOARD_TOKEN="<token-from-app>" node examples/dsh-sdk-demo.mjs
 */
import { apply } from '../plugin/index.js'

const tools = new Map()
const ctx = {
  logger: console,
  tools: {
    register(def) {
      tools.set(def.name, def)
      return () => tools.delete(def.name)
    },
  },
  effect(fn) {
    return fn()
  },
  get() {
    return undefined
  },
}

apply(ctx, {
  host: process.env.DSH_KEYBOARD_HOST || '127.0.0.1',
  port: Number(process.env.DSH_KEYBOARD_PORT || 18765),
  tokenEnv: 'DSH_KEYBOARD_TOKEN',
  defaultSpeed: 'NATURAL',
})

console.log('Registered tools:', [...tools.keys()].join(', '))

const status = await tools.get('keyboard_status').execute({})
console.log('keyboard_status =>', JSON.stringify(status, null, 2))

if (!status.ok) {
  process.exit(1)
}

if (process.argv.includes('--type')) {
  const res = await tools.get('keyboard_type').execute({
    text: '你好，DSH Keyboard Controller！123 abc。',
    speed: 'NATURAL',
  })
  console.log('keyboard_type =>', JSON.stringify(res, null, 2))
}
