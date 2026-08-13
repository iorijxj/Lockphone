package com.lockphone.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lockphone.MainActivity

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(
                Intent(context, com.lockphone.time.TimeGuardService::class.java),
            )
            context.startForegroundService(
                Intent(context, com.lockphone.audio.VolumeGuardService::class.java),
            )
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
