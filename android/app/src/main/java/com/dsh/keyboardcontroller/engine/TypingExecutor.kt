package com.dsh.keyboardcontroller.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe, pausable, resumable, and cancellable typing & backspace state machine.
 * Uses a CompletableDeferred pause gate (no busy-waiting) and reports accurate progress
 * excluding paused wall time.
 */
class TypingExecutor(
    private val scope: CoroutineScope,
    private val pacing: PacingCalculator = PacingCalculator(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> if (ms > 0) delay(ms) },
    private val onProgressChanged: ((TypingProgress) -> Unit)? = null
) {
    private val lifecycleMutex = Mutex()
    private val stateLock = Any()

    private var activeJob: Job? = null
    private var pauseGate: CompletableDeferred<Unit>? = null
    private var pausedAtMs: Long? = null
    private var accumulatedPauseMs: Long = 0L
    private var taskStartMs: Long = 0L

    private val progressRef = AtomicReference(TypingProgress())

    fun snapshot(): TypingProgress {
        val current = progressRef.get()
        if (current.state == TypingState.RUNNING || current.state == TypingState.PAUSED) {
            return current.copy(elapsedMs = computeElapsedMs())
        }
        return current
    }

    private fun computeElapsedMs(): Long = synchronized(stateLock) {
        if (taskStartMs <= 0L) return 0L
        val now = clockMs()
        val ongoingPause = pausedAtMs?.let { (now - it).coerceAtLeast(0L) } ?: 0L
        return (now - taskStartMs - accumulatedPauseMs - ongoingPause).coerceAtLeast(0L)
    }

    private fun updateProgress(transform: (TypingProgress) -> TypingProgress): TypingProgress {
        while (true) {
            val prev = progressRef.get()
            val next = transform(prev).copy(elapsedMs = computeElapsedMs())
            if (progressRef.compareAndSet(prev, next)) {
                onProgressChanged?.invoke(next)
                return next
            }
        }
    }

    suspend fun startType(request: TypeRequest, sink: TextSink): TypingProgress = lifecycleMutex.withLock {
        cancelActiveLocked()

        val focus = sink.inspectFocus()
        val preflightError = validateFocus(focus, request.allowPasswordFields)
        if (preflightError != null) {
            val failed = TypingProgress(
                taskId = newTaskId(),
                kind = "type",
                state = TypingState.FAILED,
                totalUnits = 0,
                totalChars = request.text.length,
                speedMode = request.speedProfile.mode,
                lastError = preflightError
            )
            progressRef.set(failed)
            onProgressChanged?.invoke(failed)
            return failed
        }

        val chunks = TextSegmenter.segment(request.text, request.speedProfile)
        val totalUnits = chunks.sumOf { it.unitCount }
        val totalChars = chunks.sumOf { it.charCount }
        val taskId = newTaskId()

        synchronized(stateLock) {
            pauseGate = null
            pausedAtMs = null
            accumulatedPauseMs = 0L
            taskStartMs = clockMs()
        }

        val initial = TypingProgress(
            taskId = taskId,
            kind = "type",
            state = TypingState.RUNNING,
            typedUnits = 0,
            totalUnits = totalUnits,
            typedChars = 0,
            totalChars = totalChars,
            speedMode = request.speedProfile.mode,
            activeBackend = BackendKind.NONE,
            elapsedMs = 0L,
            estimatedRemainingMs = pacing.estimateTotalRemainingMs(chunks, 0, request.speedProfile)
        )
        progressRef.set(initial)
        onProgressChanged?.invoke(initial)

        activeJob = scope.launch {
            runTypeLoop(taskId, chunks, request, sink)
        }
        return initial
    }

    suspend fun startBackspace(request: BackspaceRequest, sink: TextSink): TypingProgress = lifecycleMutex.withLock {
        cancelActiveLocked()

        val focus = sink.inspectFocus()
        val preflightError = validateFocus(focus, request.allowPasswordFields)
        if (preflightError != null) {
            val failed = TypingProgress(
                taskId = newTaskId(),
                kind = "backspace",
                state = TypingState.FAILED,
                totalUnits = request.count,
                totalChars = request.count,
                speedMode = request.speedProfile.mode,
                lastError = preflightError
            )
            progressRef.set(failed)
            onProgressChanged?.invoke(failed)
            return failed
        }

        val taskId = newTaskId()
        synchronized(stateLock) {
            pauseGate = null
            pausedAtMs = null
            accumulatedPauseMs = 0L
            taskStartMs = clockMs()
        }

        val initial = TypingProgress(
            taskId = taskId,
            kind = "backspace",
            state = TypingState.RUNNING,
            typedUnits = 0,
            totalUnits = request.count,
            typedChars = 0,
            totalChars = request.count,
            speedMode = request.speedProfile.mode,
            activeBackend = BackendKind.NONE,
            elapsedMs = 0L
        )
        progressRef.set(initial)
        onProgressChanged?.invoke(initial)

        activeJob = scope.launch {
            runBackspaceLoop(request, sink)
        }
        return initial
    }

    fun pause(): Pair<Boolean, TypingProgress> {
        val snap = progressRef.get()
        if (snap.state != TypingState.RUNNING) {
            return false to snapshot()
        }
        synchronized(stateLock) {
            if (pauseGate == null) {
                pauseGate = CompletableDeferred()
                pausedAtMs = clockMs()
            }
        }
        val updated = updateProgress { it.copy(state = TypingState.PAUSED) }
        return true to updated
    }

    fun resume(): Pair<Boolean, TypingProgress> {
        val snap = progressRef.get()
        if (snap.state != TypingState.PAUSED) {
            return false to snapshot()
        }
        val gateToOpen: CompletableDeferred<Unit>?
        synchronized(stateLock) {
            val pausedStart = pausedAtMs
            if (pausedStart != null) {
                accumulatedPauseMs += (clockMs() - pausedStart).coerceAtLeast(0L)
            }
            pausedAtMs = null
            gateToOpen = pauseGate
            pauseGate = null
        }
        val updated = updateProgress { it.copy(state = TypingState.RUNNING, lastError = null) }
        gateToOpen?.complete(Unit)
        return true to updated
    }

    suspend fun stop(): Pair<Boolean, TypingProgress> = lifecycleMutex.withLock {
        val current = progressRef.get()
        if (current.state != TypingState.RUNNING && current.state != TypingState.PAUSED) {
            return false to snapshot()
        }
        updateProgress { it.copy(state = TypingState.STOPPING) }
        cancelActiveLocked()
        val final = updateProgress {
            it.copy(
                state = TypingState.STOPPED,
                estimatedRemainingMs = 0L
            )
        }
        return true to final
    }

    private suspend fun cancelActiveLocked() {
        val job = activeJob
        activeJob = null
        val gate: CompletableDeferred<Unit>?
        synchronized(stateLock) {
            gate = pauseGate
            pauseGate = null
            pausedAtMs = null
        }
        gate?.cancel()
        if (job != null && job.isActive) {
            job.cancelAndJoin()
        }
    }

    private suspend fun awaitIfPaused() {
        while (true) {
            val gate = synchronized(stateLock) { pauseGate } ?: return
            gate.await()
        }
    }

    private fun pauseForFocusLoss(error: TaskError) {
        synchronized(stateLock) {
            if (pauseGate == null) {
                pauseGate = CompletableDeferred()
                pausedAtMs = clockMs()
            }
        }
        updateProgress {
            it.copy(
                state = TypingState.PAUSED,
                lastError = error
            )
        }
    }

    private suspend fun runTypeLoop(
        taskId: String,
        chunks: List<TextChunk>,
        request: TypeRequest,
        sink: TextSink
    ) {
        if (chunks.isEmpty()) {
            updateProgress {
                it.copy(state = TypingState.COMPLETED, estimatedRemainingMs = 0L)
            }
            return
        }

        sink.beginTypingSession(replace = request.replace)
        var typedUnits = 0
        var typedChars = 0
        var usedFallback = false
        var fallbackReason: String? = null
        var lastBackend = BackendKind.NONE

        try {
            for (i in chunks.indices) {
                awaitIfPaused()

                // Re-check focus and security boundaries before every chunk.
                val focus = sink.inspectFocus()
                val focusErr = validateFocus(focus, request.allowPasswordFields)
                if (focusErr != null) {
                    if (focusErr.code == ErrorCodes.NO_FOCUS || focusErr.code == ErrorCodes.FOCUS_LOST) {
                        pauseForFocusLoss(TaskError(ErrorCodes.FOCUS_LOST, focusErr.message))
                        awaitIfPaused()
                        val recheck = validateFocus(sink.inspectFocus(), request.allowPasswordFields)
                        if (recheck != null) {
                            updateProgress {
                                it.copy(
                                    state = TypingState.FAILED,
                                    estimatedRemainingMs = 0L,
                                    lastError = recheck
                                )
                            }
                            return
                        }
                    } else {
                        updateProgress {
                            it.copy(
                                state = TypingState.FAILED,
                                estimatedRemainingMs = 0L,
                                lastError = focusErr
                            )
                        }
                        return
                    }
                }

                val chunk = chunks[i]
                val outcome = sink.insertChunk(
                    chunk = chunk.text,
                    method = request.method,
                    preferInputConnection = request.autoPreferInputConnection,
                    allowClipboardFallback = request.allowClipboardFallback,
                    allowPasswordFields = request.allowPasswordFields
                )

                if (outcome.fallbackUsed) {
                    usedFallback = true
                    if (fallbackReason == null && outcome.fallbackReason != null) {
                        fallbackReason = outcome.fallbackReason
                    }
                }

                if (!outcome.ok) {
                    // If primary per-char typing fails and clipboard fallback is allowed,
                    // paste the remaining text once to avoid repeating clipboard toasts.
                    if (request.allowClipboardFallback &&
                        request.method == InputMethodMode.AUTO &&
                        i < chunks.size - 1
                    ) {
                        val remaining = chunks.subList(i, chunks.size).joinToString("") { it.text }
                        val pasteOutcome = sink.fallbackPasteRemaining(
                            remainingText = remaining,
                            allowPasswordFields = request.allowPasswordFields
                        )
                        if (pasteOutcome.ok) {
                            typedUnits = chunks.sumOf { it.unitCount }
                            typedChars = chunks.sumOf { it.charCount }
                            updateProgress {
                                it.copy(
                                    state = TypingState.COMPLETED,
                                    typedUnits = typedUnits,
                                    typedChars = typedChars,
                                    activeBackend = BackendKind.CLIPBOARD_PASTE,
                                    fallbackUsed = true,
                                    fallbackReason = outcome.errorCode ?: "primary_backend_failed",
                                    estimatedRemainingMs = 0L,
                                    lastError = null
                                )
                            }
                            return
                        }
                    }

                    updateProgress {
                        it.copy(
                            state = TypingState.FAILED,
                            activeBackend = if (outcome.backend != BackendKind.NONE) outcome.backend else lastBackend,
                            fallbackUsed = usedFallback,
                            fallbackReason = fallbackReason,
                            estimatedRemainingMs = 0L,
                            lastError = TaskError(
                                code = outcome.errorCode ?: ErrorCodes.INPUT_REJECTED,
                                message = outcome.message ?: "Text input rejected by target field"
                            )
                        )
                    }
                    return
                }

                lastBackend = outcome.backend
                typedUnits += chunk.unitCount
                typedChars += chunk.charCount
                val isLast = i == chunks.lastIndex
                val remainingMs = pacing.estimateTotalRemainingMs(chunks, i + 1, request.speedProfile)

                updateProgress {
                    it.copy(
                        taskId = taskId,
                        typedUnits = typedUnits,
                        typedChars = typedChars,
                        activeBackend = lastBackend,
                        fallbackUsed = usedFallback,
                        fallbackReason = fallbackReason,
                        estimatedRemainingMs = remainingMs
                    )
                }

                if (!isLast) {
                    val waitMs = pacing.delayAfterChunk(chunk, request.speedProfile, isLast = false)
                    if (waitMs > 0) {
                        sleeper(waitMs)
                    }
                }
            }

            updateProgress {
                it.copy(
                    state = TypingState.COMPLETED,
                    typedUnits = typedUnits,
                    typedChars = typedChars,
                    activeBackend = lastBackend,
                    fallbackUsed = usedFallback,
                    fallbackReason = fallbackReason,
                    estimatedRemainingMs = 0L,
                    lastError = null
                )
            }
        } catch (_: CancellationException) {
            val current = progressRef.get()
            if (current.state != TypingState.STOPPED) {
                updateProgress { it.copy(state = TypingState.STOPPED, estimatedRemainingMs = 0L) }
            }
        } catch (t: Throwable) {
            updateProgress {
                it.copy(
                    state = TypingState.FAILED,
                    estimatedRemainingMs = 0L,
                    lastError = TaskError(ErrorCodes.INTERNAL_ERROR, t.message ?: t::class.java.simpleName)
                )
            }
        } finally {
            sink.endTypingSession()
        }
    }

    private suspend fun runBackspaceLoop(
        request: BackspaceRequest,
        sink: TextSink
    ) {
        val batchSize = if (request.speedProfile.mode == SpeedMode.FAST) 8 else 1
        var deleted = 0
        var usedFallback = false
        var lastBackend = BackendKind.NONE

        try {
            while (deleted < request.count) {
                awaitIfPaused()

                val focusErr = validateFocus(sink.inspectFocus(), request.allowPasswordFields)
                if (focusErr != null) {
                    updateProgress {
                        it.copy(
                            state = TypingState.FAILED,
                            estimatedRemainingMs = 0L,
                            lastError = focusErr
                        )
                    }
                    return
                }

                val step = (request.count - deleted).coerceAtMost(batchSize)
                val outcome = sink.deleteBackward(
                    count = step,
                    method = request.method,
                    preferInputConnection = true,
                    allowPasswordFields = request.allowPasswordFields
                )
                if (outcome.fallbackUsed) usedFallback = true
                if (!outcome.ok) {
                    updateProgress {
                        it.copy(
                            state = TypingState.FAILED,
                            activeBackend = outcome.backend,
                            fallbackUsed = usedFallback,
                            estimatedRemainingMs = 0L,
                            lastError = TaskError(
                                code = outcome.errorCode ?: ErrorCodes.INPUT_REJECTED,
                                message = outcome.message ?: "Backspace rejected by target field"
                            )
                        )
                    }
                    return
                }
                lastBackend = outcome.backend
                deleted += step
                val isLast = deleted >= request.count
                updateProgress {
                    it.copy(
                        typedUnits = deleted,
                        typedChars = deleted,
                        activeBackend = lastBackend,
                        fallbackUsed = usedFallback,
                        estimatedRemainingMs = if (isLast) 0L else null
                    )
                }
                if (!isLast) {
                    val waitMs = pacing.delayAfterBackspace(request.speedProfile, isLast = false)
                    if (waitMs > 0) sleeper(waitMs)
                }
            }

            updateProgress {
                it.copy(
                    state = TypingState.COMPLETED,
                    typedUnits = deleted,
                    typedChars = deleted,
                    activeBackend = lastBackend,
                    fallbackUsed = usedFallback,
                    estimatedRemainingMs = 0L,
                    lastError = null
                )
            }
        } catch (_: CancellationException) {
            val current = progressRef.get()
            if (current.state != TypingState.STOPPED) {
                updateProgress { it.copy(state = TypingState.STOPPED, estimatedRemainingMs = 0L) }
            }
        } catch (t: Throwable) {
            updateProgress {
                it.copy(
                    state = TypingState.FAILED,
                    estimatedRemainingMs = 0L,
                    lastError = TaskError(ErrorCodes.INTERNAL_ERROR, t.message ?: t::class.java.simpleName)
                )
            }
        }
    }

    companion object {
        fun validateFocus(focus: FocusInfo, allowPasswordFields: Boolean): TaskError? {
            if (!focus.accessibilityConnected) {
                return TaskError(
                    ErrorCodes.ACCESSIBILITY_OFF,
                    "无障碍服务未开启，请在系统设置中启用 DSH Keyboard Controller 无障碍服务"
                )
            }
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return TaskError(
                    ErrorCodes.SELF_PROTECTED,
                    "出于安全保护，拒绝自动向 DSH Keyboard Controller 自身的配置页面输入；请切换到目标应用或使用内置测试输入框"
                )
            }
            if (focus.isPassword && !allowPasswordFields) {
                return TaskError(
                    ErrorCodes.PASSWORD_FIELD_PROTECTED,
                    "当前焦点是密码输入框，已拒绝自动输入以保护应用安全边界，请提示用户手动输入"
                )
            }
            if (!focus.hasFocus) {
                return TaskError(
                    ErrorCodes.NO_FOCUS,
                    "当前没有获得焦点的输入框，请先点击目标输入框"
                )
            }
            if (!focus.isEditable && !focus.inputConnectionAvailable) {
                return TaskError(
                    ErrorCodes.NOT_EDITABLE,
                    "当前焦点控件不支持文本编辑"
                )
            }
            return null
        }

        private fun newTaskId(): String = "kbd-${UUID.randomUUID().toString().take(8)}"
    }
}
