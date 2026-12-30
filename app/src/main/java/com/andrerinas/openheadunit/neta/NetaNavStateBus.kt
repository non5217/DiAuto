package com.andrerinas.openheadunit.neta

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Live Android Auto navigation state bus delivering AAP `ID_NAV` updates from `AapNavigation`
 * directly to `AapProjectionActivity`'s floating battery card without broadcast delay.
 *
 * Maintains a sticky merged `latest` state so partial messages (such as `0x8003 ACTIVE` or
 * `0x8006 NAVIGATION_STATE` arriving after `0x8007 CURRENT_POSITION`) or Activity pause/resume
 * cycles during silent SOC reads never wipe out `remainingDistanceKm` while a route is active.
 */
object NetaNavStateBus {

    data class NavUpdate(
        val isActive: Boolean?,
        val destinationAddress: String?,
        val destinationCount: Int?,
        val remainingDistanceKm: Double?,
        val etaSeconds: Long?
    )

    private val EMPTY = NavUpdate(
        isActive = false,
        destinationAddress = null,
        destinationCount = null,
        remainingDistanceKm = null,
        etaSeconds = null
    )

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val listeners = CopyOnWriteArraySet<(NavUpdate) -> Unit>()
    private val stateLock = Any()

    @Volatile
    var latest: NavUpdate = EMPTY
        private set

    fun publish(update: NavUpdate) {
        val merged = synchronized(stateLock) {
            val next = merge(latest, update)
            latest = next
            next
        }
        mainHandler.post {
            for (listener in listeners) {
                listener(merged)
            }
        }
    }

    fun clear() {
        val reset = synchronized(stateLock) {
            latest = EMPTY
            EMPTY
        }
        mainHandler.post {
            for (listener in listeners) {
                listener(reset)
            }
        }
    }

    internal fun merge(prev: NavUpdate, incoming: NavUpdate): NavUpdate {
        if (incoming.isActive == false) {
            return EMPTY
        }
        val nextDist = incoming.remainingDistanceKm?.takeIf { it > 0.0 } ?: prev.remainingDistanceKm
        val nextEta = incoming.etaSeconds?.takeIf { it > 0L } ?: prev.etaSeconds
        val nextAddr = incoming.destinationAddress?.takeIf { it.isNotBlank() } ?: prev.destinationAddress
        val nextCount = incoming.destinationCount?.takeIf { it > 0 } ?: prev.destinationCount
        val nextActive = when {
            incoming.isActive == true -> true
            nextDist != null -> true
            else -> prev.isActive
        }
        return NavUpdate(
            isActive = nextActive,
            destinationAddress = nextAddr,
            destinationCount = nextCount,
            remainingDistanceKm = nextDist,
            etaSeconds = nextEta
        )
    }

    fun addListener(listener: (NavUpdate) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (NavUpdate) -> Unit) {
        listeners.remove(listener)
    }
}
