package dev.arohi.agent.agent

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dev.arohi.agent.ArohiApp
import dev.arohi.agent.MainActivity
import dev.arohi.agent.R
import dev.arohi.agent.chat.AgentState
import dev.arohi.agent.data.AppLog
import dev.arohi.agent.data.ChatMode
import dev.arohi.agent.overlay.FloatingIconWindow
import dev.arohi.agent.overlay.WorkspaceWindow
import dev.arohi.agent.ui.chat.stateText
import dev.arohi.agent.ui.tr
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the app's process alive while the agent is connected, a worker runs, or the floating icon or
 * display is on, so Android does not close it when the app leaves the screen. It holds no agent logic: it only
 * shows the ongoing notification, the floating icon and the display, and ends itself when
 * [ArohiApp.backgroundNeeded] turns false.
 */
class AgentService : LifecycleService() {
    private var wakeLock: PowerManager.WakeLock? = null

    /** The foreground type now in force; null until the service is in the foreground. */
    private var activeType: Int? = null

    private val app get() = application as ArohiApp

    private val icon by lazy { FloatingIconWindow(this, app) }

    private val display by lazy { WorkspaceWindow(this, app) }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Agent running", "এজেন্ট চলছে"), NotificationManager.IMPORTANCE_LOW),
        )
        val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arohi:agent")
        wakeLock = lock
        // The phone is kept awake only for real work, not for showing the icon.
        lifecycleScope.launch {
            app.workNeeded.collect { needed ->
                if (needed && !lock.isHeld) lock.acquire() else if (!needed && lock.isHeld) lock.release()
            }
        }
        lifecycleScope.launch {
            app.iconWanted.collect { wanted -> if (wanted) icon.show(app.settings.current().floatingIcon) else icon.hide() }
        }
        lifecycleScope.launch {
            combine(app.workspace.state, app.iconWanted) { state, iconShown -> state to iconShown }.collect { (state, iconShown) ->
                if (Settings.canDrawOverlays(this@AgentService)) display.sync(state, iconShown)
            }
        }
        lifecycleScope.launch {
            combine(app.backgroundNeeded, app.agent.state) { needed, state -> needed to state }.collect { (needed, state) ->
                if (!needed) {
                    stopSelf()
                } else if (activeType != null) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        enterForeground()
        lifecycleScope.launch {
            when (intent?.action) {
                ACTION_STOP -> app.agent.stop()
                ACTION_START -> if (app.chatMode.value == ChatMode.VOICE) app.agent.start(withMic = true)
            }
            if (!app.backgroundNeeded.value) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        icon.hide()
        display.close()
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    /**
     * Puts the service in the foreground with the best type Android allows right now. The
     * microphone type lets listening go on off-screen, but Android grants it only with the
     * microphone permission and only while the app is visible; otherwise the plain type is used.
     */
    private fun enterForeground() {
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val wanted = if (hasMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else PLAIN_TYPE
        if (activeType == wanted) return
        val shown = notification(app.agent.state.value)
        var failure: Exception? = null
        for (type in listOf(wanted, PLAIN_TYPE).distinct()) {
            if (type == activeType) return
            try {
                startForeground(NOTIFICATION_ID, shown, type)
                activeType = type
                return
            } catch (e: SecurityException) {
                failure = e
            } catch (e: IllegalStateException) {
                failure = e
            }
        }
        if (activeType == null) {
            app.log.error(TAG, "Android refused to keep the agent running in the background", failure)
            stopSelf()
        }
    }

    private fun notification(state: AgentState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = state == AgentState.OFFLINE
        val toggle = PendingIntent.getService(
            this,
            if (off) 2 else 1,
            Intent(this, AgentService::class.java).setAction(if (off) ACTION_START else ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val label = if (off) tr("Start", "চালু করুন") else tr("Stop", "বন্ধ করুন")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_arohi)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(stateText(state))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null as Icon?, label, toggle).build())
            .build()
    }

    companion object {
        private const val TAG = "service"
        private const val CHANNEL = "agent"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "dev.arohi.agent.STOP_AGENT"
        private const val ACTION_START = "dev.arohi.agent.START_AGENT"
        private val PLAIN_TYPE =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0

        /**
         * Asks Android to start the service. Android refuses when the app is not visible and has no
         * exemption; that is logged and the agent then runs without protection from being closed.
         */
        fun start(context: Context, log: AppLog) {
            val intent = Intent(context, AgentService::class.java)
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                // Not visible: a plain start is not allowed, a foreground start may still be.
                try {
                    context.startForegroundService(intent)
                } catch (e: IllegalStateException) {
                    log.error(TAG, "Android did not allow the background service to start", e)
                }
            }
        }
    }
}
