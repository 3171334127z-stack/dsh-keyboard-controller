package com.dsh.keyboardcontroller.service

import com.dsh.keyboardcontroller.engine.AuthTokenHelper
import com.dsh.keyboardcontroller.engine.ProtocolCodec
import com.dsh.keyboardcontroller.engine.SpeedMode
import com.dsh.keyboardcontroller.engine.TypingProgress
import com.dsh.keyboardcontroller.engine.TypingState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class LocalControlServerAndAuthTest {

    @Test
    fun bearerTokenVerificationIsStrict() {
        val token = AuthTokenHelper.generateToken()
        assertTrue(token.length >= 40)
        assertTrue(AuthTokenHelper.verifyBearerHeader("Bearer $token", token))
        assertTrue(AuthTokenHelper.verifyBearerHeader("bearer $token", token))
        assertFalse(AuthTokenHelper.verifyBearerHeader("Bearer wrong", token))
        assertFalse(AuthTokenHelper.verifyBearerHeader("Basic $token", token))
        assertFalse(AuthTokenHelper.verifyBearerHeader(null, token))
        assertFalse(AuthTokenHelper.verifyBearerHeader("", token))
    }

    @Test
    fun protocolCodecParsesCustomNaturalSpeedConfig() {
        val json = JSONObject()
            .put("text", "你好，世界！")
            .put("speed", "NATURAL")
            .put(
                "speedConfig",
                JSONObject()
                    .put("charDelayMs", 80)
                    .put("jitterMs", 15)
                    .put("punctuationPauseMs", 250)
                    .put("newlinePauseMs", 320)
            )
        val req = ProtocolCodec.parseTypeRequest(json)
        assertEquals("你好，世界！", req.text)
        assertEquals(SpeedMode.NATURAL, req.speedProfile.mode)
        assertEquals(80L, req.speedProfile.charDelayMs)
        assertEquals(15L, req.speedProfile.jitterMs)
        assertEquals(250L, req.speedProfile.punctuationPauseMs)
        assertEquals(320L, req.speedProfile.newlinePauseMs)
    }

    @Test
    fun protocolCodecHonorsDeviceAndPerModeFallbacks() {
        val phoneDefault = com.dsh.keyboardcontroller.engine.SpeedProfile(
            mode = SpeedMode.NORMAL,
            chunkSize = 1,
            charDelayMs = 115,
            chunkDelayMs = 115,
            jitterMs = 0,
            punctuationPauseMs = 240,
            newlinePauseMs = 310
        )
        val phoneNatural = com.dsh.keyboardcontroller.engine.SpeedProfile(
            mode = SpeedMode.NATURAL,
            chunkSize = 1,
            charDelayMs = 140,
            chunkDelayMs = 140,
            jitterMs = 35,
            punctuationPauseMs = 360,
            newlinePauseMs = 420
        )

        val omitted = ProtocolCodec.parseTypeRequest(
            JSONObject().put("text", "你好"),
            defaultSpeedProfile = phoneDefault,
            modeFallback = { if (it == SpeedMode.NATURAL) phoneNatural else phoneDefault }
        )
        assertEquals(SpeedMode.NORMAL, omitted.speedProfile.mode)
        assertEquals(115L, omitted.speedProfile.charDelayMs)
        assertEquals(240L, omitted.speedProfile.punctuationPauseMs)

        val explicitDevice = ProtocolCodec.parseTypeRequest(
            JSONObject().put("text", "你好").put("speed", "DEVICE"),
            defaultSpeedProfile = phoneDefault,
            modeFallback = { if (it == SpeedMode.NATURAL) phoneNatural else phoneDefault }
        )
        assertEquals(115L, explicitDevice.speedProfile.charDelayMs)

        val naturalModeOnly = ProtocolCodec.parseTypeRequest(
            JSONObject().put("text", "你好").put("speed", "NATURAL"),
            defaultSpeedProfile = phoneDefault,
            modeFallback = { if (it == SpeedMode.NATURAL) phoneNatural else phoneDefault }
        )
        assertEquals(SpeedMode.NATURAL, naturalModeOnly.speedProfile.mode)
        assertEquals(140L, naturalModeOnly.speedProfile.charDelayMs)
        assertEquals(35L, naturalModeOnly.speedProfile.jitterMs)
    }

    @Test
    fun serverEnforcesAuthAndRoutesCommandsOverLoopback() {
        val token = AuthTokenHelper.generateToken()
        var lastTypedText = ""

        val handler = object : ControlApiHandler {
            override fun handleHealth() = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("service", "dsh-keyboard-controller"))
            override fun handleStatus() = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("task", ProtocolCodec.progressToJson(TypingProgress())))
            override fun handleType(body: JSONObject): HttpResponseData {
                lastTypedText = body.getString("text")
                val progress = TypingProgress(taskId = "t-1", kind = "type", state = TypingState.RUNNING, totalUnits = lastTypedText.length, totalChars = lastTypedText.length)
                return HttpResponseData(202, "Accepted", JSONObject().put("ok", true).put("taskId", "t-1").put("state", "running").put("task", ProtocolCodec.progressToJson(progress)))
            }
            override fun handlePress(body: JSONObject) = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("key", body.getString("key")))
            override fun handleEnter(body: JSONObject) = HttpResponseData(200, "OK", JSONObject().put("ok", true))
            override fun handleBackspace(body: JSONObject) = HttpResponseData(202, "Accepted", JSONObject().put("ok", true).put("taskId", "b-1"))
            override fun handlePause() = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("paused", true))
            override fun handleResume() = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("resumed", true))
            override fun handleStop() = HttpResponseData(200, "OK", JSONObject().put("ok", true).put("stopped", true))
        }

        val server = LocalControlServer("127.0.0.1", 0, { token }, handler, allowLan = false)
        server.start()
        try {
            val base = "http://127.0.0.1:${server.boundPort}"

            // /health works without token
            val health = (URL("$base/health").openConnection() as HttpURLConnection)
            assertEquals(200, health.responseCode)

            // /v1/status without token must return 401
            val unauth = (URL("$base/v1/status").openConnection() as HttpURLConnection)
            assertEquals(401, unauth.responseCode)

            // /v1/type with valid token and UTF-8 Chinese text succeeds
            val typeConn = (URL("$base/v1/type").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject().put("text", "你好，DSH！123").put("speed", "FAST").toString().toByteArray(Charsets.UTF_8)
            typeConn.outputStream.use { it.write(payload) }
            assertEquals(202, typeConn.responseCode)
            assertEquals("你好，DSH！123", lastTypedText)
        } finally {
            server.stop()
        }
    }
}
