package com.itachi.android.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.itachi.android.ItachiApp
import com.itachi.android.voice.ItachiVoiceService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            runCatching {
                val app = context.applicationContext as? ItachiApp
                if (app?.kernel?.settings?.flag("voice.always_on", false) == true) {
                    ItachiVoiceService.start(context)
                }
            }
        }
    }
}
