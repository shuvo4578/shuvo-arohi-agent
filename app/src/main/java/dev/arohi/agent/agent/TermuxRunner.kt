package dev.arohi.agent.agent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** What a Termux command printed and how it ended. [exitCode] is null when no answer came in time. */
class TermuxResult(val exitCode: Int?, val output: String)

/**
 * Runs commands in the Termux app through its `RUN_COMMAND` service.
 * Termux must be installed, have `allow-external-apps = true` in `~/.termux/termux.properties`,
 * and this app must hold the "Run commands in Termux environment" permission.
 */
class TermuxRunner(private val context: Context) {
    private val counter = AtomicInteger()

    /**
     * @param command full path of the program, e.g. [BASH].
     * @throws PluginException when Termux is missing, not allowed, or refuses the command.
     */
    suspend fun run(command: String, args: List<String>, timeoutSeconds: Int): TermuxResult {
        if (context.packageManager.getLaunchIntentForPackage(PACKAGE) == null) {
            throw PluginException("The Termux app is not installed")
        }
        if (ContextCompat.checkSelfPermission(context, PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw PluginException(
                "Arohi may not run Termux commands yet. The user must allow 'Run commands in Termux environment' " +
                    "for Arohi in the phone's app settings",
            )
        }
        val action = "${context.packageName}.TERMUX_RESULT.${counter.incrementAndGet()}"
        val answer = CompletableDeferred<Bundle?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                answer.complete(intent.getBundleExtra(EXTRA_RESULT))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        // Termux adds the result to this intent, so it has to be mutable; the package keeps it inside this app.
        val reply = PendingIntent.getBroadcast(
            context,
            0,
            Intent(action).setPackage(context.packageName),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE,
        )
        try {
            start(command, args, reply)
            val result = withTimeoutOrNull(timeoutSeconds * 1000L) { answer.await() }
                ?: return TermuxResult(null, "")
            return read(result)
        } finally {
            context.unregisterReceiver(receiver)
            reply.cancel()
        }
    }

    private fun start(command: String, args: List<String>, reply: PendingIntent) {
        val intent = Intent(ACTION_RUN)
            .setClassName(PACKAGE, SERVICE)
            .putExtra(EXTRA_PATH, command)
            .putExtra(EXTRA_ARGUMENTS, args.toTypedArray())
            .putExtra(EXTRA_WORKDIR, HOME)
            .putExtra(EXTRA_BACKGROUND, true)
            .putExtra(EXTRA_PENDING_INTENT, reply)
        try {
            context.startForegroundService(intent)
        } catch (e: SecurityException) {
            throw PluginException("Termux refused the command: ${e.message}")
        } catch (e: IllegalStateException) {
            throw PluginException("Android did not let Termux start right now (open the Arohi app and try again): ${e.message}")
        }
    }

    private fun read(result: Bundle?): TermuxResult {
        if (result == null) throw PluginException("Termux sent no result")
        val problem = result.getString(KEY_ERROR_MESSAGE).orEmpty()
        if (result.getInt(KEY_ERROR, NO_ERROR) != NO_ERROR && problem.isNotEmpty()) {
            throw PluginException("Termux could not run the command: $problem")
        }
        val output = listOf(result.getString(KEY_STDOUT).orEmpty(), result.getString(KEY_STDERR).orEmpty())
            .filter { it.isNotBlank() }.joinToString("\n")
        if (!result.containsKey(KEY_EXIT_CODE)) throw PluginException("Termux did not report how the command ended. $problem")
        return TermuxResult(result.getInt(KEY_EXIT_CODE), output.take(MAX_OUTPUT))
    }

    companion object {
        const val BASH = "/data/data/com.termux/files/usr/bin/bash"
        const val PERMISSION = "com.termux.permission.RUN_COMMAND"
        const val MAX_OUTPUT = 6000

        private const val PACKAGE = "com.termux"
        private const val SERVICE = "com.termux.app.RunCommandService"
        private const val HOME = "/data/data/com.termux/files/home"
        private const val ACTION_RUN = "com.termux.RUN_COMMAND"
        private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        private const val EXTRA_RESULT = "result"
        private const val KEY_STDOUT = "stdout"
        private const val KEY_STDERR = "stderr"
        private const val KEY_EXIT_CODE = "exitCode"
        private const val KEY_ERROR = "err"
        private const val KEY_ERROR_MESSAGE = "errmsg"

        /** Termux reports `Activity.RESULT_OK` when the command itself could be started. */
        private const val NO_ERROR = -1
    }
}
