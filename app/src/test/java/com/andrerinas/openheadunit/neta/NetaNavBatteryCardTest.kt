package com.andrerinas.openheadunit.neta

import com.andrerinas.openheadunit.aap.AapMessage
import com.andrerinas.openheadunit.aap.VideoFragmentAssembler
import com.andrerinas.openheadunit.aap.protocol.Channel
import com.andrerinas.openheadunit.aap.protocol.proto.NavigationStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetaNavBatteryCardTest {

    @Test
    fun parseSocText_extractsValidPercentAndRejectsOutOfRange() {
        assertEquals(84, NetaEvRangeCalculator.parseSocText("84%"))
        assertEquals(100, NetaEvRangeCalculator.parseSocText("แบตเตอรี่ 100 %"))
        assertEquals(0, NetaEvRangeCalculator.parseSocText("0%"))
        assertNull(NetaEvRangeCalculator.parseSocText("105%"))
        assertNull(NetaEvRangeCalculator.parseSocText(""))
        assertNull(NetaEvRangeCalculator.parseSocText(null))
    }

    @Test
    fun navBatteryCardPolicy_autoHidesOnTouchAndRouteChange() {
        val policy = NavBatteryCardPolicy()
        assertFalse(policy.isVisible(1_000L))

        // Navigation starts -> immediately visible
        policy.onNavigation(active = true, destination = "Central World", destinationCount = 1, nowMs = 1_000L)
        assertTrue(policy.isVisible(1_000L))

        // User taps map -> hides for 20 seconds
        policy.onTouch(2_000L)
        assertFalse(policy.isVisible(10_000L))
        assertEquals(12_000L, policy.msUntilReturn(10_000L))
        assertTrue(policy.isVisible(22_000L))

        // Route destination changes -> hides for 8 seconds
        policy.onNavigation(active = true, destination = "Siam Paragon", destinationCount = 1, nowMs = 30_000L)
        assertFalse(policy.isVisible(35_000L))
        assertEquals(3_000L, policy.msUntilReturn(35_000L))
        assertTrue(policy.isVisible(38_000L))

        // Navigation ends -> hidden
        policy.onNavigation(active = false, nowMs = 40_000L)
        assertFalse(policy.isVisible(50_000L))
    }

    @Test
    fun navBatteryCardText_buildsPendingNormalAndShortageModels() {
        // 1. Waiting for remaining distance
        val pending = NavBatteryCardText.build(
            socPercent = 80,
            reservePercent = 20,
            remainingKm = null
        )
        assertNotNull(pending)
        assertEquals("80%", pending!!.socLabel)
        assertEquals("วิ่งได้ ~174 กม.", pending.rangeLabel)
        assertEquals(NavBatteryCardText.WAITING_FOR_DISTANCE_THAI, pending.detailThai)
        assertTrue(pending.detailPending)
        assertNull(pending.arrivalPercent)

        // 2. Normal trip within usable range (80% -> ~58 km = 20% drop -> arrives at 60%)
        val normal = NavBatteryCardText.build(
            socPercent = 80,
            reservePercent = 20,
            remainingKm = 58.0
        )
        assertNotNull(normal)
        assertFalse(normal!!.detailPending)
        assertEquals(60, normal.arrivalPercent)
        assertFalse(normal.arrivalInReserve)
        assertNull(normal.batteryShortPercent)
        assertEquals("ใช้แบต 20% · ถึงแล้วเหลือ 60%", normal.detailThai)

        // 3. Trip exceeds total battery capacity (80% total = 174 + 50 = 224 km, trip = 260 km)
        val shortage = NavBatteryCardText.build(
            socPercent = 80,
            reservePercent = 20,
            remainingKm = 260.0
        )
        assertNotNull(shortage)
        assertNotNull(shortage!!.batteryShortPercent)
        assertTrue(shortage.batteryShortPercent!! > 0)
        assertTrue(shortage.detailThai.startsWith("ขาด ~"))
    }

    @Test
    fun shouldSkipAutoRefresh_respectsReverseAndTouchGrace() {
        // Active reverse gear always blocks
        assertTrue(
            NetaSocPrefs.shouldSkipAutoRefresh(
                isManual = true,
                hasWindowFocus = true,
                overlayBlocking = false,
                isUserTouchingScreen = false,
                nowElapsedMs = 20_000L,
                lastTouchUpElapsedMs = 0L,
                reversing = true,
                msSinceReverse = 0L
            )
        )

        // Auto refresh skips within 10s after reverse
        assertTrue(
            NetaSocPrefs.shouldSkipAutoRefresh(
                isManual = false,
                hasWindowFocus = true,
                overlayBlocking = false,
                isUserTouchingScreen = false,
                nowElapsedMs = 20_000L,
                lastTouchUpElapsedMs = 0L,
                reversing = false,
                msSinceReverse = 5_000L
            )
        )

        // Auto refresh skips within 2.5s after user touch
        assertTrue(
            NetaSocPrefs.shouldSkipAutoRefresh(
                isManual = false,
                hasWindowFocus = true,
                overlayBlocking = false,
                isUserTouchingScreen = false,
                nowElapsedMs = 10_000L,
                lastTouchUpElapsedMs = 8_500L,
                reversing = false,
                msSinceReverse = 20_000L
            )
        )

        // Auto refresh allowed once grace periods expire
        assertFalse(
            NetaSocPrefs.shouldSkipAutoRefresh(
                isManual = false,
                hasWindowFocus = true,
                overlayBlocking = false,
                isUserTouchingScreen = false,
                nowElapsedMs = 12_000L,
                lastTouchUpElapsedMs = 8_500L,
                reversing = false,
                msSinceReverse = 20_000L
            )
        )
    }

    @Test
    fun accessibilityServiceList_mergePreservesExistingServices() {
        val svcA = "com.neta.vclimate/com.neta.vclimate.CallPopupAccessibilityService"
        val svcB = "com.andrerinas.headunitrevived/com.andrerinas.openheadunit.neta.NetaSocAccessibilityService"

        val merged = NetaSocAccessibilityService.mergeEnabledServices(svcA, svcB)
        assertEquals("$svcA:$svcB", merged)

        // Idempotent when already enabled
        assertEquals("$svcA:$svcB", NetaSocAccessibilityService.mergeEnabledServices(merged, svcB))

        // Removing full form preserves other services (applicationId != namespace in DiAuto)
        assertEquals(svcA, NetaSocAccessibilityService.removeService(merged, svcB))

        // Removing short form when package matches class prefix also works
        val shortA = "com.neta.vclimate/.CallPopupAccessibilityService"
        assertEquals(svcB, NetaSocAccessibilityService.removeService("$shortA:$svcB", svcA))
    }

    @Test
    fun wireParserAndStickyMerge_preserveRemainingKmAcrossStatusAndStateTransitions() {
        // 1. Initial boot status: INACTIVE (status = 2)
        val inactiveProto = NavigationStatus.NavigationClusterStatus.newBuilder()
            .setStatus(NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.INACTIVE)
            .build()
            .toByteArray()
        val u0 = NetaAapNavWireParser.parseNavMessage(
            NetaAapNavWireParser.MSG_NAVIGATION_STATUS,
            inactiveProto
        )!!
        var state = NetaNavStateBus.merge(
            NetaNavStateBus.NavUpdate(false, null, null, null, null),
            u0
        )
        assertEquals(false, state.isActive)
        assertNull(state.remainingDistanceKm)

        // 2. User starts route while parked: 0x8007 (CURRENT_POSITION) arrives BEFORE 0x8003 (ACTIVE)!
        val posProto = NavigationStatus.NavigationCurrentPosition.newBuilder()
            .addDestinationDistances(
                NavigationStatus.NavigationDestinationDistance.newBuilder()
                    .setDistance(
                        NavigationStatus.NavigationDistance.newBuilder()
                            .setMeters(18_450)
                            .build()
                    )
                    .setTimeToArrivalSeconds(1_420L)
                    .build()
            )
            .build()
            .toByteArray()
        val uPos = NetaAapNavWireParser.parseNavMessage(
            NetaAapNavWireParser.MSG_CURRENT_POSITION,
            posProto
        )!!
        assertEquals(true, uPos.isActive)
        assertEquals(18.45, uPos.remainingDistanceKm!!, 0.001)
        state = NetaNavStateBus.merge(state, uPos)
        assertEquals(true, state.isActive)
        assertEquals(18.45, state.remainingDistanceKm!!, 0.001)

        // 3. 0x8003 ACTIVE arrives afterwards (with remainingDistanceKm = null) -> MUST NOT wipe 18.45 km!
        val activeProto = NavigationStatus.NavigationClusterStatus.newBuilder()
            .setStatus(NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.ACTIVE)
            .build()
            .toByteArray()
        val uActive = NetaAapNavWireParser.parseNavMessage(
            NetaAapNavWireParser.MSG_NAVIGATION_STATUS,
            activeProto
        )!!
        state = NetaNavStateBus.merge(state, uActive)
        assertEquals(true, state.isActive)
        assertEquals(18.45, state.remainingDistanceKm!!, 0.001)

        // 4. 0x8006 NAVIGATION_STATE arrives with Thai destination -> keeps 18.45 km!
        val navStateProto = NavigationStatus.NavigationState.newBuilder()
            .addDestinations(
                NavigationStatus.NavigationDestination.newBuilder()
                    .setAddress("เซ็นทรัลเวิลด์")
                    .build()
            )
            .build()
            .toByteArray()
        val uNavState = NetaAapNavWireParser.parseNavMessage(
            NetaAapNavWireParser.MSG_NAVIGATION_STATE,
            navStateProto
        )!!
        state = NetaNavStateBus.merge(state, uNavState)
        assertEquals("เซ็นทรัลเวิลด์", state.destinationAddress)
        assertEquals(1, state.destinationCount)
        assertEquals(18.45, state.remainingDistanceKm!!, 0.001)

        // 5. 0x8003 REROUTING -> ACTIVE mid-route -> still keeps 18.45 km until new position or STOP
        val rerouteProto = NavigationStatus.NavigationClusterStatus.newBuilder()
            .setStatus(NavigationStatus.NavigationClusterStatus.NavigationStatusEnum.REROUTING)
            .build()
            .toByteArray()
        state = NetaNavStateBus.merge(
            state,
            NetaAapNavWireParser.parseNavMessage(NetaAapNavWireParser.MSG_NAVIGATION_STATUS, rerouteProto)!!
        )
        state = NetaNavStateBus.merge(state, uActive)
        assertEquals(18.45, state.remainingDistanceKm!!, 0.001)

        // 6. 0x8002 STOP -> clears everything
        val uStop = NetaAapNavWireParser.parseNavMessage(
            NetaAapNavWireParser.MSG_CLUSTER_STOP,
            ByteArray(0)
        )!!
        state = NetaNavStateBus.merge(state, uStop)
        assertEquals(false, state.isActive)
        assertNull(state.remainingDistanceKm)
    }

    @Test
    fun wireDistanceParser_supportsDisplayValueWithUnknownUnitAndDecimalComma() {
        // display_value = "24.6", display_units omitted (0 = UNKNOWN_DISTANCE_UNIT), meters omitted
        val unitZeroBytes = NavigationStatus.NavigationDistance.newBuilder()
            .setDisplayValue("24.6")
            .build()
            .toByteArray()
        assertEquals(24.6, NetaAapNavWireParser.parseNavigationDistanceKm(unitZeroBytes)!!, 0.001)

        // display_value = "12,4" with KILOMETERS_P1
        val commaKmBytes = NavigationStatus.NavigationDistance.newBuilder()
            .setDisplayValue("12,4")
            .setDisplayUnits(NavigationStatus.NavigationDistance.DistanceUnits.KILOMETERS_P1)
            .build()
            .toByteArray()
        assertEquals(12.4, NetaAapNavWireParser.parseNavigationDistanceKm(commaKmBytes)!!, 0.001)

        // display_value = "850" with METERS
        val metersStrBytes = NavigationStatus.NavigationDistance.newBuilder()
            .setDisplayValue("850")
            .setDisplayUnits(NavigationStatus.NavigationDistance.DistanceUnits.METERS)
            .build()
            .toByteArray()
        assertEquals(0.85, NetaAapNavWireParser.parseNavigationDistanceKm(metersStrBytes)!!, 0.001)
    }

    @Test
    fun navAssembler_reassemblesMultiFragmentIdNavMessageAndPassesControlFrames() {
        val assembler = NetaAapNavAssembler()

        // Control frame (flags = 0x0F, e.g. ChannelOpenRequest) is NOT consumed
        val ctrlFrame = AapMessage(Channel.ID_NAV, 0x0F.toByte(), 7, 2, 4, byteArrayOf(0, 7, 8, 1))
        assertEquals(
            NetaAapNavAssembler.FrameOutcome.NotNavPayload,
            assembler.onFrame(ctrlFrame)
        )

        // Multi-fragment 0x8007 NavigationCurrentPosition where middle fragment starts with 0x00 0x05
        val proto = NavigationStatus.NavigationCurrentPosition.newBuilder()
            .addDestinationDistances(
                NavigationStatus.NavigationDestinationDistance.newBuilder()
                    .setDistance(NavigationStatus.NavigationDistance.newBuilder().setMeters(42_300))
                    .build()
            )
            .build()
            .toByteArray()
        val fullWire = ByteArray(2 + proto.size)
        fullWire[0] = ((NetaAapNavWireParser.MSG_CURRENT_POSITION ushr 8) and 0xFF).toByte()
        fullWire[1] = (NetaAapNavWireParser.MSG_CURRENT_POSITION and 0xFF).toByte()
        System.arraycopy(proto, 0, fullWire, 2, proto.size)

        val split1 = 3
        val split2 = 6
        val part1 = fullWire.copyOfRange(0, split1)
        val part2 = fullWire.copyOfRange(split1, split2)
        val part3 = fullWire.copyOfRange(split2, fullWire.size)

        val f1 = AapMessage(Channel.ID_NAV, VideoFragmentAssembler.FLAG_FIRST.toByte(), NetaAapNavWireParser.MSG_CURRENT_POSITION, 2, part1.size, part1)
        val f2 = AapMessage(Channel.ID_NAV, VideoFragmentAssembler.FLAG_MIDDLE.toByte(), 5, 2, part2.size, part2)
        val f3 = AapMessage(Channel.ID_NAV, VideoFragmentAssembler.FLAG_LAST.toByte(), 9, 2, part3.size, part3)

        assertEquals(NetaAapNavAssembler.FrameOutcome.ConsumedFragment, assembler.onFrame(f1))
        assertEquals(NetaAapNavAssembler.FrameOutcome.ConsumedFragment, assembler.onFrame(f2))
        val out3 = assembler.onFrame(f3) as NetaAapNavAssembler.FrameOutcome.Complete
        val parsed = NetaAapNavWireParser.parseNavMessage(
            out3.message.type,
            out3.message.data,
            out3.message.dataOffset,
            out3.message.size - out3.message.dataOffset
        )!!
        assertEquals(42.3, parsed.remainingDistanceKm!!, 0.001)
    }
}
