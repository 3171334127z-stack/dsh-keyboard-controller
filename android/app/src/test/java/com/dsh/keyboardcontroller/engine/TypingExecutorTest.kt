package com.dsh.keyboardcontroller.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class TypingExecutorTest {

    private class FakeSink(
        var focus: FocusInfo = FocusInfo(
            accessibilityConnected = true,
            inputConnectionAvailable = true,
            hasFocus = true,
            isEditable = true,
            isPassword = false,
            isMultiline = true,
            isSelfApp = false
        ),
        var failInsertAt: Int? = null,
        var clipboardPasteOk: Boolean = false
    ) : TextSink {
        val inserted = StringBuilder()
        var insertCalls = 0
        var deletedCount = 0
        var sessionStarted = false
        var sessionEnded = false

        override fun inspectFocus(): FocusInfo = focus

        override fun beginTypingSession(replace: Boolean) {
            sessionStarted = true
            if (replace) inserted.clear()
        }

        override fun endTypingSession() {
            sessionEnded = true
        }

        override fun insertChunk(
            chunk: String,
            method: InputMethodMode,
            preferInputConnection: Boolean,
            allowClipboardFallback: Boolean,
            allowPasswordFields: Boolean
        ): WriteOutcome {
            insertCalls += 1
            if (failInsertAt != null && insertCalls >= failInsertAt!!) {
                return WriteOutcome(false, BackendKind.INPUT_CONNECTION, ErrorCodes.INPUT_REJECTED, "rejected")
            }
            inserted.append(chunk)
            return WriteOutcome(true, BackendKind.INPUT_CONNECTION)
        }

        override fun fallbackPasteRemaining(remainingText: String, allowPasswordFields: Boolean): WriteOutcome {
            if (!clipboardPasteOk) {
                return WriteOutcome(false, BackendKind.CLIPBOARD_PASTE, ErrorCodes.INPUT_REJECTED, "paste failed")
            }
            inserted.append(remainingText)
            return WriteOutcome(true, BackendKind.CLIPBOARD_PASTE, fallbackUsed = true)
        }

        override fun deleteBackward(
            count: Int,
            method: InputMethodMode,
            preferInputConnection: Boolean,
            allowPasswordFields: Boolean
        ): WriteOutcome {
            val take = count.coerceAtMost(inserted.length)
            if (take > 0) inserted.delete(inserted.length - take, inserted.length)
            deletedCount += count
            return WriteOutcome(true, BackendKind.INPUT_CONNECTION)
        }
    }

    @Test
    fun blocksPasswordFieldsAndSelfProtectedFields() = runTest {
        val executor = TypingExecutor(backgroundScope)
        val pwSink = FakeSink(
            focus = FocusInfo(
                accessibilityConnected = true,
                inputConnectionAvailable = true,
                hasFocus = true,
                isEditable = true,
                isPassword = true,
                isMultiline = false,
                isSelfApp = false
            )
        )
        val p1 = executor.startType(TypeRequest("secret", SpeedProfile.DEFAULT_FAST), pwSink)
        assertEquals(TypingState.FAILED, p1.state)
        assertEquals(ErrorCodes.PASSWORD_FIELD_PROTECTED, p1.lastError?.code)
        assertEquals("", pwSink.inserted.toString())

        val selfSink = FakeSink(
            focus = FocusInfo(
                accessibilityConnected = true,
                inputConnectionAvailable = true,
                hasFocus = true,
                isEditable = true,
                isPassword = false,
                isMultiline = false,
                isSelfApp = true,
                isSelfTestField = false
            )
        )
        val p2 = executor.startType(TypeRequest("hello", SpeedProfile.DEFAULT_FAST), selfSink)
        assertEquals(TypingState.FAILED, p2.state)
        assertEquals(ErrorCodes.SELF_PROTECTED, p2.lastError?.code)
    }

    @Test
    fun allowsPauseResumeAndTracksProgressWithoutBusyWait() = runTest {
        val fakeClock = AtomicLong(1000L)
        val reachedSecond = CompletableDeferred<Unit>()
        val stepCounter = AtomicInteger(0)

        val executor = TypingExecutor(
            scope = backgroundScope,
            clockMs = { fakeClock.get() },
            sleeper = {
                if (stepCounter.incrementAndGet() == 2) {
                    reachedSecond.complete(Unit)
                }
                delay(5)
            }
        )
        val sink = FakeSink()
        val profile = SpeedProfile.DEFAULT_NORMAL.copy(chunkDelayMs = 5, punctuationPauseMs = 0, newlinePauseMs = 0)
        executor.startType(TypeRequest("你好AB", profile), sink)

        reachedSecond.await()
        val (paused, pausedSnap) = executor.pause()
        assertTrue(paused)
        assertEquals(TypingState.PAUSED, pausedSnap.state)
        val typedAtPause = pausedSnap.typedUnits
        assertTrue("Expected partial typing, got $typedAtPause", typedAtPause in 1..3)

        // Advance clock during pause — paused duration must be excluded from elapsedMs.
        fakeClock.addAndGet(5000L)
        val (resumed, resumedSnap) = executor.resume()
        assertTrue(resumed)
        assertEquals(TypingState.RUNNING, resumedSnap.state)

        // Wait until finished.
        repeat(50) {
            if (executor.snapshot().state == TypingState.COMPLETED) return@repeat
            delay(10)
        }
        val finalSnap = executor.snapshot()
        assertEquals(TypingState.COMPLETED, finalSnap.state)
        assertEquals("你好AB", sink.inserted.toString())
        assertEquals(4, finalSnap.typedUnits)
        assertEquals(100, finalSnap.percent)
        assertTrue(sink.sessionStarted && sink.sessionEnded)
        assertEquals(0L, finalSnap.elapsedMs)
    }

    @Test
    fun stopCancelsRunningTaskCleanly() = runTest {
        val entered = CompletableDeferred<Unit>()
        val executor = TypingExecutor(
            scope = backgroundScope,
            sleeper = {
                entered.complete(Unit)
                delay(10_000)
            }
        )
        val sink = FakeSink()
        executor.startType(TypeRequest("abcdefghijklmnopqrstuvwxyz", SpeedProfile.DEFAULT_NORMAL), sink)
        entered.await()

        val (stopped, snap) = executor.stop()
        assertTrue(stopped)
        assertEquals(TypingState.STOPPED, snap.state)
        assertTrue(snap.typedUnits < snap.totalUnits)
        assertTrue(sink.sessionEnded)
    }

    @Test
    fun clipboardFallbackCompletesRemainingTextWhenPrimaryRejects() = runTest {
        val executor = TypingExecutor(scope = backgroundScope, sleeper = {})
        val sink = FakeSink(failInsertAt = 3, clipboardPasteOk = true)
        val profile = SpeedProfile.DEFAULT_NORMAL.copy(chunkDelayMs = 0, punctuationPauseMs = 0, newlinePauseMs = 0)
        executor.startType(TypeRequest("你好世界", profile, allowClipboardFallback = true), sink)

        repeat(30) {
            if (executor.snapshot().state == TypingState.COMPLETED) return@repeat
            delay(5)
        }
        val finalSnap = executor.snapshot()
        assertEquals(TypingState.COMPLETED, finalSnap.state)
        assertTrue(finalSnap.fallbackUsed)
        assertEquals(BackendKind.CLIPBOARD_PASTE, finalSnap.activeBackend)
        assertEquals("你好世界", sink.inserted.toString())
    }

    @Test
    fun backspaceRemovesExpectedCount() = runTest {
        val executor = TypingExecutor(scope = backgroundScope, sleeper = {})
        val sink = FakeSink()
        sink.inserted.append("HelloWorld")
        executor.startBackspace(BackspaceRequest(5, SpeedProfile.DEFAULT_FAST), sink)

        repeat(30) {
            if (executor.snapshot().state == TypingState.COMPLETED) return@repeat
            delay(5)
        }
        assertEquals(TypingState.COMPLETED, executor.snapshot().state)
        assertEquals("Hello", sink.inserted.toString())
        assertEquals(5, sink.deletedCount)
        assertFalse(executor.pause().first)
    }

    @Test
    fun midTypingPasswordFocusChangeImmediatelyFails() = runTest {
        val sink = FakeSink()
        var calls = 0
        val executor = TypingExecutor(
            scope = backgroundScope,
            sleeper = {
                calls += 1
                if (calls == 1) {
                    sink.focus = sink.focus.copy(isPassword = true)
                }
            }
        )
        val profile = SpeedProfile.DEFAULT_NORMAL.copy(chunkDelayMs = 1, punctuationPauseMs = 0, newlinePauseMs = 0)
        executor.startType(TypeRequest("abcd", profile), sink)

        repeat(30) {
            if (executor.snapshot().state == TypingState.FAILED) return@repeat
            delay(5)
        }
        val finalSnap = executor.snapshot()
        assertEquals(TypingState.FAILED, finalSnap.state)
        assertEquals(ErrorCodes.PASSWORD_FIELD_PROTECTED, finalSnap.lastError?.code)
        assertEquals("a", sink.inserted.toString())
    }
}
