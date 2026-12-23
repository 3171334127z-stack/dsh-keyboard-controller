package com.dsh.keyboardcontroller.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.dsh.keyboardcontroller.data.ControllerPrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = ControllerPrefs(context)
        if (prefs.autoStartOnBoot && prefs.serviceDesiredRunning) {
            runCatching { BridgeForegroundService.start(context) }
        }
    }
}
