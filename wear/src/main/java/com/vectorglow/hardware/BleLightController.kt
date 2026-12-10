package com.vectorglow.hardware

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.vectorglow.data.model.ConnectionStatus
import com.vectorglow.data.model.DefaultProfiles
import com.vectorglow.data.model.LightState
import com.vectorglow.data.model.MoodScene
import com.vectorglow.domain.BrightnessRampMath
import com.vectorglow.domain.animation.ColorSpace
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Result of requesting OS-level BLE bonding with a Hue bulb.
 */
enum class BondRequestResult {
    ALREADY_BONDED,
    BONDING_STARTED,
    FAILED,
}

/**
 * Direct Wear OS BLE GATT [LightController] for 3x Philips Hue `LCA004` bulbs.
 *
 * Implements:
 * - Sequential per-MAC GATT write queue awaiting `onCharacteristicWrite`
 * - Coalesced throttling (120 ms) for smooth dimming and bezel scrubbing
 * - Strict `BOND_BONDED` gating (never auto-connects or writes to unbonded bulbs)
 * - Transparent auto-reconnect for bonded bulbs after Wear OS ~30s idle GATT disconnection
 */
class BleLightController(
    private val context: Context,
    initialIds: List<String> = DefaultProfiles.defaultLightIds,
    minWriteIntervalMs: Long = 120L,
    private val writeTimeoutMs: Long = 2_500L,
    private val connectTimeoutMs: Long = 6_000L,
) : LightController {

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _states = MutableStateFlow(
        initialIds.associateWith {
            LightState(isOn = false, brightness = 0.0f)
        },
    )
    override val states: StateFlow<Map<String, LightState>> = _states.asStateFlow()

    private val _connectionStates = MutableStateFlow(
        initialIds.associateWith { ConnectionStatus.DISCONNECTED },
    )
    override val connectionStates: StateFlow<Map<String, ConnectionStatus>> =
        _connectionStates.asStateFlow()

    private class DeviceSession(
        val connectMutex: Mutex = Mutex(),
        val gattOpMutex: Mutex = Mutex(),
        var gatt: BluetoothGatt? = null,
        var characteristics: Map<UUID, BluetoothGattCharacteristic> = emptyMap(),
        var connectDeferred: CompletableDeferred<Boolean>? = null,
        var writeDeferred: CompletableDeferred<Boolean>? = null,
    )

    private val sessions = ConcurrentHashMap<String, DeviceSession>()

    private val gattSender = object : GattPacketSender {
        override suspend fun writeCharacteristic(
            macAddress: String,
            characteristicUuid: UUID,
            payload: ByteArray,
        ): Boolean = sendPacket(macAddress, characteristicUuid, payload)
    }

    private val writeQueue = PerMacGattWriteQueue(
        sender = gattSender,
        minIntervalMs = minWriteIntervalMs,
        scope = scope,
    )

    override fun connectTargets(targetIds: List<String>) {
        if (!hasConnectPermission()) return
        val distinctMacs = targetIds
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
        for (mac in distinctMacs) {
            if (!isDeviceBonded(mac)) {
                _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
                continue
            }
            _states.update { cur ->
                if (mac in cur) cur else cur + (mac to LightState(isOn = false, brightness = 0.0f))
            }
            _connectionStates.update { cur ->
                if (mac in cur) cur else cur + (mac to ConnectionStatus.DISCONNECTED)
            }
            val session = sessions.computeIfAbsent(mac) { DeviceSession() }
            scope.launch {
                session.gattOpMutex.withLock {
                    ensureConnected(mac, session)
                }
            }
        }
    }

    override suspend fun setState(targetId: String, state: LightState) {
        val mac = targetId.trim().uppercase()
        if (!isDeviceBonded(mac)) {
            _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
            return
        }
        val clean = state.clamped()
        _states.update { it + (mac to clean) }
        val tlv = HueBleCodec.encodeCombinedTlv(clean)
        writeQueue.enqueueCoalesced(mac, HueBleCodec.CHAR_COMBINED_TLV_UUID, tlv)
    }

    override suspend fun setPower(targetId: String, on: Boolean) {
        val mac = targetId.trim().uppercase()
        if (!isDeviceBonded(mac)) {
            _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
            return
        }
        val prev = _states.value[mac] ?: LightState(isOn = on, brightness = if (on) 0.5f else 0f)
        _states.update { it + (mac to prev.copy(isOn = on)) }
        writeQueue.enqueueImmediate(
            mac,
            HueBleCodec.CHAR_POWER_UUID,
            HueBleCodec.encodePower(on),
        )
    }

    override suspend fun setBrightness(targetId: String, brightness: Float) {
        val clamped = brightness.coerceIn(0f, 1f)
        val shouldTurnOn = clamped >= BrightnessRampMath.POWER_ON_THRESHOLD
        val prev = _states.value[targetId] ?: LightState(isOn = shouldTurnOn, brightness = if (shouldTurnOn) clamped else 0f)
        val next = prev.copy(
            isOn = shouldTurnOn,
            brightness = if (shouldTurnOn) clamped else 0f,
        )
        setState(targetId, next)
    }

    override suspend fun setColorXy(targetId: String, cieX: Float, cieY: Float) {
        val prev = _states.value[targetId] ?: LightState(isOn = true, brightness = 0.6f)
        val next = prev.copy(
            isOn = true,
            cieX = cieX.coerceIn(0f, 1f),
            cieY = cieY.coerceIn(0f, 1f),
            mirek = null,
        )
        setState(targetId, next)
    }

    override suspend fun setColorTemp(targetId: String, mirek: Int) {
        val prev = _states.value[targetId] ?: LightState(isOn = true, brightness = 0.6f)
        val next = prev.copy(
            isOn = true,
            cieX = null,
            cieY = null,
            mirek = mirek.coerceIn(HueBleCodec.MIN_MIREK, HueBleCodec.MAX_MIREK),
        )
        setState(targetId, next)
    }

    override suspend fun applyScene(scene: MoodScene) {
        for (assignment in scene.assignments) {
            val mac = assignment.hueLightId.trim().uppercase()
            if (!isDeviceBonded(mac)) {
                _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
                continue
            }
            val xy = ColorSpace.hexToCieXy(assignment.hex)
            val targetState = LightState(
                isOn = assignment.isOn && assignment.brightness > 0.004f,
                brightness = assignment.brightness.coerceIn(0f, 1f),
                cieX = xy.x,
                cieY = xy.y,
            )
            _states.update { it + (mac to targetState) }
            val packet = HueBleCodec.encodeCombinedTlv(targetState, transitionMs = 300)
            writeQueue.enqueueImmediate(
                mac,
                HueBleCodec.CHAR_COMBINED_TLV_UUID,
                packet,
            )
        }
    }

    override suspend fun pulseIdentify(targetId: String) {
        val mac = targetId.trim().uppercase()
        if (!isDeviceBonded(mac)) {
            _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
            return
        }
        val previous = _states.value[mac] ?: LightState(isOn = false, brightness = 0.5f)
        writeQueue.enqueueImmediate(
            mac,
            HueBleCodec.CHAR_COMBINED_TLV_UUID,
            HueBleCodec.encodeCombinedTlv(previous.copy(isOn = true, brightness = 1.0f)),
        )
        delay(240L)
        writeQueue.enqueueImmediate(
            mac,
            HueBleCodec.CHAR_COMBINED_TLV_UUID,
            HueBleCodec.encodeCombinedTlv(previous.copy(isOn = true, brightness = 0.12f)),
        )
        delay(240L)
        writeQueue.enqueueImmediate(
            mac,
            HueBleCodec.CHAR_COMBINED_TLV_UUID,
            HueBleCodec.encodeCombinedTlv(previous),
        )
    }

    @SuppressLint("MissingPermission")
    override suspend fun disconnectAll() {
        for ((mac, session) in sessions) {
            session.connectDeferred?.complete(false)
            session.writeDeferred?.complete(false)
            session.gatt?.let { gatt ->
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            session.gatt = null
            session.characteristics = emptyMap()
            _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
        }
    }

    /**
     * Permanently tears down BLE sessions and coroutine queue when the controller is discarded.
     */
    @SuppressLint("MissingPermission")
    fun closeImmediately() {
        for ((mac, session) in sessions) {
            session.connectDeferred?.complete(false)
            session.writeDeferred?.complete(false)
            session.gatt?.let { gatt ->
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
            }
            session.gatt = null
            session.characteristics = emptyMap()
            _connectionStates.update { it + (mac to ConnectionStatus.DISCONNECTED) }
        }
        writeQueue.close()
        scope.cancel()
    }

    private suspend fun sendPacket(
        macAddress: String,
        characteristicUuid: UUID,
        payload: ByteArray,
    ): Boolean {
        if (!hasConnectPermission()) {
            _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
            return false
        }
        val session = sessions.computeIfAbsent(macAddress) { DeviceSession() }
        return session.gattOpMutex.withLock {
            if (!isDeviceBonded(macAddress)) {
                closeSessionGatt(macAddress, session)
                return@withLock false
            }
            val connected = ensureConnected(macAddress, session)
            if (!connected) return@withLock false

            // Fallback to individual characteristics (0002/0003/0005) if 0007 is missing or fails.
            val gatt = session.gatt ?: return@withLock false
            val char = session.characteristics[characteristicUuid]
            if (char != null) {
                val ok = writeCharacteristicBlocking(macAddress, session, gatt, char, payload)
                if (ok) return@withLock true
                if (characteristicUuid == HueBleCodec.CHAR_COMBINED_TLV_UUID) {
                    Log.w(TAG, "Combined TLV (0007) write failed for $macAddress; falling back to 0002/0003/0005")
                    val fallbackGatt = session.gatt ?: if (ensureConnected(macAddress, session)) session.gatt else null
                    if (fallbackGatt != null) {
                        return@withLock writeFallbackFromState(macAddress, session, fallbackGatt)
                    }
                }
                return@withLock false
            }

            if (characteristicUuid == HueBleCodec.CHAR_COMBINED_TLV_UUID) {
                Log.d(TAG, "Combined TLV (0007) absent on $macAddress; using 0002/0003/0005 fallback")
                return@withLock writeFallbackFromState(macAddress, session, gatt)
            }
            false
        }
    }

    private suspend fun writeFallbackFromState(
        macAddress: String,
        session: DeviceSession,
        gatt: BluetoothGatt,
    ): Boolean {
        val state = _states.value[macAddress] ?: return false
        var allOk = true
        val powerChar = session.characteristics[HueBleCodec.CHAR_POWER_UUID]
        if (powerChar != null) {
            val ok = writeCharacteristicBlocking(
                macAddress,
                session,
                gatt,
                powerChar,
                HueBleCodec.encodePower(state.isOn),
            )
            allOk = allOk && ok
        }
        if (state.isOn) {
            val brightChar = session.characteristics[HueBleCodec.CHAR_BRIGHTNESS_UUID]
            if (brightChar != null) {
                val ok = writeCharacteristicBlocking(
                    macAddress,
                    session,
                    gatt,
                    brightChar,
                    HueBleCodec.encodeBrightness(state.brightness),
                )
                allOk = allOk && ok
            }
            if (state.cieX != null && state.cieY != null) {
                session.characteristics[HueBleCodec.CHAR_COLOR_XY_UUID]?.let { xyChar ->
                    val ok = writeCharacteristicBlocking(
                        macAddress,
                        session,
                        gatt,
                        xyChar,
                        HueBleCodec.encodeColorXy(state.cieX, state.cieY),
                    )
                    allOk = allOk && ok
                }
            } else if (state.mirek != null) {
                session.characteristics[HueBleCodec.CHAR_COLOR_TEMP_UUID]?.let { tempChar ->
                    val ok = writeCharacteristicBlocking(
                        macAddress,
                        session,
                        gatt,
                        tempChar,
                        HueBleCodec.encodeColorTemp(state.mirek),
                    )
                    allOk = allOk && ok
                }
            }
        }
        return allOk
    }

    @SuppressLint("MissingPermission")
    private suspend fun ensureConnected(macAddress: String, session: DeviceSession): Boolean {
        return session.connectMutex.withLock {
            if (session.gatt != null && session.characteristics.isNotEmpty() &&
                _connectionStates.value[macAddress] == ConnectionStatus.CONNECTED
            ) {
                return@withLock true
            }

            val adapter = bluetoothAdapter ?: run {
                _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                return@withLock false
            }
            val device = runCatching { adapter.getRemoteDevice(macAddress) }.getOrNull() ?: run {
                _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                return@withLock false
            }
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                closeSessionGatt(macAddress, session)
                return@withLock false
            }

            val wasDisconnected = _connectionStates.value[macAddress] == ConnectionStatus.DISCONNECTED
            _connectionStates.update {
                it + (macAddress to if (wasDisconnected) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING)
            }

            session.gatt?.let { old ->
                runCatching { old.close() }
                session.gatt = null
            }

            val deferred = CompletableDeferred<Boolean>()
            session.connectDeferred = deferred

            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    Log.d(TAG, "onConnectionStateChange mac=$macAddress status=$status newState=$newState")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        if (!gatt.discoverServices()) {
                            Log.w(TAG, "discoverServices failed to start for $macAddress")
                            _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                            session.connectDeferred?.complete(false)
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                        session.characteristics = emptyMap()
                        runCatching { gatt.close() }
                        if (session.gatt === gatt) {
                            session.gatt = null
                        }
                        _connectionStates.update { it + (macAddress to ConnectionStatus.DISCONNECTED) }
                        session.writeDeferred?.complete(false)
                        session.connectDeferred?.complete(false)
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    Log.d(TAG, "onServicesDiscovered mac=$macAddress status=$status")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                        session.connectDeferred?.complete(false)
                        return
                    }
                    val service = gatt.getService(HueBleCodec.SERVICE_UUID)
                    if (service == null) {
                        Log.w(TAG, "Hue Light Control service missing on $macAddress")
                        _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                        session.connectDeferred?.complete(false)
                        return
                    }
                    val discovered = service.characteristics.associateBy { it.uuid }
                    Log.d(TAG, "Discovered ${discovered.keys.joinToString { it.toString().substring(4, 8) }} on $macAddress")
                    session.characteristics = discovered
                    _connectionStates.update { it + (macAddress to ConnectionStatus.CONNECTED) }
                    session.connectDeferred?.complete(true)
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int,
                ) {
                    Log.d(
                        TAG,
                        "onCharacteristicWrite mac=$macAddress uuid=${characteristic.uuid} status=$status",
                    )
                    session.writeDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            val gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) {
                _connectionStates.update { it + (macAddress to ConnectionStatus.ERROR) }
                deferred.complete(false)
                return@withLock false
            }
            session.gatt = gatt

            val ok = withTimeoutOrNull(connectTimeoutMs) { deferred.await() } ?: false
            if (!ok) {
                _connectionStates.update { it + (macAddress to ConnectionStatus.DISCONNECTED) }
            }
            ok
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun writeCharacteristicBlocking(
        macAddress: String,
        session: DeviceSession,
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        session.writeDeferred = deferred

        val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                payload,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = payload
            gatt.writeCharacteristic(characteristic)
        }

        if (!initiated) {
            Log.w(
                TAG,
                "writeCharacteristic initiate failed mac=$macAddress uuid=${characteristic.uuid}",
            )
            session.writeDeferred = null
            _connectionStates.update { it + (macAddress to ConnectionStatus.DISCONNECTED) }
            return false
        }

        val ok = withTimeoutOrNull(writeTimeoutMs) { deferred.await() } ?: run {
            Log.w(TAG, "writeCharacteristic timeout mac=$macAddress uuid=${characteristic.uuid}")
            false
        }
        session.writeDeferred = null
        return ok
    }

    @SuppressLint("MissingPermission")
    private fun closeSessionGatt(macAddress: String, session: DeviceSession) {
        session.connectDeferred?.complete(false)
        session.writeDeferred?.complete(false)
        session.gatt?.let { gatt ->
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
        session.gatt = null
        session.characteristics = emptyMap()
        _connectionStates.update { it + (macAddress to ConnectionStatus.DISCONNECTED) }
    }

    @SuppressLint("MissingPermission")
    private fun isDeviceBonded(macAddress: String): Boolean {
        if (!hasConnectPermission()) return false
        val adapter = bluetoothAdapter ?: return false
        val device = runCatching { adapter.getRemoteDevice(macAddress) }.getOrNull() ?: return false
        return device.bondState == BluetoothDevice.BOND_BONDED
    }

    private fun hasConnectPermission(): Boolean = hasConnectPermission(context)

    companion object {
        private const val TAG = "BleLight"
        private val scanLock = Any()
        @Volatile
        private var activeScanStopper: (() -> Unit)? = null

        @SuppressLint("MissingPermission")
        fun getBondedHueDevices(context: Context): List<Pair<String, String>> {
            if (!hasConnectPermission(context)) return emptyList()
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val bonded = manager?.adapter?.bondedDevices ?: return emptyList()
            return bonded.mapNotNull { device ->
                val addr = device.address ?: return@mapNotNull null
                val name = runCatching { device.name }.getOrNull().orEmpty()
                val matchesHue = name.contains("Hue", ignoreCase = true) ||
                    addr.uppercase() in DefaultProfiles.defaultLightIdSet
                if (matchesHue) {
                    addr.uppercase() to name.ifBlank { "Hue Bulb" }
                } else {
                    null
                }
            }.sortedBy { it.first }
        }

        fun hasConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT,
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH,
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun hasScanPermission(context: Context): Boolean {
            val scanPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Manifest.permission.BLUETOOTH_SCAN
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            return ContextCompat.checkSelfPermission(context, scanPerm) == PackageManager.PERMISSION_GRANTED
        }

        fun stopActiveScan() {
            val stopper = synchronized(scanLock) {
                val current = activeScanStopper
                activeScanStopper = null
                current
            }
            stopper?.invoke()
        }

        fun requiredRuntimePermissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                )
            } else {
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                )
            }

        /**
         * Explicit user-triggered scan & bonding helper for discovering `"Hue color lamp"` bulbs.
         * Never called automatically during startup or tests.
         */
        @SuppressLint("MissingPermission")
        fun startHueScanForBonding(
            context: Context,
            onDiscovered: (name: String, macAddress: String, bonded: Boolean, rssi: Int) -> Unit,
        ): (() -> Unit)? {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = manager?.adapter?.bluetoothLeScanner ?: return null

            if (!hasScanPermission(context)) {
                return null
            }

            stopActiveScan()

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val device = result.device ?: return
                    val name = device.name ?: result.scanRecord?.deviceName ?: "Hue Bulb"
                    val hasHueUuid = result.scanRecord?.serviceUuids?.any {
                        it.uuid == HueBleCodec.HUE_DISCOVERY_SERVICE_UUID ||
                            it.uuid == HueBleCodec.SERVICE_UUID
                    } == true
                    if (name.contains("Hue", ignoreCase = true) || hasHueUuid) {
                        val bonded = device.bondState == BluetoothDevice.BOND_BONDED
                        onDiscovered(name, device.address.uppercase(), bonded, result.rssi)
                    }
                }
            }

            val filters = listOf(
                ScanFilter.Builder()
                    .setServiceUuid(ParcelUuid(HueBleCodec.HUE_DISCOVERY_SERVICE_UUID))
                    .build(),
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            scanner.startScan(filters, settings, callback)
            val stopper: () -> Unit = {
                runCatching { scanner.stopScan(callback) }
                synchronized(scanLock) {
                    activeScanStopper = null
                }
            }
            synchronized(scanLock) {
                activeScanStopper = stopper
            }
            return stopper
        }

        @SuppressLint("MissingPermission")
        fun requestBond(context: Context, macAddress: String): BondRequestResult {
            // Stop any active BLE scan before initiating SMP bonding to avoid HCI contention.
            stopActiveScan()

            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: return BondRequestResult.FAILED
            if (!hasConnectPermission(context)) {
                return BondRequestResult.FAILED
            }
            if (hasScanPermission(context)) {
                runCatching {
                    if (adapter.isDiscovering) {
                        adapter.cancelDiscovery()
                    }
                }
            }
            val device = runCatching { adapter.getRemoteDevice(macAddress) }.getOrNull()
                ?: return BondRequestResult.FAILED

            return when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> BondRequestResult.ALREADY_BONDED
                BluetoothDevice.BOND_BONDING -> BondRequestResult.BONDING_STARTED
                else -> if (device.createBond()) {
                    BondRequestResult.BONDING_STARTED
                } else {
                    BondRequestResult.FAILED
                }
            }
        }
    }
}
