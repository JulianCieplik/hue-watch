package com.vectorglow.hardware

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class GattWriteCommand(
    val characteristicUuid: UUID,
    val payload: ByteArray,
)

/**
 * Platform transport seam used by [PerMacGattWriteQueue] so sequential per-MAC ordering and
 * coalescing throttling are unit-tested without Android framework stubs.
 */
interface GattPacketSender {
    suspend fun writeCharacteristic(
        macAddress: String,
        characteristicUuid: UUID,
        payload: ByteArray,
    ): Boolean
}

/**
 * Sequential per-MAC GATT write queue with coalescing and throttling (`minIntervalMs` 100–150 ms)
 * per SPEC.md Section 4.2.
 *
 * - A single worker per MAC strictly serializes all immediate and coalesced writes for that MAC,
 *   awaiting `onCharacteristicWrite` completion before dispatching the next packet.
 * - Different MAC addresses run independently in parallel.
 * - Coalesced updates collapse bursts of live dimming / bezel scrubbing to the latest pending
 *   packet per MAC at `<= 1 write / minIntervalMs`.
 */
class PerMacGattWriteQueue(
    private val sender: GattPacketSender,
    private val minIntervalMs: Long = 120L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private class MacActor {
        val stateLock = Mutex()
        var lastDispatchMs: Long = Long.MIN_VALUE
        var pendingCoalesced: GattWriteCommand? = null
        val immediateQueue = ArrayDeque<Pair<GattWriteCommand, CompletableDeferred<Boolean>>>()
        var workerJob: Job? = null
    }

    private val actors = ConcurrentHashMap<String, MacActor>()

    /**
     * Enqueues a guaranteed ordered write on [macAddress] and suspends until this packet finishes
     * writing to the transport.
     */
    suspend fun enqueueImmediate(
        macAddress: String,
        characteristicUuid: UUID,
        payload: ByteArray,
    ): Boolean {
        val actor = actors.computeIfAbsent(macAddress) { MacActor() }
        val result = CompletableDeferred<Boolean>()
        val command = GattWriteCommand(characteristicUuid, payload.copyOf())

        actor.stateLock.withLock {
            // Supersede any pending stale coalesced state so immediate power/scene commands
            // (such as a pulsing blackout dip) are never overwritten by an older dim packet.
            actor.pendingCoalesced = null
            actor.immediateQueue.addLast(command to result)
            ensureWorkerLocked(macAddress, actor)
        }
        return result.await()
    }

    /**
     * Enqueues a live state write on [macAddress], coalescing any burst of updates down to the
     * latest command and throttling dispatches to at least [minIntervalMs] apart.
     */
    suspend fun enqueueCoalesced(
        macAddress: String,
        characteristicUuid: UUID,
        payload: ByteArray,
    ) {
        val actor = actors.computeIfAbsent(macAddress) { MacActor() }
        val command = GattWriteCommand(characteristicUuid, payload.copyOf())

        actor.stateLock.withLock {
            actor.pendingCoalesced = command
            ensureWorkerLocked(macAddress, actor)
        }
    }

    private fun ensureWorkerLocked(macAddress: String, actor: MacActor) {
        if (actor.workerJob?.isActive != true) {
            actor.workerJob = scope.launch {
                runWorker(macAddress, actor)
            }
        }
    }

    private suspend fun runWorker(macAddress: String, actor: MacActor) {
        while (true) {
            var immediate: Pair<GattWriteCommand, CompletableDeferred<Boolean>>? = null
            var coalesced: GattWriteCommand? = null
            var waitNeededMs = 0L

            var stopWorker = false
            actor.stateLock.withLock {
                if (actor.immediateQueue.isNotEmpty()) {
                    immediate = actor.immediateQueue.removeFirst()
                } else {
                    val pending = actor.pendingCoalesced
                    if (pending == null) {
                        actor.workerJob = null
                        stopWorker = true
                    } else {
                        val last = actor.lastDispatchMs
                        val wait = if (last == Long.MIN_VALUE) {
                            0L
                        } else {
                            (minIntervalMs - (nowMs() - last)).coerceAtLeast(0L)
                        }
                        if (wait > 0L) {
                            waitNeededMs = wait
                        } else {
                            coalesced = pending
                            actor.pendingCoalesced = null
                        }
                    }
                }
            }
            if (stopWorker) return

            if (immediate != null) {
                val (cmd, deferred) = immediate
                val ok = runCatching {
                    sender.writeCharacteristic(macAddress, cmd.characteristicUuid, cmd.payload)
                }.getOrDefault(false)
                actor.stateLock.withLock {
                    actor.lastDispatchMs = nowMs()
                }
                deferred.complete(ok)
                continue
            }

            if (waitNeededMs > 0L) {
                delay(waitNeededMs)
                continue
            }

            val cmd = coalesced ?: continue
            runCatching {
                sender.writeCharacteristic(macAddress, cmd.characteristicUuid, cmd.payload)
            }
            actor.stateLock.withLock {
                actor.lastDispatchMs = nowMs()
            }
        }
    }

    fun close() {
        scope.cancel()
        actors.clear()
    }
}
