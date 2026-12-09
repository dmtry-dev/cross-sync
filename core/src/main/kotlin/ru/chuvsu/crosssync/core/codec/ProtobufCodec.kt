package ru.chuvsu.crosssync.core.codec

import com.google.protobuf.InvalidProtocolBufferException
import ru.chuvsu.crosssync.protocol.Envelope

object ProtobufCodec : MessageCodec {
    override val type: CodecType = CodecType.PROTOBUF

    override fun encode(envelope: Envelope): ByteArray = envelope.toByteArray()

    override fun decode(bytes: ByteArray): Envelope {
        return try {
            Envelope.parseFrom(bytes)
        } catch (e: InvalidProtocolBufferException) {
            throw CodecException("Failed to decode Protobuf Envelope", e)
        }
    }
}