package com.arif.goku

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import java.io.PrintWriter
import java.io.StringWriter

data class CrashReportSnapshot(
    val hasRecoveredCrash: Boolean = false,
    val isSafeModeActive: Boolean = false,
    val summary: String = "",
    val stackTrace: String = "",
    val timestampMs: Long = 0L
)

/**
 * Global CrashShield & Safe-Mode coordinator for GokuAgent.
 *
 * Installs before any subsystem initialization so uncaught JVM / Coroutine crashes are
 * persisted safely into plain SharedPreferences (`goku_crash_shield`), preventing startup
 * crash loops (Safe Mode triggered if 2 crashes occur within 15 seconds) and allowing
 * Dashboard & Auto-Doctor to diagnose and recover cleanly.
 */
object CrashShield {

    private const val TAG = "GokuCrashShield"
    private const val PREFS_NAME = "goku_crash_shield"
    private const val KEY_HAS_UNSEEN_CRASH = "has_unseen_crash"
    private const val KEY_SAFE_MODE_ACTIVE = "safe_mode_active"
    private const val KEY_LAST_SUMMARY = "last_crash_summary"
    private const val KEY_LAST_STACK = "last_crash_stack"
    private const val KEY_LAST_TIMESTAMP_MS = "last_crash_timestamp_ms"
    private const val KEY_PREV_TIMESTAMP_MS = "prev_crash_timestamp_ms"
    private const val MAX_STACK_CHARS = 4_000

    const val CRASH_LOOP_WINDOW_MS = 15_000L

    @Volatile
    private var installed = false

    @Volatile
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Volatile
    private var cachedAppContext: Context? = null

    val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught coroutine exception shielded", throwable)
        cachedAppContext?.let { ctx ->
            recordNonFatal(ctx, "Coroutine failure", throwable)
        }
    }

    @Synchronized
    fun install(context: Context) {
        val appCtx = context.applicationContext ?: context
        cachedAppContext = appCtx
        if (installed) return

        val existing = Thread.getDefaultUncaughtExceptionHandler()
        if (existing !is CrashShieldExceptionHandler) {
            previousHandler = existing
            Thread.setDefaultUncaughtExceptionHandler(CrashShieldExceptionHandler(appCtx))
        }
        installed = true
    }

    private class CrashShieldExceptionHandler(
        private val appContext: Context
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            recordCrash(
                context = appContext,
                throwable = throwable,
                threadName = thread.name
            )
            val prev = previousHandler
            if (prev != null && prev !== this) {
                try {
                    prev.uncaughtException(thread, throwable)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun recordCrash(
        context: Context,
        throwable: Throwable,
        threadName: String = Thread.currentThread().name,
        nowMs: Long = System.currentTimeMillis()
    ) {
        try {
            val prefs = getPrefs(context)
            val prevCrashMs = prefs.getLong(KEY_LAST_TIMESTAMP_MS, 0L)
            val alreadySafeMode = prefs.getBoolean(KEY_SAFE_MODE_ACTIVE, false)
            val isRapidCrashLoop = prevCrashMs > 0L && (nowMs - prevCrashMs) in 0L..CRASH_LOOP_WINDOW_MS

            val summary = buildSummary(throwable, threadName)
            val stackTrace = formatStackTrace(throwable)

            prefs.edit()
                .putBoolean(KEY_HAS_UNSEEN_CRASH, true)
                .putBoolean(KEY_SAFE_MODE_ACTIVE, alreadySafeMode || isRapidCrashLoop)
                .putString(KEY_LAST_SUMMARY, summary)
                .putString(KEY_LAST_STACK, stackTrace)
                .putLong(KEY_PREV_TIMESTAMP_MS, prevCrashMs)
                .putLong(KEY_LAST_TIMESTAMP_MS, nowMs)
                .commit()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to persist crash diagnostic", t)
        }
    }

    fun recordNonFatal(
        context: Context,
        source: String,
        throwable: Throwable,
        nowMs: Long = System.currentTimeMillis()
    ) {
        try {
            val prefs = getPrefs(context)
            val summary = "$source: ${buildSummary(throwable, Thread.currentThread().name)}"
            prefs.edit()
                .putString(KEY_LAST_SUMMARY, summary)
                .putString(KEY_LAST_STACK, formatStackTrace(throwable))
                .putLong(KEY_LAST_TIMESTAMP_MS, nowMs)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun isSafeModeActive(context: Context): Boolean {
        return try {
            getPrefs(context).getBoolean(KEY_SAFE_MODE_ACTIVE, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun getCrashReport(context: Context): CrashReportSnapshot {
        return try {
            val prefs = getPrefs(context)
            val unseen = prefs.getBoolean(KEY_HAS_UNSEEN_CRASH, false)
            val safeMode = prefs.getBoolean(KEY_SAFE_MODE_ACTIVE, false)
            val summary = prefs.getString(KEY_LAST_SUMMARY, "").orEmpty()
            val stack = prefs.getString(KEY_LAST_STACK, "").orEmpty()
            val ts = prefs.getLong(KEY_LAST_TIMESTAMP_MS, 0L)
            CrashReportSnapshot(
                hasRecoveredCrash = (unseen || safeMode) && summary.isNotBlank(),
                isSafeModeActive = safeMode,
                summary = summary,
                stackTrace = stack,
                timestampMs = ts
            )
        } catch (_: Throwable) {
            CrashReportSnapshot()
        }
    }

    fun dismissCrashBanner(context: Context) {
        try {
            getPrefs(context).edit()
                .putBoolean(KEY_HAS_UNSEEN_CRASH, false)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun exitSafeMode(context: Context) {
        try {
            getPrefs(context).edit()
                .putBoolean(KEY_SAFE_MODE_ACTIVE, false)
                .putBoolean(KEY_HAS_UNSEEN_CRASH, false)
                .apply()
        } catch (_: Throwable) {
        }
    }

    fun clearAll(context: Context) {
        try {
            getPrefs(context).edit().clear().commit()
        } catch (_: Throwable) {
        }
    }

    inline fun <T> runSafely(tag: String, fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            Log.w(tag, "Shielded exception: ${t.message}", t)
            fallback
        }
    }

    private fun getPrefs(context: Context): SharedPreferences {
        val appCtx = context.applicationContext ?: context
        return appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun buildSummary(throwable: Throwable, threadName: String): String {
        val name = throwable::class.java.simpleName.ifBlank { "Throwable" }
        val msg = throwable.message?.trim().orEmpty()
        return if (msg.isNotBlank()) {
            "$name ($threadName): ${msg.take(180)}"
        } else {
            "$name on thread '$threadName'"
        }
    }

    private fun formatStackTrace(throwable: Throwable): String {
        return try {
            val sw = StringWriter()
            val pw = PrintWriter(sw)
            throwable.printStackTrace(pw)
            pw.flush()
            sw.toString().take(MAX_STACK_CHARS)
        } catch (_: Throwable) {
            throwable.toString().take(MAX_STACK_CHARS)
        }
    }
}

class GokuApplication : Application() {

    override fun onCreate() {
        CrashShield.install(this)
        super.onCreate()
    }
}
