import {
  DEFAULT_SPEED_CHOICES,
  ENTER_ACTIONS,
  ENTER_MODES,
  INPUT_METHODS,
  SPEED_MODES,
  buildTypeSpeedPayload,
  resolveSpeedProfile,
} from './config.js'
import { detectDshHostEnvironment } from './compat.js'

const OUTPUT = {
  schema: {
    type: 'object',
    additionalProperties: true,
  },
  render: (_args, value) => [{ type: 'text', text: JSON.stringify(value, null, 2) }],
}

const SPEED_OBJECT_SCHEMA = {
  type: 'object',
  additionalProperties: false,
  properties: {
    mode: { type: 'string', enum: [...SPEED_MODES], description: '输入速度预设：FAST / NORMAL / NATURAL' },
    charDelayMs: { type: 'integer', minimum: 0, maximum: 2000, description: '字符间隔（毫秒）' },
    chunkDelayMs: { type: 'integer', minimum: 0, maximum: 2000, description: '分块间隔（毫秒，FAST 模式常用）' },
    chunkSize: { type: 'integer', minimum: 1, maximum: 256, description: '每批输入单元数（FAST 模式默认 24）' },
    jitterMs: { type: 'integer', minimum: 0, maximum: 1000, description: '随机波动范围（毫秒，NATURAL 模式）' },
    punctuationPauseMs: { type: 'integer', minimum: 0, maximum: 5000, description: '标点后额外停顿（毫秒）' },
    newlinePauseMs: { type: 'integer', minimum: 0, maximum: 5000, description: '换行后额外停顿（毫秒）' },
  },
}

const COMMON_KEYS = [
  'enter',
  'newline',
  'backspace',
  'delete',
  'space',
  'tab',
  'escape',
  'up',
  'down',
  'left',
  'right',
  'home',
  'end',
  'page_up',
  'page_down',
  'select_all',
  'copy',
  'paste',
  'cut',
  'back',
]

function makeTool({ name, description, properties = {}, required = [], timeoutMs, concurrencySafe = false, title, kind = 'action', run }) {
  return {
    name,
    description,
    parameters: {
      type: 'object',
      properties,
      required,
      additionalProperties: false,
    },
    output: OUTPUT,
    host: 'independent',
    isConcurrencySafe: () => concurrencySafe,
    timeoutMs,
    async execute(args, exec) {
      return run(args ?? {}, exec)
    },
    presentCall() {
      return { card: 'generic', title, kind }
    },
    presentResult(_args, result) {
      return {
        card: 'generic',
        title,
        kind,
        isError: Boolean(result?.isError),
      }
    },
  }
}

function summarizeTask(result) {
  const task = result.task || result
  const total = Number(task.totalUnits ?? task.totalChars ?? 0)
  const typed = Number(task.typedUnits ?? task.typedChars ?? 0)
  const ratio = total > 0 ? Math.min(1, Math.max(0, typed / total)) : task.state === 'completed' ? 1 : 0
  return {
    taskId: task.taskId ?? result.taskId ?? '',
    state: task.state ?? result.state ?? 'unknown',
    typedChars: Number(task.typedChars ?? typed),
    totalChars: Number(task.totalChars ?? total),
    typedUnits: typed,
    totalUnits: total,
    progress: Number(ratio.toFixed(4)),
    percent: Math.round(ratio * 100),
    speedMode: task.speedMode ?? null,
    activeBackend: task.activeBackend ?? null,
    fallbackUsed: Boolean(task.fallbackUsed),
    elapsedMs: Number(task.elapsedMs ?? 0),
    estimatedRemainingMs: task.estimatedRemainingMs ?? null,
    lastError: task.lastError ?? null,
  }
}

export function createKeyboardTools({ client, config, env = process.env }) {
  return [
    makeTool({
      name: 'keyboard_type',
      title: '键盘输入文字',
      kind: 'action',
      timeoutMs: config.typingTimeoutMs + 10000,
      description:
        '通过 Android 伴随无障碍服务向当前获得焦点的输入框输入文字（支持中文、英文、数字、标点和 Emoji），保留用户当前输入法且不更换默认输入法。' +
        'speed 支持 "FAST"（快速连续）、"NORMAL"（普通稳定）、"NATURAL"（逐字节奏+标点停顿），或传入自定义速度对象。' +
        '默认拒绝向密码输入框输入，不会绕过应用安全限制。',
      required: ['text'],
      properties: {
        text: {
          type: 'string',
          description: `要输入的文本内容（最长 ${config.maxTextLength} 字符）。`,
        },
        speed: {
          oneOf: [{ type: 'string', enum: [...DEFAULT_SPEED_CHOICES] }, SPEED_OBJECT_SCHEMA],
          description: '输入速度预设（DEVICE=跟随手机端设置，FAST | NORMAL | NATURAL）或自定义参数对象。',
        },
        method: {
          type: 'string',
          enum: [...INPUT_METHODS],
          description: '输入通道偏好：auto（默认，优先 API 33+ AccessibilityInputConnection，其次 ACTION_SET_TEXT，最后可选剪贴板粘贴）。',
        },
        replace: {
          type: 'boolean',
          description: '是否替换当前输入框全部内容（默认 false，在当前光标处插入）。',
        },
        wait: {
          type: 'boolean',
          description: '是否等待输入完成后返回（默认 true）；传 false 可立即返回 taskId 以便并行调用 pause/resume/stop/status。',
        },
        returnOnPause: {
          type: 'boolean',
          description: '当 wait=true 且任务被暂停时是否立即返回暂停状态（默认 true）。',
        },
        charDelayMs: { type: 'integer', minimum: 0, maximum: 2000, description: '覆盖字符间隔（毫秒）。' },
        chunkDelayMs: { type: 'integer', minimum: 0, maximum: 2000, description: '覆盖分块间隔（毫秒）。' },
        chunkSize: { type: 'integer', minimum: 1, maximum: 256, description: '覆盖分块大小。' },
        jitterMs: { type: 'integer', minimum: 0, maximum: 1000, description: '覆盖随机抖动（毫秒）。' },
        punctuationPauseMs: { type: 'integer', minimum: 0, maximum: 5000, description: '覆盖标点停顿（毫秒）。' },
        newlinePauseMs: { type: 'integer', minimum: 0, maximum: 5000, description: '覆盖换行停顿（毫秒）。' },
      },
      async run(args, exec) {
        const text = typeof args.text === 'string' ? args.text : String(args.text ?? '')
        if (text.length === 0) {
          return { ok: false, code: 'EMPTY_TEXT', message: 'text 不能为空' }
        }
        if (text.length > config.maxTextLength) {
          return {
            ok: false,
            code: 'TEXT_TOO_LONG',
            message: `文本长度 ${text.length} 超过上限 ${config.maxTextLength}`,
          }
        }

        let speedPayload
        try {
          speedPayload = buildTypeSpeedPayload(args.speed, config, {
            charDelayMs: args.charDelayMs,
            chunkDelayMs: args.chunkDelayMs,
            chunkSize: args.chunkSize,
            jitterMs: args.jitterMs,
            punctuationPauseMs: args.punctuationPauseMs,
            newlinePauseMs: args.newlinePauseMs,
          })
        } catch (err) {
          return { ok: false, code: 'INVALID_SPEED', message: err.message }
        }

        const method = args.method && INPUT_METHODS.includes(args.method) ? args.method : config.preferredMethod
        const replace = args.replace === true
        const wait = args.wait !== false
        const returnOnPause = args.returnOnPause !== false

        const started = await client.startType(
          {
            text,
            ...speedPayload,
            method,
            replace,
            allowClipboardFallback: config.allowClipboardFallback,
            autoPreferInputConnection: config.autoPreferInputConnection,
            allowPasswordFields: config.allowPasswordFields,
          },
          { signal: exec?.signal },
        )

        if (!started.ok) return started

        const taskId = started.taskId || started.task?.taskId || ''
        if (!wait) {
          return {
            ok: true,
            async: true,
            ...summarizeTask(started),
          }
        }

        const finished = await client.waitForTask(taskId, {
          signal: exec?.signal,
          returnOnPause,
          timeoutMs: config.typingTimeoutMs,
          onProgress: (task) => {
            if (typeof exec?.reportProgress === 'function') {
              exec.reportProgress(summarizeTask({ task }))
            }
          },
        })

        return {
          ...finished,
          ...summarizeTask(finished),
        }
      },
    }),

    makeTool({
      name: 'keyboard_press',
      title: '发送按键事件',
      kind: 'action',
      timeoutMs: config.requestTimeoutMs,
      description:
        '向当前获得焦点的输入框发送键盘按键或编辑快捷动作（如 enter, backspace, delete, space, tab, escape, up, down, left, right, home, end, select_all, copy, paste, cut, back），支持 repeat 次数与 meta 修饰键（ctrl/shift/alt）。',
      required: ['key'],
      properties: {
        key: {
          type: 'string',
          description: `按键名（常用：${COMMON_KEYS.join(', ')}）或 Android KEYCODE_* 名称。`,
        },
        repeat: {
          type: 'integer',
          minimum: 1,
          maximum: 100,
          description: '重复次数（默认 1，最大 100）。',
        },
        meta: {
          type: 'array',
          items: { type: 'string', enum: ['ctrl', 'shift', 'alt'] },
          description: '可选修饰键列表。',
        },
        method: {
          type: 'string',
          enum: [...INPUT_METHODS],
          description: '输入通道偏好（默认 auto）。',
        },
      },
      async run(args, exec) {
        const key = String(args.key ?? '').trim()
        if (!key) return { ok: false, code: 'INVALID_KEY', message: 'key 不能为空' }
        const repeat = args.repeat === undefined ? 1 : Math.min(100, Math.max(1, Math.trunc(Number(args.repeat) || 1)))
        const meta = Array.isArray(args.meta) ? args.meta.filter((m) => ['ctrl', 'shift', 'alt'].includes(m)) : []
        const method = args.method && INPUT_METHODS.includes(args.method) ? args.method : config.preferredMethod
        return client.press({ key, repeat, meta, method }, { signal: exec?.signal })
      },
    }),

    makeTool({
      name: 'keyboard_enter',
      title: '按下回车/发送键',
      kind: 'action',
      timeoutMs: config.requestTimeoutMs,
      description:
        '执行当前输入框的回车或 IME 操作键（发送/搜索/完成/前往/下一项/换行）。' +
        'mode=auto 时自动根据多行/单行和 imeOptions 决定执行动作或换行。',
      properties: {
        mode: {
          type: 'string',
          enum: [...ENTER_MODES],
          description: 'auto（默认）| action（强制 IME 动作）| newline（强制换行）。',
        },
        action: {
          type: 'string',
          enum: [...ENTER_ACTIONS],
          description: '当 mode=action 时可指定具体动作：send / search / go / done / next / previous。',
        },
        method: {
          type: 'string',
          enum: [...INPUT_METHODS],
          description: '输入通道偏好（默认 auto）。',
        },
      },
      async run(args, exec) {
        const mode = args.mode && ENTER_MODES.includes(args.mode) ? args.mode : 'auto'
        const action = args.action && ENTER_ACTIONS.includes(args.action) ? args.action : undefined
        const method = args.method && INPUT_METHODS.includes(args.method) ? args.method : config.preferredMethod
        return client.enter({ mode, action, method }, { signal: exec?.signal })
      },
    }),

    makeTool({
      name: 'keyboard_backspace',
      title: '退格删除字符',
      kind: 'action',
      timeoutMs: config.typingTimeoutMs + 10000,
      description:
        '从当前光标位置向前删除指定数量的 Unicode 字符（正确处理中文、Emoji 代理对），支持 speed 模式与暂停/恢复/停止。',
      properties: {
        count: {
          type: 'integer',
          minimum: 1,
          maximum: config.maxBackspaceCount,
          description: `删除字符数量（默认 1，最大 ${config.maxBackspaceCount}）。`,
        },
        speed: {
          oneOf: [{ type: 'string', enum: [...SPEED_MODES] }, SPEED_OBJECT_SCHEMA],
          description: '删除节奏（FAST | NORMAL | NATURAL）或自定义参数。',
        },
        wait: {
          type: 'boolean',
          description: '是否等待删除完成（默认 true）。',
        },
      },
      async run(args, exec) {
        const count = args.count === undefined ? 1 : Math.trunc(Number(args.count))
        if (!Number.isFinite(count) || count < 1 || count > config.maxBackspaceCount) {
          return {
            ok: false,
            code: 'INVALID_COUNT',
            message: `count 必须是 1 到 ${config.maxBackspaceCount} 之间的整数`,
          }
        }
        let speedProfile
        try {
          speedProfile = resolveSpeedProfile(args.speed ?? 'FAST', config)
        } catch (err) {
          return { ok: false, code: 'INVALID_SPEED', message: err.message }
        }
        const wait = args.wait !== false
        const started = await client.startBackspace(
          {
            count,
            speed: speedProfile.mode,
            speedConfig: speedProfile,
          },
          { signal: exec?.signal },
        )
        if (!started.ok) return started
        const taskId = started.taskId || started.task?.taskId || ''
        if (!wait) {
          return { ok: true, async: true, ...summarizeTask(started) }
        }
        const finished = await client.waitForTask(taskId, {
          signal: exec?.signal,
          returnOnPause: true,
          timeoutMs: config.typingTimeoutMs,
        })
        return { ...finished, ...summarizeTask(finished) }
      },
    }),

    makeTool({
      name: 'keyboard_pause',
      title: '暂停输入任务',
      kind: 'action',
      concurrencySafe: true,
      timeoutMs: config.requestTimeoutMs,
      description: '在安全字符/分块边界暂停当前正在进行的输入或退格任务，保留进度和光标位置。',
      async run(_args, exec) {
        return client.pause({ signal: exec?.signal })
      },
    }),

    makeTool({
      name: 'keyboard_resume',
      title: '恢复输入任务',
      kind: 'action',
      concurrencySafe: true,
      timeoutMs: config.typingTimeoutMs + 10000,
      description: '恢复已暂停的输入或退格任务，默认等待完成或再次暂停。',
      properties: {
        wait: {
          type: 'boolean',
          description: '是否等待任务完成（默认 false，立即返回恢复状态）。',
        },
        returnOnPause: {
          type: 'boolean',
          description: 'wait=true 时若再次暂停是否立即返回（默认 true）。',
        },
      },
      async run(args, exec) {
        const resumed = await client.resume({ signal: exec?.signal })
        if (!resumed.ok || args.wait !== true) return resumed
        const taskId = resumed.taskId || resumed.task?.taskId || ''
        const finished = await client.waitForTask(taskId, {
          signal: exec?.signal,
          returnOnPause: args.returnOnPause !== false,
          timeoutMs: config.typingTimeoutMs,
        })
        return { ...finished, ...summarizeTask(finished) }
      },
    }),

    makeTool({
      name: 'keyboard_stop',
      title: '停止输入任务',
      kind: 'action',
      concurrencySafe: true,
      timeoutMs: config.requestTimeoutMs,
      description: '立即停止并取消当前正在进行或已暂停的输入/退格任务。',
      async run(_args, exec) {
        return client.stop({ signal: exec?.signal })
      },
    }),

    makeTool({
      name: 'keyboard_status',
      title: '查看键盘控制状态',
      kind: 'read',
      concurrencySafe: true,
      timeoutMs: config.requestTimeoutMs,
      description:
        '查询 Android 伴随服务连接状态、无障碍权限、AccessibilityInputConnection 可用性、' +
        '当前默认输入法信息（确认未被更换）、当前焦点输入框元信息（绝不返回密码内容）以及当前输入任务进度。',
      async run(_args, exec) {
        const hostEnv = detectDshHostEnvironment(env)
        const tokenInfo = client.tokenInfo()
        const status = await client.status({ signal: exec?.signal })
        return {
          ...status,
          bridge: {
            url: client.baseUrl,
            ...tokenInfo,
          },
          dshHost: hostEnv,
          pluginConfig: {
            defaultSpeed: config.defaultSpeed,
            preferredMethod: config.preferredMethod,
            allowClipboardFallback: config.allowClipboardFallback,
            allowPasswordFields: config.allowPasswordFields,
            maxTextLength: config.maxTextLength,
          },
        }
      },
    }),
  ]
}
