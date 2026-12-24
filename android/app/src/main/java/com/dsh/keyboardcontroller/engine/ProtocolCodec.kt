package com.dsh.keyboardcontroller.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Strict request validator and JSON serializer shared by LocalControlServer and JVM unit tests.
 */
object ProtocolCodec {
    const val DEFAULT_MAX_TEXT_LENGTH = 20000
    const val DEFAULT_MAX_BACKSPACE_COUNT = 5000
    const val DEFAULT_MAX_REPEAT = 100

    fun parseTypeRequest(
        json: JSONObject,
        defaultSpeedProfile: SpeedProfile = SpeedProfile.DEFAULT_NORMAL,
        maxTextLength: Int = DEFAULT_MAX_TEXT_LENGTH,
        modeFallback: (SpeedMode) -> SpeedProfile = { SpeedProfile.forMode(it) }
    ): TypeRequest {
        val text = if (json.has("text") && !json.isNull("text")) json.getString("text") else ""
        if (text.isEmpty()) {
            throw IllegalArgumentException("text must not be empty")
        }
        if (text.length > maxTextLength) {
            throw TextTooLongException("text length ${text.length} exceeds limit $maxTextLength")
        }

        val speedProfile = parseSpeedProfile(json, defaultSpeedProfile, modeFallback)
        val method = InputMethodMode.parse(optNonNullString(json, "method"), InputMethodMode.AUTO)
        val replace = json.optBoolean("replace", false)
        val allowClipboardFallback = json.optBoolean("allowClipboardFallback", true)
        val autoPreferInputConnection = json.optBoolean("autoPreferInputConnection", true)
        val allowPasswordFields = json.optBoolean("allowPasswordFields", false)

        return TypeRequest(
            text = text,
            speedProfile = speedProfile,
            method = method,
            replace = replace,
            allowClipboardFallback = allowClipboardFallback,
            autoPreferInputConnection = autoPreferInputConnection,
            allowPasswordFields = allowPasswordFields
        )
    }

    fun parseBackspaceRequest(
        json: JSONObject,
        defaultSpeedProfile: SpeedProfile = SpeedProfile.DEFAULT_FAST,
        maxCount: Int = DEFAULT_MAX_BACKSPACE_COUNT,
        modeFallback: (SpeedMode) -> SpeedProfile = { SpeedProfile.forMode(it) }
    ): BackspaceRequest {
        val count = json.optInt("count", 1)
        if (count < 1 || count > maxCount) {
            throw IllegalArgumentException("count must be between 1 and $maxCount")
        }
        val speedProfile = parseSpeedProfile(json, defaultSpeedProfile, modeFallback)
        val method = InputMethodMode.parse(optNonNullString(json, "method"), InputMethodMode.AUTO)
        val allowPasswordFields = json.optBoolean("allowPasswordFields", false)
        return BackspaceRequest(
            count = count,
            speedProfile = speedProfile,
            method = method,
            allowPasswordFields = allowPasswordFields
        )
    }

    fun parseSpeedProfile(
        json: JSONObject,
        fallback: SpeedProfile,
        modeFallback: (SpeedMode) -> SpeedProfile = { SpeedProfile.forMode(it) }
    ): SpeedProfile {
        val rawSpeed = optNonNullString(json, "speed")
        val mode = if (rawSpeed == null || rawSpeed.equals("DEVICE", ignoreCase = true)) {
            fallback.mode
        } else {
            SpeedMode.parse(rawSpeed, fallback.mode)
        }
        val base = if (mode == fallback.mode) fallback else modeFallback(mode)
        val cfg = json.optJSONObject("speedConfig")

        fun optLongBound(key: String, def: Long, min: Long, max: Long): Long {
            val raw = when {
                cfg != null && cfg.has(key) && !cfg.isNull(key) -> cfg.getLong(key)
                json.has(key) && !json.isNull(key) -> json.getLong(key)
                else -> def
            }
            if (raw < min || raw > max) {
                throw IllegalArgumentException("$key must be between $min and $max")
            }
            return raw
        }

        val chunkSize = optLongBound("chunkSize", base.chunkSize.toLong(), 1, 256).toInt()
        val charDelayMs = optLongBound("charDelayMs", base.charDelayMs, 0, 2000)
        val chunkDelayMs = optLongBound(
            "chunkDelayMs",
            if (mode == SpeedMode.FAST) base.chunkDelayMs else charDelayMs,
            0,
            2000
        )
        val jitterMs = optLongBound("jitterMs", base.jitterMs, 0, 1000)
        val punctuationPauseMs = optLongBound("punctuationPauseMs", base.punctuationPauseMs, 0, 5000)
        val newlinePauseMs = optLongBound("newlinePauseMs", base.newlinePauseMs, 0, 5000)

        return SpeedProfile(
            mode = mode,
            chunkSize = chunkSize,
            charDelayMs = charDelayMs,
            chunkDelayMs = chunkDelayMs,
            jitterMs = jitterMs,
            punctuationPauseMs = punctuationPauseMs,
            newlinePauseMs = newlinePauseMs
        )
    }

    fun speedProfileToJson(profile: SpeedProfile): JSONObject = JSONObject()
        .put("mode", profile.mode.name)
        .put("chunkSize", profile.chunkSize)
        .put("charDelayMs", profile.charDelayMs)
        .put("chunkDelayMs", profile.chunkDelayMs)
        .put("jitterMs", profile.jitterMs)
        .put("punctuationPauseMs", profile.punctuationPauseMs)
        .put("newlinePauseMs", profile.newlinePauseMs)

    fun parseMetaList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val v = array.optString(i, "").trim().lowercase()
            if (v == "ctrl" || v == "shift" || v == "alt") {
                out.add(v)
            }
        }
        return out
    }

    fun progressToJson(progress: TypingProgress): JSONObject {
        val obj = JSONObject()
            .put("taskId", progress.taskId)
            .put("kind", progress.kind)
            .put("state", progress.state.wireName)
            .put("typedUnits", progress.typedUnits)
            .put("totalUnits", progress.totalUnits)
            .put("typedChars", progress.typedChars)
            .put("totalChars", progress.totalChars)
            .put("progress", progress.progressRatio)
            .put("percent", progress.percent)
            .put("activeBackend", progress.activeBackend.wireName)
            .put("fallbackUsed", progress.fallbackUsed)
            .put("elapsedMs", progress.elapsedMs)
        if (progress.speedMode != null) obj.put("speedMode", progress.speedMode.name)
        if (progress.fallbackReason != null) obj.put("fallbackReason", progress.fallbackReason)
        if (progress.estimatedRemainingMs != null) obj.put("estimatedRemainingMs", progress.estimatedRemainingMs)
        if (progress.lastError != null) {
            obj.put(
                "lastError",
                JSONObject()
                    .put("code", progress.lastError.code)
                    .put("message", progress.lastError.message)
            )
        }
        return obj
    }

    fun focusToJson(focus: FocusInfo): JSONObject = JSONObject()
        .put("accessibilityConnected", focus.accessibilityConnected)
        .put("inputConnectionAvailable", focus.inputConnectionAvailable)
        .put("hasFocus", focus.hasFocus)
        .put("editable", focus.isEditable)
        .put("isPassword", focus.isPassword)
        .put("isMultiline", focus.isMultiline)
        .put("isSelfApp", focus.isSelfApp)
        .put("isSelfTestField", focus.isSelfTestField)
        .put("packageName", focus.packageName)
        .put("className", focus.className)
        .put("selectionStart", focus.selectionStart)
        .put("selectionEnd", focus.selectionEnd)

    fun errorJson(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)

    private fun optNonNullString(json: JSONObject, key: String): String? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.optString(key, "")
        return value.ifBlank { null }
    }

    class TextTooLongException(message: String) : IllegalArgumentException(message)
}
