package com.omnibridge.persistence.aeron.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import java.nio.ByteOrder;

/**
 * Engine to store, on the data stream: "tell me how many entries you hold for each of my
 * streams". It travels on the same ordered stream as the entries, so the store has taken in
 * everything the engine sent before it when it answers ({@link PositionResponseCodec}).
 *
 * <pre>
 *   header        (8 bytes)
 *   publisherId   (8 bytes)
 *   requestId     (8 bytes)  echoed in the response
 * </pre>
 */
public final class PositionRequestCodec {

    public static final int TEMPLATE_ID = MessageTypes.POSITION_REQUEST;
    public static final int BLOCK_LENGTH = 16;

    private static final int PUBLISHER_ID_OFFSET = 0;
    private static final int REQUEST_ID_OFFSET = 8;

    private PositionRequestCodec() {
    }

    public static int encode(MutableDirectBuffer buffer, int offset, long publisherId, long requestId) {
        AeronMessageHeader.write(buffer, offset, BLOCK_LENGTH, TEMPLATE_ID,
                MessageTypes.SCHEMA_ID, MessageTypes.SCHEMA_VERSION);
        int pos = offset + AeronMessageHeader.HEADER_SIZE;
        buffer.putLong(pos + PUBLISHER_ID_OFFSET, publisherId, ByteOrder.LITTLE_ENDIAN);
        buffer.putLong(pos + REQUEST_ID_OFFSET, requestId, ByteOrder.LITTLE_ENDIAN);
        return AeronMessageHeader.HEADER_SIZE + BLOCK_LENGTH;
    }

    public static long decodePublisherId(DirectBuffer buffer, int offset) {
        return buffer.getLong(offset + AeronMessageHeader.HEADER_SIZE + PUBLISHER_ID_OFFSET, ByteOrder.LITTLE_ENDIAN);
    }

    public static long decodeRequestId(DirectBuffer buffer, int offset) {
        return buffer.getLong(offset + AeronMessageHeader.HEADER_SIZE + REQUEST_ID_OFFSET, ByteOrder.LITTLE_ENDIAN);
    }
}
