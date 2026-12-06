package dev.relay.bluetooth

import android.os.SystemClock
import dev.relay.transport.BleFrames
import dev.relay.transport.Transport
import dev.relay.transport.Transport.SendResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Owned by one GATT session on the main thread. */
internal class GattTextLink(private val write: suspend (ByteArray) -> Unit) : Transport {
    private val outgoing = Channel<ByteArray>(4)
    private val incoming = Channel<ByteArray>(4)
    private val reassembler = BleFrames.Reassembler()
    private val writerFinished = CompletableDeferred<Unit>()
    private var ending = false
    private var closed = false
    var mtu = BleFrames.DEFAULT_MTU

    override fun send(frame: ByteArray): SendResult {
        if (frame.size !in 1..Transport.MAX_FRAME_BYTES) return SendResult.INVALID_SIZE
        if (closed || ending) return SendResult.CLOSED
        return if (outgoing.trySend(frame.copyOf()).isSuccess) {
            SendResult.ACCEPTED
        } else {
            SendResult.QUEUE_FULL
        }
    }

    override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

    fun onFragment(packet: ByteArray): Boolean {
        if (closed) return false
        return when (val result = reassembler.accept(
            packet, BleFrames.attributeLimit(mtu), SystemClock.elapsedRealtime(),
        )) {
            BleFrames.Result.Invalid -> false
            BleFrames.Result.Pending -> true
            BleFrames.Result.EndOfSession -> {
                close()
                true
            }
            is BleFrames.Result.Complete -> incoming.trySend(result.frame).isSuccess
        }
    }

    suspend fun exchange(runSession: suspend () -> Unit): Unit = coroutineScope {
        val writer = launch {
            try {
                for (frame in outgoing) {
                    for (packet in BleFrames.fragment(frame, BleFrames.attributeLimit(mtu))) write(packet)
                }
                if (ending && !closed) write(BleFrames.endSession())
            } finally {
                writerFinished.complete(Unit)
            }
        }
        try {
            runSession()
        } finally {
            writer.cancel()
        }
    }

    suspend fun endSession() {
        ending = true
        outgoing.close()
        withTimeoutOrNull(2_000) { writerFinished.await() }
    }

    override fun close() {
        closed = true
        outgoing.cancel()
        incoming.close()
        reassembler.reset()
    }
}

internal class BleFailure(message: String) : Exception(message)
