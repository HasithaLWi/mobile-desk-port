package dev.deskbridge.app.util

import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight on-device crash and feature-error recorder.
 * Captures uncaught exceptions synchronously before process termination and logs caught
 * hardware/service errors so users can inspect or copy the exact message without adb.
 */
object CrashLogStore {
    private const val PREFS_NAME = "mobidock_crash_log"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_HAS_FATAL = "has_fatal"
    private const val MAX_ENTRIES = 20

    private val installed = AtomicBoolean(false)
    private val lock = Any()
    private val _logText = MutableStateFlow("")
    val logText: StateFlow<String> = _logText.asStateFlow()

    private val _hasUnreadError = MutableStateFlow(false)
    val hasUnreadError: StateFlow<Boolean> = _hasUnreadError.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!installed.compareAndSet(false, true)) return

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_ENTRIES, "").orEmpty()
        val hasFatal = prefs.getBoolean(KEY_HAS_FATAL, false)
        _logText.value = saved
        _hasUnreadError.value = hasFatal || saved.isNotBlank()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val entry = formatEntry(
                    area = "FATAL (${thread.name})",
                    message = "${throwable::class.java.name}: ${throwable.message.orEmpty()}",
                    throwable = throwable,
                    includeDeviceHeader = true,
                )
                val updated = prependEntry(entry)
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ENTRIES, updated)
                    .putBoolean(KEY_HAS_FATAL, true)
                    .commit()
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordError(area: String, message: String, throwable: Throwable? = null) {
        val entry = formatEntry(area = area, message = message, throwable = throwable)
        val updated = prependEntry(entry)
        _logText.value = updated
        _hasUnreadError.value = true
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(KEY_ENTRIES, updated)
            ?.apply()
    }

    fun clear() {
        synchronized(lock) {
            _logText.value = ""
            _hasUnreadError.value = false
            appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.remove(KEY_ENTRIES)
                ?.putBoolean(KEY_HAS_FATAL, false)
                ?.apply()
        }
    }

    fun markViewed() {
        _hasUnreadError.value = false
    }

    private fun prependEntry(entry: String): String = synchronized(lock) {
        val existing = _logText.value
            .split("\n---\n")
            .filter { it.isNotBlank() }
        val merged = (listOf(entry) + existing).take(MAX_ENTRIES)
        val joined = merged.joinToString("\n---\n")
        _logText.value = joined
        joined
    }

    private fun formatEntry(
        area: String,
        message: String,
        throwable: Throwable? = null,
        includeDeviceHeader: Boolean = false,
    ): String {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val sb = StringBuilder()
        sb.append('[').append(ts).append("] [").append(area).append("] ").append(message)
        if (includeDeviceHeader) {
            sb.append("\nDevice: ")
                .append(Build.MANUFACTURER)
                .append(' ')
                .append(Build.MODEL)
                .append(" · Android ")
                .append(Build.VERSION.RELEASE)
                .append(" (API ")
                .append(Build.VERSION.SDK_INT)
                .append(')')
        }
        if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val trace = sw.toString().lineSequence().take(18).joinToString("\n")
            sb.append('\n').append(trace)
        }
        return sb.toString()
    }
}
