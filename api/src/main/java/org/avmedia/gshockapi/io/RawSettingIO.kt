package org.avmedia.gshockapi.io

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.ble.GetSetMode
import org.avmedia.gshockapi.casio.WriteResult
import org.avmedia.gshockapi.utils.Utils
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/** "42 05 3D …" */
internal fun IntArray.toHex(): String = joinToString(" ") { "%02X".format(it) }

/**
 * Generic read / write for settings packets whose first byte is the command code
 * (DW-H5600: 0x24, 0x39, 0x42, 0x45, 0x4F, 0x50, 0x51, and raw 0x13 restores).
 *
 * Read:  1-byte request [code] on the read-request characteristic (GetSetMode.GET, 26eb002c);
 *        the watch answers with a notification on 26eb002d, or `FF 81 <code>` when busy.
 * Write: the full packet on the all-features characteristic (GetSetMode.SET, 26eb002d).
 *
 * Reads are robust against what the watch actually does:
 *  - concurrent readers of the same code share one request (a second caller used to cancel the first);
 *  - a GET sent right after a SET is sometimes ignored, so each try is short and retried, and an
 *    unanswered request is discarded (later readers would otherwise join it forever);
 *  - a rejection fails the try at once instead of waiting for the timeout.
 * [modify] serializes read-modify-write per code, so two quick changes cannot undo each other.
 */
object RawSettingIO {
    private const val TRIES = 3

    // Seams for unit tests (a fake watch); production values below.
    internal var tryTimeoutMs = 3_000L
    internal var retryBaseDelayMs = 400L
    internal var sendRequest: (Int) -> Unit = { code -> IO.writeCmd(GetSetMode.GET, byteArrayOf(code.toByte())) }
    internal var sendPacket: (IntArray) -> Unit = { packet -> IO.writeCmd(GetSetMode.SET, Utils.byteArrayOfIntArray(packet)) }
    internal var sendRequestBytes: (ByteArray) -> Unit = { bytes -> IO.writeCmd(GetSetMode.GET, bytes) }
    internal var sendResult: suspend (ByteArray) -> WriteResult = { bytes -> IO.writeResult(GetSetMode.SET, bytes) }

    /** The watch answers a settings read within 10 s. */
    const val READ_TIMEOUT_MS = 10_000L

    // The BLE write callback can precede the watch applying the setting; allow it to settle before read-back.
    internal var settleMs = 1_000L

    /** The result of [read]: the [frame] (code first), or the plain-words [failure]. */
    class Reply(val frame: ByteArray?, val failure: String?)

    private val pending = mutableMapOf<Int, CompletableDeferred<IntArray>>()

    /** Filters of [read] requests (multi-byte requests such as `54 00 01 40 00`), by code; guarded by [pending]. */
    private val accepts = mutableMapOf<Int, (IntArray) -> Boolean>()
    private val locks = ConcurrentHashMap<Int, Mutex>()

    private class Rejected(code: Int) : IllegalStateException("watch rejected 0x%02X (busy?)".format(code))

    /** Debug probing: raw read request ([read]) or raw packet write, no bookkeeping. */
    fun sendRaw(read: Boolean, bytes: IntArray) {
        Timber.i("RawSettingIO raw ${if (read) "GET" else "SET"}: ${bytes.toHex()}")
        IO.writeCmd(if (read) GetSetMode.GET else GetSetMode.SET, Utils.byteArrayOfIntArray(bytes))
    }

    /** Reads packet [code] from the watch; throws after [tries] unanswered or rejected tries. */
    suspend fun request(code: Int, tries: Int = TRIES): IntArray {
        var last: Throwable = IllegalStateException("no answer to 0x%02X".format(code))
        for (attempt in 0 until tries) {
            val (deferred, isNew) = synchronized(pending) {
                pending[code]?.takeIf { it.isActive }?.let { it to false }
                    ?: CompletableDeferred<IntArray>().also { pending[code] = it; accepts.remove(code) }.let { it to true }
            }
            if (isNew) sendRequest(code)
            try {
                val reply = withTimeoutOrNull(tryTimeoutMs) { deferred.await() }
                if (reply != null) return reply
                last = IllegalStateException("no answer to 0x%02X".format(code))
                discard(code, deferred, last)
            } catch (e: Rejected) {
                last = e
            } catch (e: NoAnswer) {
                last = e // another reader's try timed out on the shared request
            }
            Timber.w("0x%02X read try %d failed: %s".format(code, attempt + 1, last.message))
            if (attempt < tries - 1) delay(retryBaseDelayMs * (attempt + 1))
        }
        throw last
    }

    private class NoAnswer(code: Int) : IllegalStateException("no answer to 0x%02X".format(code))

    /**
     * Read-modify-write of packet [code], serialized per code. [transform] gets a fresh copy of the
     * packet and returns the packet to write, or null / an equal packet to skip the write.
     * Returns the packet as it was before the change.
     */
    suspend fun modify(code: Int, transform: (IntArray) -> IntArray?): IntArray =
        lock(code).withLock {
            val before = request(code)
            val after = transform(before.copyOf())
            if (after != null && !after.contentEquals(before)) write(after)
            before
        }

    /**
     * One settings read with its own request bytes: sends [request], waits up to [timeoutMs] and returns the first
     * answer that begins with the code and that [accept] takes. Not retried; a refusal or a timeout is a [Reply.failure].
     * Takes no per-code lock (callers such as [ActivityItemCodecs] read while holding [withLock]).
     */
    suspend fun read(
        request: ByteArray,
        timeoutMs: Long = READ_TIMEOUT_MS,
        accept: (ByteArray) -> Boolean = { true },
    ): Reply {
        val code = request[0].toInt() and 0xFF
        val deferred = CompletableDeferred<IntArray>()
        synchronized(pending) {
            pending[code]?.takeIf { it.isActive }?.completeExceptionally(NoAnswer(code))
            pending[code] = deferred
            accepts[code] = { it.size > 1 && accept(Utils.byteArrayOfIntArray(it)) }
        }
        Timber.i("RawSettingIO read: ${request.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }}")
        sendRequestBytes(request)
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
                ?.let { Reply(Utils.byteArrayOfIntArray(it), null) }
                ?: Reply(null, "The watch did not answer within ${timeoutMs / 1000} s.")
        } catch (e: Rejected) {
            Reply(null, "The watch refused the request.")
        } catch (e: NoAnswer) {
            Reply(null, "The watch did not answer.")
        } finally {
            synchronized(pending) {
                if (pending[code] === deferred) {
                    pending.remove(code)
                    accepts.remove(code)
                }
            }
        }
    }

    /** What a read of [code] sends: the code alone, except 0x3D, which is read as `3D 30` and never bare (upstream API). */
    fun requestFor(code: Int): ByteArray = if (code == 0x3D) byteArrayOf(0x3D, 0x30) else byteArrayOf(code.toByte())

    /** The answer to the request of [code] ([requestFor]) as frame bytes (code first), or null. */
    suspend fun readFrame(code: Int): ByteArray? = read(requestFor(code)).frame

    /** A checked writer (read, change only touched bytes, write with a write result, read back); [read] defaults to [readFrame]. */
    fun safeWriter(read: suspend (Int) -> ByteArray? = ::readFrame): SafeSettingWrite =
        SafeSettingWrite(
            read = read,
            write = { frame ->
                Timber.i("RawSettingIO write: ${frame.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }}")
                val result = sendResult(frame)
                if (!result.ok) throw WriteNotConfirmed(writeWords(result), result.status)
            },
            settle = { delay(settleMs) },
        )

    /** How a checked write ended, for the log: "confirmed", "write refused (status 3)" or "no write result". */
    fun writeWords(result: WriteResult): String =
        when {
            result.ok -> "confirmed"
            result.status != null -> "write refused (status ${result.status})"
            else -> "no write result"
        }

    /** Runs [block] holding the same per-code lock as [modify] (for packets read through another IO). */
    suspend fun <T> withLock(code: Int, block: suspend () -> T): T = lock(code).withLock { block() }

    private fun lock(code: Int) = locks.getOrPut(code) { Mutex() }

    /** Writes a full packet (first byte = code) to the watch. */
    fun write(packet: IntArray) {
        Timber.i("RawSettingIO write: ${packet.toHex()}")
        sendPacket(packet)
    }

    private fun discard(code: Int, deferred: CompletableDeferred<IntArray>, cause: Throwable) {
        synchronized(pending) { if (pending[code] === deferred) { pending.remove(code); accepts.remove(code) } }
        deferred.completeExceptionally(NoAnswer(code)) // readers that joined it retry on their own
    }

    /** The watch answered `FF 81 <code>` (rejected): fail the pending read for that code now. */
    fun onRejected(code: Int) {
        synchronized(pending) { accepts.remove(code); pending.remove(code) }?.completeExceptionally(Rejected(code))
    }

    /** Handler registered in WatchProtocol.dataReceivedHandlers for each supported code. */
    fun onReceived(data: String) {
        val ints = runCatching { Utils.toIntArray(data).toIntArray() }.getOrNull() ?: return
        if (ints.isEmpty()) return
        Timber.i("RawSettingIO received: ${ints.toHex()}")
        synchronized(pending) {
            if (pending[ints[0]] == null || accepts[ints[0]]?.invoke(ints) == false) return
            accepts.remove(ints[0])
            pending.remove(ints[0])
        }?.complete(ints)
    }
}
