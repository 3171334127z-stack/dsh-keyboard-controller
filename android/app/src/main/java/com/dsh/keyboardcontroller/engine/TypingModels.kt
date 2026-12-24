package com.dsh.keyboardcontroller.engine

enum class SpeedMode {
    FAST,
    NORMAL,
    NATURAL;

    companion object {
        fun parse(raw: String?, default: SpeedMode = NORMAL): SpeedMode {
            if (raw.isNullOrBlank()) return default
            return when (raw.trim().uppercase()) {
                "FAST" -> FAST
                "NORMAL" -> NORMAL
                "NATURAL" -> NATURAL
                else -> throw IllegalArgumentException("Unsupported speed mode: $raw")
            }
        }
    }
}

enum class InputMethodMode(val wireName: String) {
    AUTO("auto"),
    INPUT_CONNECTION("input_connection"),
    SET_TEXT("set_text"),
    CLIPBOARD("clipboard");

    companion object {
        fun parse(raw: String?, default: InputMethodMode = AUTO): InputMethodMode {
            if (raw.isNullOrBlank()) return default
            return entries.firstOrNull { it.wireName.equals(raw.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException("Unsupported input method: $raw")
        }
    }
}

enum class BackendKind(val wireName: String) {
    INPUT_CONNECTION("INPUT_CONNECTION"),
    SET_TEXT("SET_TEXT"),
    CLIPBOARD_PASTE("CLIPBOARD_PASTE"),
    GLOBAL_ACTION("GLOBAL_ACTION"),
    NONE("NONE")
}

enum class TypingState(val wireName: String) {
    IDLE("idle"),
    RUNNING("running"),
    PAUSED("paused"),
    STOPPING("stopping"),
    COMPLETED("completed"),
    STOPPED("stopped"),
    FAILED("failed")
}

data class SpeedProfile(
    val mode: SpeedMode,
    val chunkSize: Int,
    val charDelayMs: Long,
    val chunkDelayMs: Long,
    val jitterMs: Long,
    val punctuationPauseMs: Long,
    val newlinePauseMs: Long
) {
    init {
        require(chunkSize in 1..256) { "chunkSize must be between 1 and 256" }
        require(charDelayMs in 0..2000) { "charDelayMs must be between 0 and 2000" }
        require(chunkDelayMs in 0..2000) { "chunkDelayMs must be between 0 and 2000" }
        require(jitterMs in 0..1000) { "jitterMs must be between 0 and 1000" }
        require(punctuationPauseMs in 0..5000) { "punctuationPauseMs must be between 0 and 5000" }
        require(newlinePauseMs in 0..5000) { "newlinePauseMs must be between 0 and 5000" }
    }

    companion object {
        val DEFAULT_FAST = SpeedProfile(
            mode = SpeedMode.FAST,
            chunkSize = 24,
            charDelayMs = 12,
            chunkDelayMs = 12,
            jitterMs = 0,
            punctuationPauseMs = 0,
            newlinePauseMs = 0
        )

        val DEFAULT_NORMAL = SpeedProfile(
            mode = SpeedMode.NORMAL,
            chunkSize = 1,
            charDelayMs = 45,
            chunkDelayMs = 45,
            jitterMs = 0,
            punctuationPauseMs = 120,
            newlinePauseMs = 180
        )

        val DEFAULT_NATURAL = SpeedProfile(
            mode = SpeedMode.NATURAL,
            chunkSize = 1,
            charDelayMs = 90,
            chunkDelayMs = 90,
            jitterMs = 25,
            punctuationPauseMs = 260,
            newlinePauseMs = 340
        )

        fun forMode(mode: SpeedMode): SpeedProfile = when (mode) {
            SpeedMode.FAST -> DEFAULT_FAST
            SpeedMode.NORMAL -> DEFAULT_NORMAL
            SpeedMode.NATURAL -> DEFAULT_NATURAL
        }
    }
}

object ErrorCodes {
    const val OK = "OK"
    const val AUTH_FAILED = "AUTH_FAILED"
    const val ACCESSIBILITY_OFF = "ACCESSIBILITY_OFF"
    const val NO_FOCUS = "NO_FOCUS"
    const val NOT_EDITABLE = "NOT_EDITABLE"
    const val PASSWORD_FIELD_PROTECTED = "PASSWORD_FIELD_PROTECTED"
    const val SELF_PROTECTED = "SELF_PROTECTED"
    const val FOCUS_LOST = "FOCUS_LOST"
    const val INPUT_REJECTED = "INPUT_REJECTED"
    const val INPUT_UNSUPPORTED = "INPUT_UNSUPPORTED"
    const val CLIPBOARD_DISABLED = "CLIPBOARD_DISABLED"
    const val INVALID_ARGS = "INVALID_ARGS"
    const val INVALID_KEY = "INVALID_KEY"
    const val TEXT_TOO_LONG = "TEXT_TOO_LONG"
    const val NO_ACTIVE_TASK = "NO_ACTIVE_TASK"
    const val NOT_PAUSED = "NOT_PAUSED"
    const val INTERNAL_ERROR = "INTERNAL_ERROR"
}

data class TaskError(
    val code: String,
    val message: String
)

data class FocusInfo(
    val accessibilityConnected: Boolean,
    val inputConnectionAvailable: Boolean,
    val hasFocus: Boolean,
    val isEditable: Boolean,
    val isPassword: Boolean,
    val isMultiline: Boolean,
    val isSelfApp: Boolean,
    val isSelfTestField: Boolean = false,
    val packageName: String = "",
    val className: String = "",
    val imeOptions: Int = 0,
    val inputType: Int = 0,
    val selectionStart: Int = -1,
    val selectionEnd: Int = -1
)

data class TypingProgress(
    val taskId: String = "",
    val kind: String = "none",
    val state: TypingState = TypingState.IDLE,
    val typedUnits: Int = 0,
    val totalUnits: Int = 0,
    val typedChars: Int = 0,
    val totalChars: Int = 0,
    val speedMode: SpeedMode? = null,
    val activeBackend: BackendKind = BackendKind.NONE,
    val fallbackUsed: Boolean = false,
    val fallbackReason: String? = null,
    val elapsedMs: Long = 0,
    val estimatedRemainingMs: Long? = null,
    val lastError: TaskError? = null
) {
    val progressRatio: Double
        get() = when {
            totalUnits > 0 -> (typedUnits.toDouble() / totalUnits.toDouble()).coerceIn(0.0, 1.0)
            state == TypingState.COMPLETED -> 1.0
            else -> 0.0
        }

    val percent: Int
        get() = Math.round(progressRatio * 100.0).toInt().coerceIn(0, 100)
}

data class WriteOutcome(
    val ok: Boolean,
    val backend: BackendKind = BackendKind.NONE,
    val errorCode: String? = null,
    val message: String? = null,
    val fallbackUsed: Boolean = false,
    val fallbackReason: String? = null
)

data class TypeRequest(
    val text: String,
    val speedProfile: SpeedProfile,
    val method: InputMethodMode = InputMethodMode.AUTO,
    val replace: Boolean = false,
    val allowClipboardFallback: Boolean = true,
    val autoPreferInputConnection: Boolean = true,
    val allowPasswordFields: Boolean = false
)

data class BackspaceRequest(
    val count: Int,
    val speedProfile: SpeedProfile,
    val method: InputMethodMode = InputMethodMode.AUTO,
    val allowPasswordFields: Boolean = false
)

interface TextSink {
    fun inspectFocus(): FocusInfo
    fun beginTypingSession(replace: Boolean) {}
    fun endTypingSession() {}
    fun insertChunk(
        chunk: String,
        method: InputMethodMode,
        preferInputConnection: Boolean,
        allowClipboardFallback: Boolean,
        allowPasswordFields: Boolean
    ): WriteOutcome

    fun deleteBackward(
        count: Int,
        method: InputMethodMode,
        preferInputConnection: Boolean,
        allowPasswordFields: Boolean
    ): WriteOutcome

    fun fallbackPasteRemaining(
        remainingText: String,
        allowPasswordFields: Boolean
    ): WriteOutcome = WriteOutcome(
        ok = false,
        errorCode = ErrorCodes.INPUT_UNSUPPORTED,
        message = "Clipboard fallback not supported by this sink"
    )
}
