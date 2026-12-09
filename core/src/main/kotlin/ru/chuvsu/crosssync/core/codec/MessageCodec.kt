package ru.chuvsu.crosssync.core.codec

import ru.chuvsu.crosssync.protocol.Envelope

enum class CodecType(val wireId: Byte) {
    PROTOBUF(0x01),
    JSON(0x02);

    companion object {
        fun fromWireId(wireId: Byte): CodecType =
            entries.firstOrNull { it.wireId == wireId }
                ?: throw CodecException("Unknown codec wire id: 0x${(wireId.toInt() and 0xFF).toString(16).padStart(2, '0')}")
    }
}

class CodecException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

interface MessageCodec {
    val type: CodecType

    val wireId: Byte
        get() = type.wireId

    fun encode(envelope: Envelope): ByteArray

    fun decode(bytes: ByteArray): Envelope
}