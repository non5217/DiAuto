package com.andrerinas.openheadunit.neta

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Monitors Neta V reverse gear (`ITsSpeechFunction.isBackCar`) on a dedicated background thread.
 *
 * All Binder `transact()` calls run off the UI thread so a slow or wedged `com.ts.MainUI` service
 * can never block rendering or trigger an ANR.
 */
object NetaBackCarMonitor {
    const val PKG_MAIN_UI = "com.ts.MainUI"
    private const val ACTION_TS_FUNCTION_SERVICE = "com.ts.tsspeechlib.function.TsFunctionService"
    private const val DESCRIPTOR_TS_FUNCTION = "com.ts.tsspeechlib.function.ITsSpeechFunction"
    private const val TRANSACTION_IS_BACK_CAR = 35
    private const val POLL_IDLE_MS = 500L
    private const val POLL_FAST_MS = 180L

    @Volatile
    private var binderRef: IBinder? = null

    @Volatile
    private var latestReversing: Boolean? = null

    @Volatile
    private var lastReverseElapsedMs: Long = 0L

    @Volatile
    private var fastPollRequested: Boolean = false

    private var bound = false
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null
    private var lastLoggedRaw: Int = Int.MIN_VALUE

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binderRef = service
            scheduleNextPoll(0L)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binderRef = null
            latestReversing = null
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            val binder = binderRef
            if (binder != null && binder.isBinderAlive) {
                val raw = queryIsBackCar(binder)
                if (raw != null) {
                    if (raw != lastLoggedRaw) {
                        AppLog.d("NetaBackCar: isBackCar=$raw")
                        lastLoggedRaw = raw
                    }
                    val reversing = raw != 0
                    if (reversing) {
                        lastReverseElapsedMs = SystemClock.elapsedRealtime()
                    }
                    latestReversing = reversing
                }
            }
            val delay = if (fastPollRequested) POLL_FAST_MS else POLL_IDLE_MS
            scheduleNextPoll(delay)
        }
    }

    fun isNetaHeadUnit(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(PKG_MAIN_UI, 0) }.isSuccess

    @Synchronized
    fun start(context: Context) {
        if (!isNetaHeadUnit(context)) return
        if (pollThread == null) {
            val thread = HandlerThread("NetaBackCarPoll").apply { start() }
            pollThread = thread
            pollHandler = Handler(thread.looper)
        }
        if (!bound) {
            val appCtx = context.applicationContext
            val intent = Intent(ACTION_TS_FUNCTION_SERVICE).setPackage(PKG_MAIN_UI)
            bound = runCatching {
                appCtx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        }
        scheduleNextPoll(0L)
    }

    fun setFastPoll(fast: Boolean) {
        fastPollRequested = fast
        if (fast) {
            scheduleNextPoll(0L)
        }
    }

    fun isReversing(): Boolean? = latestReversing

    fun msSinceReverse(): Long? {
        val last = lastReverseElapsedMs
        if (last <= 0L) return null
        return (SystemClock.elapsedRealtime() - last).coerceAtLeast(0L)
    }

    @Synchronized
    private fun scheduleNextPoll(delayMs: Long) {
        val handler = pollHandler ?: return
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, delayMs)
    }

    private fun queryIsBackCar(binder: IBinder): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_TS_FUNCTION)
            if (!binder.transact(TRANSACTION_IS_BACK_CAR, data, reply, 0)) {
                null
            } else {
                reply.readException()
                reply.readInt()
            }
        } catch (_: Throwable) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
