package com.dsh.keyboardcontroller.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.dsh.keyboardcontroller.BuildConfig
import com.dsh.keyboardcontroller.R
import com.dsh.keyboardcontroller.data.ControllerPrefs
import com.dsh.keyboardcontroller.engine.BackendKind
import com.dsh.keyboardcontroller.engine.ErrorCodes
import com.dsh.keyboardcontroller.engine.FocusInfo
import com.dsh.keyboardcontroller.engine.InputMethodMode
import com.dsh.keyboardcontroller.engine.ProtocolCodec
import com.dsh.keyboardcontroller.engine.TextSink
import com.dsh.keyboardcontroller.engine.TypingExecutor
import com.dsh.keyboardcontroller.engine.TypingProgress
import com.dsh.keyboardcontroller.engine.TypingState
import com.dsh.keyboardcontroller.engine.WriteOutcome
import com.dsh.keyboardcontroller.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

data class RuntimeSnapshot(
    val serverRunning: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = ControllerPrefs.DEFAULT_PORT,
    val accessibilityConnected: Boolean = false,
    val inputConnectionAvailable: Boolean = false,
    val lastServerError: String? = null,
    val progress: TypingProgress = TypingProgress()
)

object BridgeRuntimeState {
    private val mutable = MutableStateFlow(RuntimeSnapshot())
    val state: StateFlow<RuntimeSnapshot> = mutable

    fun updateServer(running: Boolean, host: String, port: Int, error: String? = null) {
        mutable.value = mutable.value.copy(
            serverRunning = running,
            bindHost = host,
            port = port,
            lastServerError = error
        )
    }

    fun updateAccessibility(connected: Boolean, inputConnectionAvailable: Boolean) {
        mutable.value = mutable.value.copy(
            accessibilityConnected = connected,
            inputConnectionAvailable = inputConnectionAvailable
        )
    }

    fun updateProgress(progress: TypingProgress) {
        mutable.value = mutable.value.copy(progress = progress)
    }
}

/**
 * Foreground service hosting the authenticated LocalControlServer and TypingExecutor.
 * Provides notification-shade Pause / Resume / Stop actions while typing.
 */
class BridgeForegroundService : Service(), ControlApiHandler {

    private lateinit var prefs: ControllerPrefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var executor: TypingExecutor
    private var server: LocalControlServer? = null
    private var lastNotifyMs = 0L

    private val dynamicSink = object : TextSink {
        private fun serviceOrNull() = KeyboardAccessibilityService.getInstance()

        override fun inspectFocus(): FocusInfo {
            val svc = serviceOrNull()
            return svc?.inspectFocus() ?: FocusInfo(
                accessibilityConnected = false,
                inputConnectionAvailable = false,
                hasFocus = false,
                isEditable = false,
                isPassword = false,
                isMultiline = false,
                isSelfApp = false
            )
        }

        override fun beginTypingSession(replace: Boolean) {
            serviceOrNull()?.beginTypingSession(replace)
        }

        override fun endTypingSession() {
            serviceOrNull()?.endTypingSession()
        }

        override fun insertChunk(
            chunk: String,
            method: InputMethodMode,
            preferInputConnection: Boolean,
            allowClipboardFallback: Boolean,
            allowPasswordFields: Boolean
        ): WriteOutcome {
            val svc = serviceOrNull()
                ?: return WriteOutcome(false, errorCode = ErrorCodes.ACCESSIBILITY_OFF, message = "无障碍服务未开启")
            return svc.insertChunk(chunk, method, preferInputConnection, allowClipboardFallback, allowPasswordFields)
        }

        override fun deleteBackward(
            count: Int,
            method: InputMethodMode,
            preferInputConnection: Boolean,
            allowPasswordFields: Boolean
        ): WriteOutcome {
            val svc = serviceOrNull()
                ?: return WriteOutcome(false, errorCode = ErrorCodes.ACCESSIBILITY_OFF, message = "无障碍服务未开启")
            return svc.deleteBackward(count, method, preferInputConnection, allowPasswordFields)
        }

        override fun fallbackPasteRemaining(remainingText: String, allowPasswordFields: Boolean): WriteOutcome {
            val svc = serviceOrNull()
                ?: return WriteOutcome(false, errorCode = ErrorCodes.ACCESSIBILITY_OFF, message = "无障碍服务未开启")
            return svc.fallbackPasteRemaining(remainingText, allowPasswordFields)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = ControllerPrefs(this)
        ensureChannel()
        executor = TypingExecutor(
            scope = scope,
            onProgressChanged = { progress ->
                BridgeRuntimeState.updateProgress(progress)
                updateNotificationThrottled(progress)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                executor.pause()
                return START_STICKY
            }
            ACTION_RESUME -> {
                executor.resume()
                return START_STICKY
            }
            ACTION_STOP_TASK -> {
                runBlocking { executor.stop() }
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                prefs.serviceDesiredRunning = false
                stopBridge()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopBridge()
            }
        }

        startForegroundSafe(buildNotification(executor.snapshot()))
        startBridgeIfNeeded()
        prefs.serviceDesiredRunning = true
        return START_STICKY
    }

    private fun startForegroundSafe(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startBridgeIfNeeded() {
        if (server?.isRunning == true) return
        val host = if (prefs.lanMode) "0.0.0.0" else "127.0.0.1"
        val port = prefs.port
        try {
            val next = LocalControlServer(
                host = host,
                port = port,
                tokenProvider = { prefs.getOrCreateToken() },
                handler = this,
                allowLan = prefs.lanMode
            )
            next.start()
            server = next
            BridgeRuntimeState.updateServer(running = true, host = host, port = next.boundPort, error = null)
        } catch (e: Exception) {
            BridgeRuntimeState.updateServer(running = false, host = host, port = port, error = e.message)
        }
        updateNotification(executor.snapshot())
    }

    private fun stopBridge() {
        runBlocking { executor.stop() }
        server?.stop()
        server = null
        BridgeRuntimeState.updateServer(
            running = false,
            host = if (prefs.lanMode) "0.0.0.0" else "127.0.0.1",
            port = prefs.port,
            error = null
        )
    }

    override fun onDestroy() {
        stopBridge()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun handleHealth(): HttpResponseData {
        return HttpResponseData(
            200,
            "OK",
            JSONObject()
                .put("ok", true)
                .put("service", "dsh-keyboard-controller")
                .put("version", BuildConfig.VERSION_NAME)
        )
    }

    override fun handleStatus(): HttpResponseData {
        val svc = KeyboardAccessibilityService.getInstance()
        val focus = dynamicSink.inspectFocus()
        val progress = executor.snapshot()
        val imeInfo = svc?.activeImeSummary() ?: JSONObject()
            .put("id", "")
            .put("label", "")
            .put("replacedByController", false)

        val body = JSONObject()
            .put("ok", true)
            .put("service", "dsh-keyboard-controller")
            .put("version", BuildConfig.VERSION_NAME)
            .put("androidApiLevel", Build.VERSION.SDK_INT)
            .put("accessibilityEnabled", svc != null)
            .put("inputConnectionSupported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            .put("inputConnectionAvailable", focus.inputConnectionAvailable)
            .put("activeIme", imeInfo)
            .put("focus", ProtocolCodec.focusToJson(focus))
            .put("focusedEditable", focus.hasFocus && (focus.isEditable || focus.inputConnectionAvailable) && !focus.isPassword)
            .put("defaultSpeed", prefs.defaultSpeedMode.name)
            .put("effectiveSpeed", ProtocolCodec.speedProfileToJson(prefs.defaultSpeedProfile()))
            .put("allowClipboardFallback", prefs.allowClipboardFallback)
            .put("task", ProtocolCodec.progressToJson(progress))
            .put("capabilities", JSONObject()
                .put("inputConnection", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                .put("setText", true)
                .put("imeEnterAction", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                .put("clipboardFallback", prefs.allowClipboardFallback)
                .put("passwordFieldProtection", true)
                .put("isCustomIme", false)
            )
        return HttpResponseData(200, "OK", body)
    }

    override fun handleType(body: JSONObject): HttpResponseData {
        val req = try {
            ProtocolCodec.parseTypeRequest(
                body,
                defaultSpeedProfile = prefs.defaultSpeedProfile(),
                modeFallback = { mode -> prefs.speedProfileForMode(mode) }
            )
        } catch (e: ProtocolCodec.TextTooLongException) {
            return HttpResponseData(400, "Bad Request", ProtocolCodec.errorJson(ErrorCodes.TEXT_TOO_LONG, e.message ?: "Text too long"))
        } catch (e: Exception) {
            return HttpResponseData(400, "Bad Request", ProtocolCodec.errorJson(ErrorCodes.INVALID_ARGS, e.message ?: "Invalid arguments"))
        }

        // Apply device-side preferences unless request explicitly disabled clipboard fallback.
        val effective = req.copy(
            allowClipboardFallback = req.allowClipboardFallback && prefs.allowClipboardFallback,
            autoPreferInputConnection = req.autoPreferInputConnection && prefs.preferInputConnection,
            // Security requirement: never bypass password field restrictions.
            allowPasswordFields = false
        )

        val progress = runBlocking { executor.startType(effective, dynamicSink) }
        if (progress.state == TypingState.FAILED) {
            val code = progress.lastError?.code ?: ErrorCodes.INPUT_REJECTED
            val msg = progress.lastError?.message ?: "Typing preflight failed"
            return HttpResponseData(
                409,
                "Conflict",
                ProtocolCodec.errorJson(code, msg).put("task", ProtocolCodec.progressToJson(progress))
            )
        }

        return HttpResponseData(
            202,
            "Accepted",
            JSONObject()
                .put("ok", true)
                .put("taskId", progress.taskId)
                .put("state", progress.state.wireName)
                .put("task", ProtocolCodec.progressToJson(progress))
        )
    }

    override fun handlePress(body: JSONObject): HttpResponseData {
        val svc = KeyboardAccessibilityService.getInstance()
            ?: return HttpResponseData(503, "Service Unavailable", ProtocolCodec.errorJson(ErrorCodes.ACCESSIBILITY_OFF, "无障碍服务未开启"))
        val key = body.optString("key", "").trim()
        if (key.isEmpty()) {
            return HttpResponseData(400, "Bad Request", ProtocolCodec.errorJson(ErrorCodes.INVALID_KEY, "key is required"))
        }
        val repeat = body.optInt("repeat", 1).coerceIn(1, ProtocolCodec.DEFAULT_MAX_REPEAT)
        val meta = ProtocolCodec.parseMetaList(body.optJSONArray("meta"))
        val method = runCatching {
            InputMethodMode.parse(body.optString("method", ""), InputMethodMode.AUTO)
        }.getOrDefault(InputMethodMode.AUTO)

        val outcome = svc.pressKey(key, repeat, meta, method)
        return outcomeToResponse(outcome, JSONObject().put("key", key).put("repeat", repeat))
    }

    override fun handleEnter(body: JSONObject): HttpResponseData {
        val svc = KeyboardAccessibilityService.getInstance()
            ?: return HttpResponseData(503, "Service Unavailable", ProtocolCodec.errorJson(ErrorCodes.ACCESSIBILITY_OFF, "无障碍服务未开启"))
        val mode = body.optString("mode", "auto")
        val action = body.optString("action", "").ifBlank { null }
        val method = runCatching {
            InputMethodMode.parse(body.optString("method", ""), InputMethodMode.AUTO)
        }.getOrDefault(InputMethodMode.AUTO)

        val outcome = svc.performEnter(mode, action, method)
        return outcomeToResponse(outcome, JSONObject().put("mode", mode))
    }

    override fun handleBackspace(body: JSONObject): HttpResponseData {
        val req = try {
            ProtocolCodec.parseBackspaceRequest(body)
        } catch (e: Exception) {
            return HttpResponseData(400, "Bad Request", ProtocolCodec.errorJson(ErrorCodes.INVALID_ARGS, e.message ?: "Invalid backspace arguments"))
        }
        val progress = runBlocking { executor.startBackspace(req.copy(allowPasswordFields = false), dynamicSink) }
        if (progress.state == TypingState.FAILED) {
            val code = progress.lastError?.code ?: ErrorCodes.INPUT_REJECTED
            return HttpResponseData(
                409,
                "Conflict",
                ProtocolCodec.errorJson(code, progress.lastError?.message ?: "Backspace failed")
                    .put("task", ProtocolCodec.progressToJson(progress))
            )
        }
        return HttpResponseData(
            202,
            "Accepted",
            JSONObject()
                .put("ok", true)
                .put("taskId", progress.taskId)
                .put("state", progress.state.wireName)
                .put("task", ProtocolCodec.progressToJson(progress))
        )
    }

    override fun handlePause(): HttpResponseData {
        val (changed, progress) = executor.pause()
        return HttpResponseData(
            200,
            "OK",
            JSONObject()
                .put("ok", true)
                .put("paused", changed || progress.state == TypingState.PAUSED)
                .put("changed", changed)
                .put("task", ProtocolCodec.progressToJson(progress))
        )
    }

    override fun handleResume(): HttpResponseData {
        val (changed, progress) = executor.resume()
        return HttpResponseData(
            200,
            "OK",
            JSONObject()
                .put("ok", true)
                .put("resumed", changed)
                .put("taskId", progress.taskId)
                .put("state", progress.state.wireName)
                .put("task", ProtocolCodec.progressToJson(progress))
        )
    }

    override fun handleStop(): HttpResponseData {
        val (changed, progress) = runBlocking { executor.stop() }
        return HttpResponseData(
            200,
            "OK",
            JSONObject()
                .put("ok", true)
                .put("stopped", changed)
                .put("taskId", progress.taskId)
                .put("state", progress.state.wireName)
                .put("task", ProtocolCodec.progressToJson(progress))
        )
    }

    private fun outcomeToResponse(outcome: WriteOutcome, extra: JSONObject): HttpResponseData {
        if (outcome.ok) {
            return HttpResponseData(
                200,
                "OK",
                extra.put("ok", true)
                    .put("backend", outcome.backend.wireName)
                    .put("fallbackUsed", outcome.fallbackUsed)
            )
        }
        return HttpResponseData(
            409,
            "Conflict",
            ProtocolCodec.errorJson(
                outcome.errorCode ?: ErrorCodes.INPUT_REJECTED,
                outcome.message ?: "Operation rejected"
            ).put("backend", outcome.backend.wireName)
        )
    }

    private fun updateNotificationThrottled(progress: TypingProgress) {
        val now = System.currentTimeMillis()
        val stateChanged = progress.state != TypingState.RUNNING
        if (!stateChanged && now - lastNotifyMs < 250) return
        lastNotifyMs = now
        updateNotification(progress)
    }

    private fun updateNotification(progress: TypingProgress) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(progress))
    }

    private fun buildNotification(progress: TypingProgress): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val host = if (prefs.lanMode) "0.0.0.0" else "127.0.0.1"
        val title = when (progress.state) {
            TypingState.RUNNING -> getString(R.string.notif_typing_title, progress.percent)
            TypingState.PAUSED -> getString(R.string.notif_paused_title, progress.percent)
            else -> getString(R.string.notif_idle_title)
        }
        val text = when (progress.state) {
            TypingState.RUNNING, TypingState.PAUSED ->
                "${progress.typedUnits}/${progress.totalUnits} (${progress.activeBackend.wireName})"
            else -> "${host}:${server?.boundPort ?: prefs.port}"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_keyboard_status)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)

        if (progress.state == TypingState.RUNNING || progress.state == TypingState.PAUSED) {
            builder.setProgress(100, progress.percent, false)
            if (progress.state == TypingState.RUNNING) {
                builder.addAction(0, getString(R.string.action_pause), serviceAction(ACTION_PAUSE, 1))
            } else {
                builder.addAction(0, getString(R.string.action_resume), serviceAction(ACTION_RESUME, 2))
            }
            builder.addAction(0, getString(R.string.action_stop), serviceAction(ACTION_STOP_TASK, 3))
        } else {
            builder.addAction(0, getString(R.string.action_stop_service), serviceAction(ACTION_STOP_SERVICE, 4))
        }

        return builder.build()
    }

    private fun serviceAction(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, BridgeForegroundService::class.java).setAction(action)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.notif_channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "dsh_keyboard_bridge"
        const val NOTIFICATION_ID = 18765
        const val ACTION_START = "com.dsh.keyboardcontroller.action.START"
        const val ACTION_RESTART = "com.dsh.keyboardcontroller.action.RESTART"
        const val ACTION_PAUSE = "com.dsh.keyboardcontroller.action.PAUSE"
        const val ACTION_RESUME = "com.dsh.keyboardcontroller.action.RESUME"
        const val ACTION_STOP_TASK = "com.dsh.keyboardcontroller.action.STOP_TASK"
        const val ACTION_STOP_SERVICE = "com.dsh.keyboardcontroller.action.STOP_SERVICE"

        fun start(context: Context, action: String = ACTION_START) {
            val intent = Intent(context, BridgeForegroundService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
