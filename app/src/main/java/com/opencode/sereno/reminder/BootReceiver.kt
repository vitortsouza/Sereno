package com.opencode.sereno.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.opencode.sereno.data.Prefs

/**
 * Reagenda o lembrete diário depois que o aparelho reinicia.
 * Sem isto, o alarme das 20h era perdido em cada reinicialização.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        Prefs.init(context)
        if (!Prefs.journalReminder.value) return
        runCatching { ReminderScheduler.schedule(context) }
            .onFailure { Log.w(TAG, "Não foi possível reagendar o lembrete", it) }
    }

    private companion object {
        const val TAG = "SerenoReminder"
    }
}
