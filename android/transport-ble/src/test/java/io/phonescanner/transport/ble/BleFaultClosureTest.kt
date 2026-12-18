package io.phonescanner.transport.ble

import android.bluetooth.BluetoothGatt
import io.phonescanner.core.model.BleFaultCode
import io.phonescanner.core.model.BleFaultIncident
import io.phonescanner.core.model.FaultConfirmationLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleFaultClosureTest {

    @Test
    fun classifyAndroidDisconnectDistinguishesMicFailureFromOrdinaryDisconnects() {
        val mic = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", 0x3D)
        assertEquals(BleFaultCode.MIC_FAILURE, mic.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, mic.confirmationLevel)
        assertEquals(0x3D, mic.hciStatus)

        val auth = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION)
        assertEquals(BleFaultCode.AUTHENTICATION_FAILURE, auth.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, auth.confirmationLevel)

        val enc = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION)
        assertEquals(BleFaultCode.ENCRYPTION_FAILURE, enc.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, enc.confirmationLevel)

        val timeout = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", 0x08)
        assertEquals(BleFaultCode.CONNECTION_TIMEOUT, timeout.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, timeout.confirmationLevel)
        assertEquals(0x08, timeout.hciStatus)

        val remote = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", 0x13)
        assertEquals(BleFaultCode.REMOTE_DISCONNECT, remote.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, remote.confirmationLevel)

        val gatt133 = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", 133)
        assertEquals(BleFaultCode.GATT_ERROR, gatt133.faultCode)
        assertEquals(FaultConfirmationLevel.OBSERVED, gatt133.confirmationLevel)
        assertNull(gatt133.hciStatus)

        // Plain/unknown disconnect must NEVER be fabricated as MIC_FAILURE
        val unknown = SbpGattServer.classifyAndroidDisconnectFault("dev-1", "sess-1", 0)
        assertEquals(BleFaultCode.UNKNOWN_DISCONNECT, unknown.faultCode)
        assertEquals(FaultConfirmationLevel.OBSERVED, unknown.confirmationLevel)
        assertNull(unknown.hciStatus)
    }

    @Test
    fun formatUserFaultBannerIsSourceAwareAndLocalized() {
        val androidMic = BleFaultIncident(
            incidentId = "inc-android-mic",
            deviceId = "dev-1",
            sessionId = "s-1",
            faultCode = BleFaultCode.MIC_FAILURE,
            faultSource = "ANDROID_PHONE",
            occurredAt = 1000L,
            platformStatus = "GATT_STATUS_61",
            hciStatus = 0x3D,
            diagnosticDetails = "HCI 0x3D",
            confirmationLevel = FaultConfirmationLevel.CONFIRMED
        )
        val zhPhone = SbpGattServer.formatUserFaultBanner(androidMic, "FAULT_DEGRADED", true, isEnglish = false)!!
        assertTrue(zhPhone.contains("MIC Failure"))
        assertTrue(zhPhone.contains("本机蓝牙栈"))
        assertFalse("Must not hardcode 电脑报告 when Android is the source", zhPhone.contains("电脑端"))

        val winMic = androidMic.copy(faultSource = "WINDOWS_DESKTOP")
        val zhWin = SbpGattServer.formatUserFaultBanner(winMic, "FAULT_DEGRADED", true, isEnglish = false)!!
        assertTrue(zhWin.contains("MIC Failure"))
        assertTrue(zhWin.contains("电脑端"))

        val unknown = androidMic.copy(
            faultCode = BleFaultCode.UNKNOWN_DISCONNECT,
            confirmationLevel = FaultConfirmationLevel.OBSERVED,
            hciStatus = null
        )
        val zhUnknown = SbpGattServer.formatUserFaultBanner(unknown, "FAULT_DEGRADED", true, isEnglish = false)!!
        assertTrue(zhUnknown.contains("BLE 连接已中断，具体原因待确认"))
        assertFalse("Must not claim MIC Failure on ordinary disconnect", zhUnknown.contains("MIC Failure"))

        val recoveredZh = SbpGattServer.formatUserFaultBanner(null, "RECOVERED", false, isEnglish = false)!!
        assertEquals("BLE 安全连接已恢复，正在处理待发送数据。", recoveredZh)

        val userDisc = androidMic.copy(faultCode = BleFaultCode.USER_DISCONNECT)
        assertNull(SbpGattServer.formatUserFaultBanner(userDisc, "DISCONNECTED", false, isEnglish = false))
    }

    @Test
    fun statusProtocolRoundTripsFaultIncidentAndFaultAckId() {
        val inc = BleFaultIncident(
            incidentId = "inc-sync-42",
            deviceId = "dev-1",
            sessionId = "s-2",
            faultCode = BleFaultCode.AUTHORIZATION_DENIED,
            faultSource = "ANDROID_PHONE",
            occurredAt = 1734250000000L,
            platformStatus = "ALLOWLIST_DENIED",
            hciStatus = null,
            diagnosticDetails = "Device not in user allowlist",
            confirmationLevel = FaultConfirmationLevel.CONFIRMED,
            syncedToPeer = false
        )
        val payload = SbpProtocol.buildStatus(
            deviceId = "dev-1",
            handshakeComplete = true,
            pendingQueueSize = 3,
            faultIncident = inc,
            faultAckIncidentId = "inc-peer-99"
        )
        val json = org.json.JSONObject(String(payload, Charsets.UTF_8))
        val parsedInc = SbpProtocol.parseStatusFaultIncident(json)
        val parsedAck = SbpProtocol.parseStatusFaultAckId(json)

        assertNotNull(parsedInc)
        assertEquals("inc-sync-42", parsedInc!!.incidentId)
        assertEquals(BleFaultCode.AUTHORIZATION_DENIED, parsedInc.faultCode)
        assertEquals(FaultConfirmationLevel.CONFIRMED, parsedInc.confirmationLevel)
        assertEquals("inc-peer-99", parsedAck)
    }

    @Test
    fun validatePeerMicFailureRequiresHci3dEvidenceAndRecoveredBannerShowsLastCause() {
        val unverifiedMic = BleFaultIncident(
            incidentId = "inc-fake-mic",
            deviceId = "dev-1",
            sessionId = "s-3",
            faultCode = BleFaultCode.MIC_FAILURE,
            faultSource = "WINDOWS_DESKTOP",
            hciStatus = null,
            confirmationLevel = FaultConfirmationLevel.CONFIRMED
        )
        val downgraded = SbpGattServer.validatePeerFaultIncident(unverifiedMic)
        assertEquals(FaultConfirmationLevel.INFERRED, downgraded.confirmationLevel)

        val verifiedMic = unverifiedMic.copy(hciStatus = 0x3D)
        val kept = SbpGattServer.validatePeerFaultIncident(verifiedMic)
        assertEquals(FaultConfirmationLevel.CONFIRMED, kept.confirmationLevel)

        val recBanner = SbpGattServer.formatUserFaultBanner(
            incident = null,
            linkState = "RECOVERED",
            degradedQueueOnly = false,
            isEnglish = false,
            lastFault = verifiedMic
        )!!
        assertTrue(recBanner.contains("BLE 安全连接已恢复"))
        assertTrue(recBanner.contains("MIC_FAILURE"))
        assertTrue(recBanner.contains("WINDOWS_DESKTOP"))
    }

    @Test
    fun taskA1LegacyNullTargetPeerAndForeignPeerAreBothFrozen() {
        assertTrue(SbpGattServer.isOutboxItemFrozenForPeer(null, "AA:BB:CC:DD:EE:01"))
        assertTrue(SbpGattServer.isOutboxItemFrozenForPeer("", "AA:BB:CC:DD:EE:01"))
        assertTrue(SbpGattServer.isOutboxItemFrozenForPeer("AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:01"))
        assertFalse(SbpGattServer.isOutboxItemFrozenForPeer("aa:bb:cc:dd:ee:01", "AA:BB:CC:DD:EE:01"))
    }

    @Test
    fun taskA2FaultSyncCoordinatorHandlesSendFailureLostAckDuplicateAckOver100AndPeerIsolation() {
        val store = object : BleFaultStore {
            val map = linkedMapOf<String, BleFaultIncident>()
            override fun saveIncident(incident: BleFaultIncident): Result<Unit> {
                map[incident.incidentId] = incident
                return Result.success(Unit)
            }
            override fun getUnsyncedIncidents(limit: Int): List<BleFaultIncident> =
                map.values.filter { !it.syncedToPeer }.sortedBy { it.occurredAt }.take(limit)
            override fun getUnsyncedIncidentsForPeer(peerAddress: String, limit: Int): List<BleFaultIncident> =
                map.values.filter { !it.syncedToPeer && it.peerAddress.equals(peerAddress, true) }
                    .sortedBy { it.occurredAt }.take(limit)
            override fun getRecentIncidents(limit: Int): List<BleFaultIncident> =
                map.values.sortedByDescending { it.occurredAt }.take(limit)
            override fun getIncidentById(incidentId: String): BleFaultIncident? = map[incidentId]
            override fun markSynced(incidentId: String) {
                map[incidentId]?.let { map[incidentId] = it.copy(syncedToPeer = true) }
            }
            override fun markSyncedForPeer(incidentId: String, peerAddress: String): Boolean {
                val cur = map[incidentId] ?: return false
                if (!cur.peerAddress.equals(peerAddress, true) || cur.syncedToPeer) return false
                map[incidentId] = cur.copy(syncedToPeer = true)
                return true
            }
            override fun isDegradedQueueOnly(): Boolean = false
            override fun getActiveFaultId(): String? = null
            override fun getTargetPeerAddress(): String? = null
            override fun setDegradedQueueOnly(degraded: Boolean, activeFaultId: String?, targetPeerAddress: String?) {}
        }

        val peerA = "AA:BB:CC:DD:EE:01"
        val peerB = "AA:BB:CC:DD:EE:02"
        store.saveIncident(
            BleFaultIncident(
                incidentId = "inc-fail-first",
                deviceId = "dev-1",
                sessionId = "s-1",
                faultCode = BleFaultCode.UNKNOWN_DISCONNECT,
                faultSource = "ANDROID_PHONE",
                occurredAt = 100L,
                peerAddress = peerA
            )
        )

        val coord = FaultSyncCoordinator(batchSize = 20, maxRetriesPerSession = 3)
        // 1) Initial send failure MUST still request retry scheduling
        var sentCount = 0
        val retryAfterFail = coord.dispatchBatch(store, peerA) { sentCount++; false }
        assertTrue("Initial send failure must arm retry timer", retryAfterFail)
        assertEquals(1, sentCount)

        // 2) Lost ACK retries bounded to 3 attempts total per session
        val retry2 = coord.onRetryTimeout(store, peerA) { sentCount++; true }
        assertTrue(retry2)
        assertEquals(2, sentCount)
        coord.onRetryTimeout(store, peerA) { sentCount++; true }
        assertEquals(3, sentCount)
        // 4th attempt in same session is skipped (stays unsynced for next reconnect)
        coord.onRetryTimeout(store, peerA) { sentCount++; true }
        assertEquals(3, sentCount)
        assertFalse(store.getIncidentById("inc-fail-first")!!.syncedToPeer)

        // 3) Peer B cannot ACK Peer A's fault; Peer A can ACK, and duplicate ACK is idempotent
        assertFalse(coord.onAckReceived(store, "inc-fail-first", peerB))
        assertTrue(coord.onAckReceived(store, "inc-fail-first", peerA))
        assertFalse("Duplicate ACK must return false without error", coord.onAckReceived(store, "inc-fail-first", peerA))

        // 4) >100 incidents (125) drain in batches of 20 across pages
        coord.resetSession()
        for (i in 0 until 125) {
            store.saveIncident(
                BleFaultIncident(
                    incidentId = "pg-$i",
                    deviceId = "dev-1",
                    sessionId = "s-pg",
                    faultCode = BleFaultCode.CONNECTION_TIMEOUT,
                    faultSource = "ANDROID_PHONE",
                    occurredAt = 1000L + i,
                    peerAddress = peerA
                )
            )
        }
        var pages = 0
        var totalAcked = 0
        while (store.getUnsyncedIncidentsForPeer(peerA, 20).isNotEmpty()) {
            val sentIds = mutableListOf<String>()
            coord.dispatchBatch(store, peerA) { inc -> sentIds.add(inc.incidentId); true }
            assertTrue(sentIds.size <= 20)
            pages++
            for (id in sentIds) {
                assertTrue(coord.onAckReceived(store, id, peerA))
                totalAcked++
            }
            assertTrue(coord.isBatchDrained())
        }
        assertEquals(125, totalAcked)
        assertEquals(7, pages) // 6*20 + 5 = 125
    }
}
