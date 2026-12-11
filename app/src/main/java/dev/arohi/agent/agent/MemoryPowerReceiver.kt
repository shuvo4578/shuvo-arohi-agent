package dev.arohi.agent.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Kept as a source-compatible name; charging is enforced by MemoryConsolidationScheduler's JobInfo. */
class MemoryPowerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // The manifest no longer registers this receiver: Android 8+ drops most implicit broadcasts.
    }
}
