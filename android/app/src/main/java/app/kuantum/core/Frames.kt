package app.kuantum.core

import java.nio.ByteBuffer

/** Binary WebSocket frames; must match crates/server/src/frames.rs. All integers are big-endian. */
sealed interface ServerFrame {
    class Message(val serverId: Long, val sentAtMs: Long, val from: String, val envelope: ByteArray) : ServerFrame
    data class Sent(val clientSeq: Long, val serverId: Long, val sentAtMs: Long) : ServerFrame
    data class Error(val clientSeq: Long, val code: Int) : ServerFrame
    data object QueueEmpty : ServerFrame
}

object Frames {
    private const val FLAG_EPHEMERAL: Byte = 0x01

    fun send(clientSeq: Long, to: String, envelope: ByteArray, ephemeral: Boolean): ByteArray {
        val name = to.encodeToByteArray()
        require(name.size <= 255)
        return ByteBuffer.allocate(1 + 8 + 1 + 1 + name.size + envelope.size)
            .put(0x01)
            .putLong(clientSeq)
            .put(if (ephemeral) FLAG_EPHEMERAL else 0)
            .put(name.size.toByte())
            .put(name)
            .put(envelope)
            .array()
    }

    fun ack(serverIds: List<Long>): ByteArray {
        val buf = ByteBuffer.allocate(1 + 2 + 8 * serverIds.size).put(0x02).putShort(serverIds.size.toShort())
        serverIds.forEach { buf.putLong(it) }
        return buf.array()
    }

    fun decode(bytes: ByteArray): ServerFrame? = runCatching {
        val buf = ByteBuffer.wrap(bytes)
        when (buf.get().toInt()) {
            0x01 -> {
                val serverId = buf.long
                val sentAt = buf.long
                val name = ByteArray(buf.get().toInt() and 0xff).also { buf.get(it) }
                val envelope = ByteArray(buf.remaining()).also { buf.get(it) }
                ServerFrame.Message(serverId, sentAt, name.decodeToString(), envelope)
            }
            0x02 -> ServerFrame.Sent(buf.long, buf.long, buf.long)
            0x03 -> ServerFrame.Error(buf.long, buf.get().toInt())
            0x04 -> ServerFrame.QueueEmpty
            else -> null
        }
    }.getOrNull()
}
