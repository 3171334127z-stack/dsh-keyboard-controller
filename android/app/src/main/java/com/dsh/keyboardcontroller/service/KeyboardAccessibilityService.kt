package com.dsh.keyboardcontroller.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.annotation.RequiresApi
import com.dsh.keyboardcontroller.engine.BackendKind
import com.dsh.keyboardcontroller.engine.ErrorCodes
import com.dsh.keyboardcontroller.engine.FocusInfo
import com.dsh.keyboardcontroller.engine.InputMethodMode
import com.dsh.keyboardcontroller.engine.TextSegmenter
import com.dsh.keyboardcontroller.engine.TextSink
import com.dsh.keyboardcontroller.engine.WriteOutcome
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * AccessibilityService providing adaptive keyboard control WITHOUT replacing the user's IME.
 *
 * Strategy order:
 * 1. API 33+ AccessibilityInputConnection (flagInputMethodEditor) — preserves active IME,
 *    native Unicode/CJK commitText, deleteSurroundingText, performEditorAction, sendKeyEvent.
 * 2. AccessibilityNodeInfo.ACTION_SET_TEXT + ACTION_SET_SELECTION (+ ACTION_IME_ENTER on API 30+).
 * 3. Optional Clipboard + ACTION_PASTE fallback (restoring prior clipboard content when readable).
 *
 * Security boundary: strictly refuses password fields and non-playground self-app fields.
 * Never logs raw text content.
 */
class KeyboardAccessibilityService : AccessibilityService(), TextSink {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeEditorInfo: EditorInfo? = null

    @Volatile
    private var setTextBuffer: String? = null

    @Volatile
    private var setTextCursor: Int = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val info = serviceInfo
                if (info != null && (info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) == 0) {
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                    serviceInfo = info
                }
            }
        }
        instanceRef.set(this)
        BridgeRuntimeState.updateAccessibility(connected = true, inputConnectionAvailable = isInputConnectionReady())
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                BridgeRuntimeState.updateAccessibility(
                    connected = true,
                    inputConnectionAvailable = isInputConnectionReady()
                )
            }
        }
    }

    override fun onInterrupt() {
        // No audio/speech output to interrupt.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        instanceRef.compareAndSet(this, null)
        activeEditorInfo = null
        BridgeRuntimeState.updateAccessibility(connected = false, inputConnectionAvailable = false)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod {
        return ControllerInputMethod(this)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private inner class ControllerInputMethod(service: AccessibilityService) : InputMethod(service) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            activeEditorInfo = attribute
            BridgeRuntimeState.updateAccessibility(
                connected = true,
                inputConnectionAvailable = currentInputConnection != null
            )
        }

        override fun onFinishInput() {
            super.onFinishInput()
            activeEditorInfo = null
            BridgeRuntimeState.updateAccessibility(connected = true, inputConnectionAvailable = false)
        }
    }

    private fun activeInputConnectionOrNull(): InputMethod.AccessibilityInputConnection? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        return runCatching { inputMethod?.currentInputConnection }.getOrNull()
    }

    fun isInputConnectionReady(): Boolean = activeInputConnectionOrNull() != null

    fun activeImeSummary(): JSONObject {
        val id = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull().orEmpty()
        var label = ""
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val match = imm?.enabledInputMethodList?.firstOrNull { it.id == id }
            if (match != null) {
                label = match.loadLabel(packageManager).toString()
            }
        }
        return JSONObject()
            .put("id", id)
            .put("label", label)
            .put("replacedByController", false)
    }

    override fun inspectFocus(): FocusInfo {
        return runOnMainBlocking(timeoutMs = 1500) {
            val node = findFocusedInputNode()
            val ic = activeInputConnectionOrNull()
            val editor = activeEditorInfo
            val pkg = node?.packageName?.toString()
                ?: editor?.packageName
                ?: ""
            val viewId = node?.viewIdResourceName.orEmpty()
            val isSelf = pkg == packageName
            val isSelfTestAllowed = isSelf && isSafePlaygroundField(viewId)
            val inputType = node?.inputType ?: editor?.inputType ?: 0
            val isPassword = (node?.isPassword == true) || isPasswordInputType(inputType) || isPasswordPlaygroundField(viewId)
            val isMultiline = (node?.isMultiLine == true) ||
                ((inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0)
            val isEditable = node?.isEditable == true ||
                (ic != null && editor != null && editor.inputType != InputType.TYPE_NULL)
            val selStart = node?.textSelectionStart ?: -1
            val selEnd = node?.textSelectionEnd ?: -1
            val hasFocus = node != null || (ic != null && editor != null)

            FocusInfo(
                accessibilityConnected = true,
                inputConnectionAvailable = ic != null,
                hasFocus = hasFocus,
                isEditable = isEditable,
                isPassword = isPassword,
                isMultiline = isMultiline,
                isSelfApp = isSelf,
                isSelfTestField = isSelfTestAllowed,
                packageName = pkg,
                className = node?.className?.toString().orEmpty(),
                imeOptions = editor?.imeOptions ?: 0,
                inputType = inputType,
                selectionStart = selStart,
                selectionEnd = selEnd
            )
        } ?: FocusInfo(
            accessibilityConnected = true,
            inputConnectionAvailable = false,
            hasFocus = false,
            isEditable = false,
            isPassword = false,
            isMultiline = false,
            isSelfApp = false
        )
    }

    override fun beginTypingSession(replace: Boolean) {
        runOnMainBlocking(timeoutMs = 1500) {
            val node = findFocusedInputNode()
            if (node == null) {
                setTextBuffer = null
                setTextCursor = 0
                return@runOnMainBlocking
            }
            if (replace) {
                setTextBuffer = ""
                setTextCursor = 0
            } else {
                val existing = readEditableText(node)
                val selStart = node.textSelectionStart
                val selEnd = node.textSelectionEnd
                if (selStart >= 0 && selEnd >= selStart && selEnd <= existing.length) {
                    setTextBuffer = existing.removeRange(selStart, selEnd)
                    setTextCursor = selStart
                } else {
                    setTextBuffer = existing
                    setTextCursor = existing.length
                }
            }
        }
    }

    override fun endTypingSession() {
        setTextBuffer = null
        setTextCursor = 0
    }

    override fun insertChunk(
        chunk: String,
        method: InputMethodMode,
        preferInputConnection: Boolean,
        allowClipboardFallback: Boolean,
        allowPasswordFields: Boolean
    ): WriteOutcome {
        return runOnMainBlocking(timeoutMs = 2500) {
            val focus = inspectFocusDirect()
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.SELF_PROTECTED, message = "Self-protected field")
            }
            if (focus.isPassword && !allowPasswordFields) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.PASSWORD_FIELD_PROTECTED, message = "Password field protected")
            }

            val order = buildBackendOrder(method, preferInputConnection, allowClipboardFallback)
            var fallbackUsed = false
            var fallbackReason: String? = null
            var lastError = WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "No compatible input backend")

            for (backend in order) {
                val result = when (backend) {
                    BackendKind.INPUT_CONNECTION -> commitViaInputConnection(chunk)
                    BackendKind.SET_TEXT -> insertViaSetText(chunk)
                    BackendKind.CLIPBOARD_PASTE -> pasteViaClipboard(chunk)
                    else -> WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED)
                }
                if (result.ok) {
                    return@runOnMainBlocking result.copy(
                        fallbackUsed = fallbackUsed,
                        fallbackReason = fallbackReason
                    )
                }
                lastError = result
                fallbackUsed = true
                if (fallbackReason == null) {
                    fallbackReason = "${backend.wireName}:${result.errorCode ?: "failed"}"
                }
            }
            lastError.copy(fallbackUsed = fallbackUsed, fallbackReason = fallbackReason)
        } ?: WriteOutcome(false, errorCode = ErrorCodes.INTERNAL_ERROR, message = "Main thread timeout")
    }

    override fun fallbackPasteRemaining(
        remainingText: String,
        allowPasswordFields: Boolean
    ): WriteOutcome {
        return runOnMainBlocking(timeoutMs = 2500) {
            val focus = inspectFocusDirect()
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.SELF_PROTECTED, message = "Self-protected field")
            }
            if (focus.isPassword && !allowPasswordFields) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.PASSWORD_FIELD_PROTECTED, message = "Password field protected")
            }
            pasteViaClipboard(remainingText).copy(fallbackUsed = true)
        } ?: WriteOutcome(false, errorCode = ErrorCodes.INTERNAL_ERROR, message = "Main thread timeout")
    }

    override fun deleteBackward(
        count: Int,
        method: InputMethodMode,
        preferInputConnection: Boolean,
        allowPasswordFields: Boolean
    ): WriteOutcome {
        return runOnMainBlocking(timeoutMs = 2500) {
            val focus = inspectFocusDirect()
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.SELF_PROTECTED, message = "Self-protected field")
            }
            if (focus.isPassword && !allowPasswordFields) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.PASSWORD_FIELD_PROTECTED, message = "Password field protected")
            }

            if (method == InputMethodMode.AUTO || method == InputMethodMode.INPUT_CONNECTION) {
                val icRes = deleteViaInputConnection(count)
                if (icRes.ok || method == InputMethodMode.INPUT_CONNECTION) return@runOnMainBlocking icRes
            }
            deleteViaSetText(count).copy(fallbackUsed = (method == InputMethodMode.AUTO))
        } ?: WriteOutcome(false, errorCode = ErrorCodes.INTERNAL_ERROR, message = "Main thread timeout")
    }

    fun performEnter(mode: String, explicitAction: String?, method: InputMethodMode): WriteOutcome {
        return runOnMainBlocking(timeoutMs = 2500) {
            val focus = inspectFocusDirect()
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.SELF_PROTECTED, message = "Self-protected field")
            }
            if (focus.isPassword) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.PASSWORD_FIELD_PROTECTED, message = "Password field protected")
            }
            if (!focus.hasFocus) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.NO_FOCUS, message = "当前没有获得焦点的输入框")
            }

            val wantsNewline = when (mode.lowercase()) {
                "newline" -> true
                "action" -> false
                else -> focus.isMultiline
            }

            if (wantsNewline) {
                val nl = insertChunk("\n", method, preferInputConnection = true, allowClipboardFallback = false, allowPasswordFields = false)
                if (nl.ok) return@runOnMainBlocking nl
                return@runOnMainBlocking sendKeyPairViaInputConnection(KeyEvent.KEYCODE_ENTER, 0)
            }

            val imeAction = mapEditorAction(explicitAction, focus.imeOptions)
            val ic = activeInputConnectionOrNull()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ic != null && method != InputMethodMode.SET_TEXT) {
                val ok = runCatching {
                    if (imeAction != EditorInfo.IME_ACTION_NONE && imeAction != EditorInfo.IME_ACTION_UNSPECIFIED) {
                        ic.performEditorAction(imeAction)
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (ok) {
                    return@runOnMainBlocking WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val node = findFocusedInputNode()
                if (node != null && node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    return@runOnMainBlocking WriteOutcome(true, backend = BackendKind.SET_TEXT)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ic != null) {
                return@runOnMainBlocking sendKeyPairViaInputConnection(KeyEvent.KEYCODE_ENTER, 0)
            }

            WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "当前输入框不支持执行回车动作")
        } ?: WriteOutcome(false, errorCode = ErrorCodes.INTERNAL_ERROR, message = "Main thread timeout")
    }

    fun pressKey(keyName: String, repeat: Int, meta: List<String>, method: InputMethodMode): WriteOutcome {
        val normalized = keyName.trim().lowercase()
        val safeRepeat = repeat.coerceIn(1, 100)
        if (normalized == "back") {
            var ok = true
            repeat(safeRepeat) {
                ok = ok && performGlobalAction(GLOBAL_ACTION_BACK)
            }
            return WriteOutcome(ok, backend = BackendKind.GLOBAL_ACTION, errorCode = if (ok) null else ErrorCodes.INPUT_REJECTED)
        }
        if (normalized == "enter" || normalized == "newline") {
            var last = WriteOutcome(true, backend = BackendKind.NONE)
            repeat(safeRepeat) {
                last = performEnter(if (normalized == "newline") "newline" else "auto", null, method)
                if (!last.ok) return last
            }
            return last
        }
        if (normalized == "backspace") {
            return deleteBackward(safeRepeat, method, preferInputConnection = true, allowPasswordFields = false)
        }

        val metaState = meta.fold(0) { acc, m ->
            acc or when (m.lowercase()) {
                "ctrl" -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                "shift" -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                "alt" -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                else -> 0
            }
        }

        return runOnMainBlocking(timeoutMs = 2500) {
            val focus = inspectFocusDirect()
            if (focus.isSelfApp && !focus.isSelfTestField) {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.SELF_PROTECTED, message = "Self-protected field")
            }
            if (focus.isPassword && normalized != "copy" && normalized != "cut") {
                return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.PASSWORD_FIELD_PROTECTED, message = "Password field protected")
            }

            // Semantic editing commands work even on editors that ignore raw KeyEvents.
            when (normalized) {
                "select_all" -> return@runOnMainBlocking performEditMenuAction(android.R.id.selectAll)
                "copy" -> return@runOnMainBlocking performCopyCutPaste(android.R.id.copy, AccessibilityNodeInfo.ACTION_COPY)
                "paste" -> return@runOnMainBlocking performCopyCutPaste(android.R.id.paste, AccessibilityNodeInfo.ACTION_PASTE)
                "cut" -> return@runOnMainBlocking performCopyCutPaste(android.R.id.cut, AccessibilityNodeInfo.ACTION_CUT)
                "space" -> {
                    if (metaState == 0) {
                        val res = insertChunk(" ".repeat(safeRepeat), method, true, false, false)
                        if (res.ok) return@runOnMainBlocking res
                    }
                }
            }

            val keyCode = resolveKeyCode(normalized)
                ?: return@runOnMainBlocking WriteOutcome(false, errorCode = ErrorCodes.INVALID_KEY, message = "Unsupported key: $keyName")

            var last = WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED)
            repeat(safeRepeat) {
                last = sendKeyPairViaInputConnection(keyCode, metaState)
                if (!last.ok) return@runOnMainBlocking last
            }
            last
        } ?: WriteOutcome(false, errorCode = ErrorCodes.INTERNAL_ERROR, message = "Main thread timeout")
    }

    private fun performEditMenuAction(menuId: Int): WriteOutcome {
        val ic = activeInputConnectionOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ic != null) {
            ic.performContextMenuAction(menuId)
            return WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
        }
        val node = findFocusedInputNode()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.NO_FOCUS, message = "No focused input node")
        if (menuId == android.R.id.selectAll) {
            val text = readEditableText(node)
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
            return WriteOutcome(ok, backend = BackendKind.SET_TEXT, errorCode = if (ok) null else ErrorCodes.INPUT_REJECTED)
        }
        return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED)
    }

    private fun performCopyCutPaste(menuId: Int, nodeAction: Int): WriteOutcome {
        val ic = activeInputConnectionOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ic != null) {
            ic.performContextMenuAction(menuId)
            return WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
        }
        val node = findFocusedInputNode()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.NO_FOCUS, message = "No focused input node")
        val ok = node.performAction(nodeAction)
        return WriteOutcome(ok, backend = BackendKind.SET_TEXT, errorCode = if (ok) null else ErrorCodes.INPUT_REJECTED)
    }

    private fun commitViaInputConnection(chunk: String): WriteOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "Requires Android 13 (API 33+)")
        }
        val ic = activeInputConnectionOrNull()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "AccessibilityInputConnection unavailable")
        return runCatching {
            ic.commitText(chunk, 1, null)
            WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
        }.getOrElse {
            WriteOutcome(false, backend = BackendKind.INPUT_CONNECTION, errorCode = ErrorCodes.INPUT_REJECTED, message = it.message)
        }
    }

    private fun deleteViaInputConnection(count: Int): WriteOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "Requires Android 13 (API 33+)")
        }
        val ic = activeInputConnectionOrNull()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "AccessibilityInputConnection unavailable")
        return runCatching {
            var remaining = count
            while (remaining > 0) {
                val surrounding = runCatching { ic.getSurroundingText(64, 0, 0)?.text?.toString() }.getOrNull()
                if (!surrounding.isNullOrEmpty()) {
                    val graphemes = TextSegmenter.splitGraphemes(surrounding)
                    val take = remaining.coerceAtMost(graphemes.size)
                    val utf16Len = graphemes.takeLast(take).sumOf { it.length }
                    if (utf16Len > 0) {
                        ic.deleteSurroundingText(utf16Len, 0)
                        remaining -= take
                        continue
                    }
                }
                ic.deleteSurroundingText(1, 0)
                remaining -= 1
            }
            WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
        }.getOrElse {
            WriteOutcome(false, backend = BackendKind.INPUT_CONNECTION, errorCode = ErrorCodes.INPUT_REJECTED, message = it.message)
        }
    }

    private fun insertViaSetText(chunk: String): WriteOutcome {
        val node = findFocusedInputNode()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.NO_FOCUS, message = "No focused editable node")
        val base = setTextBuffer ?: readEditableText(node)
        val cursor = if (setTextBuffer != null) {
            setTextCursor.coerceIn(0, base.length)
        } else {
            val s = node.textSelectionStart
            if (s in 0..base.length) s else base.length
        }

        val updated = base.substring(0, cursor) + chunk + base.substring(cursor)
        val newCursor = cursor + chunk.length
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            return WriteOutcome(false, backend = BackendKind.SET_TEXT, errorCode = ErrorCodes.INPUT_REJECTED, message = "ACTION_SET_TEXT returned false")
        }
        setTextBuffer = updated
        setTextCursor = newCursor
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
        return WriteOutcome(true, backend = BackendKind.SET_TEXT)
    }

    private fun deleteViaSetText(count: Int): WriteOutcome {
        val node = findFocusedInputNode()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.NO_FOCUS, message = "No focused editable node")
        val current = readEditableText(node)
        val selStart = node.textSelectionStart
        val selEnd = node.textSelectionEnd
        val updated: String
        val newCursor: Int
        if (selStart >= 0 && selEnd > selStart && selEnd <= current.length) {
            updated = current.removeRange(selStart, selEnd)
            newCursor = selStart
        } else {
            val cursor = if (selStart in 0..current.length) selStart else current.length
            val before = current.substring(0, cursor)
            val after = current.substring(cursor)
            val graphemes = TextSegmenter.splitGraphemes(before)
            val keep = (graphemes.size - count).coerceAtLeast(0)
            val newBefore = graphemes.take(keep).joinToString("")
            updated = newBefore + after
            newCursor = newBefore.length
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) {
            return WriteOutcome(false, backend = BackendKind.SET_TEXT, errorCode = ErrorCodes.INPUT_REJECTED, message = "ACTION_SET_TEXT delete failed")
        }
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
        }
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
        return WriteOutcome(true, backend = BackendKind.SET_TEXT)
    }

    private fun pasteViaClipboard(text: String): WriteOutcome {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return WriteOutcome(false, errorCode = ErrorCodes.CLIPBOARD_DISABLED, message = "ClipboardManager unavailable")
        val previous = runCatching { clipboard.primaryClip }.getOrNull()
        val ok = runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("dsh_input", text))
            val ic = activeInputConnectionOrNull()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ic != null) {
                ic.performContextMenuAction(android.R.id.paste)
                true
            } else {
                val node = findFocusedInputNode()
                node?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true
            }
        }.getOrDefault(false)

        if (previous != null) {
            mainHandler.postDelayed({
                runCatching { clipboard.setPrimaryClip(previous) }
            }, 450)
        }

        return if (ok) {
            WriteOutcome(true, backend = BackendKind.CLIPBOARD_PASTE)
        } else {
            WriteOutcome(false, backend = BackendKind.CLIPBOARD_PASTE, errorCode = ErrorCodes.INPUT_REJECTED, message = "Clipboard paste rejected")
        }
    }

    private fun sendKeyPairViaInputConnection(keyCode: Int, metaState: Int): WriteOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "KeyEvent dispatch via AccessibilityInputConnection requires Android 13 (API 33+)")
        }
        val ic = activeInputConnectionOrNull()
            ?: return WriteOutcome(false, errorCode = ErrorCodes.INPUT_UNSUPPORTED, message = "No active AccessibilityInputConnection for key event")
        return runCatching {
            val now = SystemClock.uptimeMillis()
            ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
            ic.sendKeyEvent(KeyEvent(now, now + 10, KeyEvent.ACTION_UP, keyCode, 0, metaState))
            WriteOutcome(true, backend = BackendKind.INPUT_CONNECTION)
        }.getOrElse {
            WriteOutcome(false, backend = BackendKind.INPUT_CONNECTION, errorCode = ErrorCodes.INPUT_REJECTED, message = it.message)
        }
    }

    private fun buildBackendOrder(
        method: InputMethodMode,
        preferInputConnection: Boolean,
        allowClipboardFallback: Boolean
    ): List<BackendKind> = when (method) {
        InputMethodMode.INPUT_CONNECTION -> listOf(BackendKind.INPUT_CONNECTION)
        InputMethodMode.SET_TEXT -> listOf(BackendKind.SET_TEXT)
        InputMethodMode.CLIPBOARD -> if (allowClipboardFallback) listOf(BackendKind.CLIPBOARD_PASTE) else emptyList()
        InputMethodMode.AUTO -> buildList {
            if (preferInputConnection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(BackendKind.INPUT_CONNECTION)
            }
            add(BackendKind.SET_TEXT)
            if (!preferInputConnection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(BackendKind.INPUT_CONNECTION)
            }
            if (allowClipboardFallback) {
                add(BackendKind.CLIPBOARD_PASTE)
            }
        }
    }

    private fun inspectFocusDirect(): FocusInfo {
        val node = findFocusedInputNode()
        val ic = activeInputConnectionOrNull()
        val editor = activeEditorInfo
        val pkg = node?.packageName?.toString() ?: editor?.packageName ?: ""
        val viewId = node?.viewIdResourceName.orEmpty()
        val isSelf = pkg == packageName
        val isSelfTestAllowed = isSelf && isSafePlaygroundField(viewId)
        val inputType = node?.inputType ?: editor?.inputType ?: 0
        val isPassword = (node?.isPassword == true) || isPasswordInputType(inputType) || isPasswordPlaygroundField(viewId)
        val isMultiline = (node?.isMultiLine == true) || ((inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0)
        return FocusInfo(
            accessibilityConnected = true,
            inputConnectionAvailable = ic != null,
            hasFocus = node != null || (ic != null && editor != null),
            isEditable = node?.isEditable == true || (ic != null && editor != null && editor.inputType != InputType.TYPE_NULL),
            isPassword = isPassword,
            isMultiline = isMultiline,
            isSelfApp = isSelf,
            isSelfTestField = isSelfTestAllowed,
            packageName = pkg,
            className = node?.className?.toString().orEmpty(),
            imeOptions = editor?.imeOptions ?: 0,
            inputType = inputType,
            selectionStart = node?.textSelectionStart ?: -1,
            selectionEnd = node?.textSelectionEnd ?: -1
        )
    }

    private fun findFocusedInputNode(): AccessibilityNodeInfo? {
        rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { return it }
        runCatching {
            for (win in windows) {
                val root = win.root ?: continue
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null) return focused
            }
        }
        return null
    }

    private fun readEditableText(node: AccessibilityNodeInfo): String {
        if (node.isShowingHintText) return ""
        return node.text?.toString().orEmpty()
    }

    private fun isSafePlaygroundField(viewId: String): Boolean {
        val name = viewId.substringAfter(":id/", "")
        return name == "playground_single_line" ||
            name == "playground_multiline" ||
            name == "playground_search"
    }

    private fun isPasswordPlaygroundField(viewId: String): Boolean {
        return viewId.substringAfter(":id/", "") == "playground_password"
    }

    private fun isPasswordInputType(inputType: Int): Boolean {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        if (cls == InputType.TYPE_CLASS_TEXT) {
            return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        }
        if (cls == InputType.TYPE_CLASS_NUMBER) {
            return variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        return false
    }

    private fun mapEditorAction(explicit: String?, imeOptions: Int): Int {
        return when (explicit?.lowercase()) {
            "send" -> EditorInfo.IME_ACTION_SEND
            "search" -> EditorInfo.IME_ACTION_SEARCH
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            "next" -> EditorInfo.IME_ACTION_NEXT
            "previous" -> EditorInfo.IME_ACTION_PREVIOUS
            else -> imeOptions and EditorInfo.IME_MASK_ACTION
        }
    }

    private fun resolveKeyCode(normalized: String): Int? = when (normalized) {
        "tab" -> KeyEvent.KEYCODE_TAB
        "space" -> KeyEvent.KEYCODE_SPACE
        "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
        "delete", "forward_delete", "del" -> KeyEvent.KEYCODE_FORWARD_DEL
        "up", "arrow_up" -> KeyEvent.KEYCODE_DPAD_UP
        "down", "arrow_down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "left", "arrow_left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right", "arrow_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end" -> KeyEvent.KEYCODE_MOVE_END
        "page_up" -> KeyEvent.KEYCODE_PAGE_UP
        "page_down" -> KeyEvent.KEYCODE_PAGE_DOWN
        else -> {
            val upper = normalized.uppercase()
            val candidate = if (upper.startsWith("KEYCODE_")) upper else "KEYCODE_$upper"
            val code = KeyEvent.keyCodeFromString(candidate)
            if (code != KeyEvent.KEYCODE_UNKNOWN) code else null
        }
    }

    private fun <T> runOnMainBlocking(timeoutMs: Long, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val latch = CountDownLatch(1)
        val result = AtomicReference<T?>()
        mainHandler.post {
            try {
                result.set(block())
            } finally {
                latch.countDown()
            }
        }
        return if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) result.get() else null
    }

    companion object {
        private val instanceRef = AtomicReference<KeyboardAccessibilityService?>(null)

        fun getInstance(): KeyboardAccessibilityService? = instanceRef.get()
    }
}
