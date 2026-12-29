package com.omnibridge.persistence.aeron.codec;

import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.MutableDirectBuffer;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The position request (engine to store) and its response (entry counts per stream). */
class PositionCodecsTest {

    private final MutableDirectBuffer buffer = new ExpandableDirectByteBuffer(64);

    @Test
    void requestRoundTrips() {
        int length = PositionRequestCodec.encode(buffer, 0, 42L, 7L);

        assertEquals(AeronMessageHeader.HEADER_SIZE + PositionRequestCodec.BLOCK_LENGTH, length);
        assertEquals(MessageTypes.POSITION_REQUEST, AeronMessageHeader.readTemplateId(buffer, 0));
        assertEquals(42L, PositionRequestCodec.decodePublisherId(buffer, 0));
        assertEquals(7L, PositionRequestCodec.decodeRequestId(buffer, 0));
    }

    @Test
    void requestRoundTripsAtAnOffset() {
        PositionRequestCodec.encode(buffer, 13, Long.MAX_VALUE, Long.MIN_VALUE + 1);
        assertEquals(Long.MAX_VALUE, PositionRequestCodec.decodePublisherId(buffer, 13));
        assertEquals(Long.MIN_VALUE + 1, PositionRequestCodec.decodeRequestId(buffer, 13));
    }

    @Test
    void responseWithNoStreamsRoundTrips() {
        PositionResponseCodec.encode(buffer, 0, 3L, 9L, Map.of());

        PositionResponseCodec.DecodedResponse decoded = PositionResponseCodec.decode(buffer, 0);
        assertEquals(MessageTypes.POSITION_RESPONSE, AeronMessageHeader.readTemplateId(buffer, 0));
        assertEquals(3L, decoded.publisherId());
        assertEquals(9L, decoded.requestId());
        assertTrue(decoded.entryCounts().isEmpty());
    }

    @Test
    void responseCarriesACountPerStreamInOrder() {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("CLIENT->EXCHANGE", 1_098L);
        counts.put("EXCHANGE->CLIENT", 0L);
        counts.put("a-stream-with-a-much-longer-name-than-the-buffer-started-with", 5_000_000_000L);

        int length = PositionResponseCodec.encode(buffer, 0, 1L, 2L, counts);
        PositionResponseCodec.DecodedResponse decoded = PositionResponseCodec.decode(buffer, 0);

        assertEquals(counts, decoded.entryCounts());
        assertEquals(counts.keySet().stream().toList(), decoded.entryCounts().keySet().stream().toList());
        assertTrue(length > 100);
    }

    @Test
    void responseKeepsNonAsciiStreamNames() {
        PositionResponseCodec.encode(buffer, 5, 1L, 2L, Map.of("séance→börse", 12L));
        assertEquals(Map.of("séance→börse", 12L), PositionResponseCodec.decode(buffer, 5).entryCounts());
    }

    @Test
    void aSecondResponseInTheSameBufferDoesNotShowTheFirstOnesStreams() {
        Map<String, Long> first = new LinkedHashMap<>();
        first.put("A", 1L);
        first.put("B", 2L);
        first.put("C", 3L);
        PositionResponseCodec.encode(buffer, 0, 1L, 1L, first);
        PositionResponseCodec.encode(buffer, 0, 1L, 2L, Map.of("A", 9L));

        assertEquals(Map.of("A", 9L), PositionResponseCodec.decode(buffer, 0).entryCounts());
    }
}
