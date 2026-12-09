package ru.chuvsu.crosssync.core.transport

import ru.chuvsu.crosssync.core.codec.CodecType
import ru.chuvsu.crosssync.core.codec.JsonCodec
import ru.chuvsu.crosssync.core.codec.MessageCodec
import ru.chuvsu.crosssync.core.codec.ProtobufCodec
import ru.chuvsu.crosssync.protocol.Envelope
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

class FrameException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class Frame(
    val codecType: CodecType,
    val envelope: Envelope,
)

/**
 * Кадрирование потока поверх TLS:
 * [4B payload_length BE][1B codec: 0x01=Protobuf, 0x02=JSON][payload]
 */
object FrameIO {

    const val HEADER_SIZE: Int = 5
    const val DEFAULT_MAX_PAYLOAD_BYTES: Int = 4 * 1024 * 1024 // 4 MiB

    fun codecFor(type: CodecType): MessageCodec = when (type) {
        CodecType.PROTOBUF -> ProtobufCodec
        CodecType.JSON -> JsonCodec
    }

    fun writeFrame(
        output: OutputStream,
        envelope: Envelope,
        codec: MessageCodec = ProtobufCodec,
        maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
    ) {
        val payload = codec.encode(envelope)
        val length = payload.size
        if (length > maxPayloadBytes) {
            throw FrameException("Encoded payload size ($length B) exceeds limit ($maxPayloadBytes B)")
        }

        val frame = ByteArray(HEADER_SIZE + length)
        frame[0] = (length ushr 24).toByte()
        frame[1] = (length ushr 16).toByte()
        frame[2] = (length ushr 8).toByte()
        frame[3] = length.toByte()
        frame[4] = codec.wireId
        payload.copyInto(frame, destinationOffset = HEADER_SIZE)

        output.write(frame)
        output.flush()
    }

    /**
     * Читает один кадр из потока.
     * Возвращает null при штатном закрытии потока (EOF на границе кадра).
     * Бросает EOFException при обрыве потока в середине кадра.
     */
    fun readFrame(
        input: InputStream,
        maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
    ): Frame? {
        val firstByte = input.read()
        if (firstByte == -1) {
            return null
        }

        val restOfHeader = ByteArray(HEADER_SIZE - 1)
        readFully(input, restOfHeader)

        val payloadLength = (firstByte shl 24) or
                ((restOfHeader[0].toInt() and 0xFF) shl 16) or
                ((restOfHeader[1].toInt() and 0xFF) shl 8) or
                (restOfHeader[2].toInt() and 0xFF)

        if (payloadLength < 0 || payloadLength > maxPayloadBytes) {
            throw FrameException("Invalid frame payload length: $payloadLength (limit: $maxPayloadBytes)")
        }

        val codecType = CodecType.fromWireId(restOfHeader[3])
        val payload = ByteArray(payloadLength)
        if (payloadLength > 0) {
            readFully(input, payload)
        }

        val envelope = codecFor(codecType).decode(payload)
        return Frame(codecType = codecType, envelope = envelope)
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val bytesRead = input.read(target, offset, target.size - offset)
            if (bytesRead == -1) {
                throw EOFException("Unexpected EOF while reading frame: expected ${target.size} B, got $offset B")
            }
            offset += bytesRead
        }
    }
}