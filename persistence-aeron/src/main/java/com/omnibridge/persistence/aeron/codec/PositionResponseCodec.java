package com.omnibridge.persistence.aeron.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Store to engine, on the replay stream: how many entries the store holds for each of the
 * engine's streams (names without the publisher prefix). The store's copy of a stream is the
 * first that-many entries of the engine's journal, so the engine sends what follows them.
 * A count, not a sequence number: sequence numbers differ between a session's two directions
 * and start again at a reset.
 *
 * <pre>
 *   header        (8 bytes)
 *   publisherId   (8 bytes)
 *   requestId     (8 bytes)  from the request
 *   repeated:
 *     nameLength  (4 bytes)  0 ends the list
 *     name        (UTF-8)
 *     entryCount  (8 bytes)
 * </pre>
 */
public final class PositionResponseCodec {

    public static final int TEMPLATE_ID = MessageTypes.POSITION_RESPONSE;
    public static final int BLOCK_LENGTH = 16;

    private static final int PUBLISHER_ID_OFFSET = 0;
    private static final int REQUEST_ID_OFFSET = 8;

    private PositionResponseCodec() {
    }

    /** Stream name to the number of entries the store holds for it. */
    public record DecodedResponse(long publisherId, long requestId, Map<String, Long> entryCounts) {}

    public static int encode(MutableDirectBuffer buffer, int offset, long publisherId, long requestId,
                             Map<String, Long> entryCounts) {
        AeronMessageHeader.write(buffer, offset, BLOCK_LENGTH, TEMPLATE_ID,
                MessageTypes.SCHEMA_ID, MessageTypes.SCHEMA_VERSION);
        int pos = offset + AeronMessageHeader.HEADER_SIZE;
        buffer.putLong(pos + PUBLISHER_ID_OFFSET, publisherId, ByteOrder.LITTLE_ENDIAN);
        buffer.putLong(pos + REQUEST_ID_OFFSET, requestId, ByteOrder.LITTLE_ENDIAN);
        pos += BLOCK_LENGTH;

        for (Map.Entry<String, Long> stream : entryCounts.entrySet()) {
            byte[] name = stream.getKey().getBytes(StandardCharsets.UTF_8);
            if (name.length == 0) {
                continue;   // an empty name is the end marker
            }
            buffer.putInt(pos, name.length, ByteOrder.LITTLE_ENDIAN);
            pos += 4;
            buffer.putBytes(pos, name);
            pos += name.length;
            buffer.putLong(pos, stream.getValue(), ByteOrder.LITTLE_ENDIAN);
            pos += 8;
        }
        buffer.putInt(pos, 0, ByteOrder.LITTLE_ENDIAN);
        pos += 4;
        return pos - offset;
    }

    public static DecodedResponse decode(DirectBuffer buffer, int offset) {
        int pos = offset + AeronMessageHeader.HEADER_SIZE;
        long publisherId = buffer.getLong(pos + PUBLISHER_ID_OFFSET, ByteOrder.LITTLE_ENDIAN);
        long requestId = buffer.getLong(pos + REQUEST_ID_OFFSET, ByteOrder.LITTLE_ENDIAN);
        pos += BLOCK_LENGTH;

        Map<String, Long> entryCounts = new LinkedHashMap<>();
        while (pos + 4 <= buffer.capacity()) {
            int nameLength = buffer.getInt(pos, ByteOrder.LITTLE_ENDIAN);
            pos += 4;
            if (nameLength <= 0) {
                break;
            }
            byte[] name = new byte[nameLength];
            buffer.getBytes(pos, name);
            pos += nameLength;
            entryCounts.put(new String(name, StandardCharsets.UTF_8), buffer.getLong(pos, ByteOrder.LITTLE_ENDIAN));
            pos += 8;
        }
        return new DecodedResponse(publisherId, requestId, entryCounts);
    }
}
