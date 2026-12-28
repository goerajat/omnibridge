package com.omnibridge.fix.engine.session;

import com.omnibridge.fix.message.FixReader;
import com.omnibridge.fix.message.IncomingFixMessage;
import com.omnibridge.fix.message.MessagePoolConfig;
import com.omnibridge.fix.message.RingBufferOutgoingMessage;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The resent form of a message: marked PossDup with its first SendingTime kept as
 * OrigSendingTime, and still a message a FIX reader accepts (BodyLength and CheckSum).
 */
class ResendMessageTest {

    private static final long FIRST_SENT = Instant.parse("2026-01-05T09:30:00.123Z").toEpochMilli();
    private static final long RESENT = Instant.parse("2026-01-05T09:31:10.456Z").toEpochMilli();

    @Test
    void resentMessageParsesAndCarriesTheResendFields() {
        byte[] resent = ResendMessage.build(order(7, FIRST_SENT), RESENT);

        IncomingFixMessage parsed = parse(resent);
        assertEquals(7, parsed.getSeqNum());
        assertEquals("D", parsed.getMsgType());
        assertEquals("ORD-7", parsed.getCharSequence(11).toString());
        assertEquals("Y", parsed.getCharSequence(43).toString());
        assertEquals("20260105-09:30:00.123", parsed.getCharSequence(122).toString());
        assertEquals("20260105-09:31:10.456", parsed.getCharSequence(52).toString());
    }

    @Test
    void resendingAResentMessageKeepsTheFirstSendingTime() {
        byte[] once = ResendMessage.build(order(7, FIRST_SENT), RESENT);
        byte[] twice = ResendMessage.build(once, RESENT + 60_000);

        IncomingFixMessage parsed = parse(twice);
        assertEquals("20260105-09:30:00.123", parsed.getCharSequence(122).toString());
        assertEquals("20260105-09:32:10.456", parsed.getCharSequence(52).toString());
        String text = new String(twice, StandardCharsets.US_ASCII);
        assertEquals(text.indexOf("\u000143="), text.lastIndexOf("\u000143="), "one PossDupFlag: " + text);
        assertEquals(text.indexOf("\u0001122="), text.lastIndexOf("\u0001122="), "one OrigSendingTime: " + text);
    }

    @Test
    void bytesThatAreNotAFixMessageAreRefused() {
        assertNull(ResendMessage.build("not a message".getBytes(StandardCharsets.US_ASCII), RESENT));
        assertNull(ResendMessage.build("8=FIX.4.4\u00019=5\u000135=D\u000110=000\u0001"
                .getBytes(StandardCharsets.US_ASCII), RESENT), "no SendingTime");
    }

    private static byte[] order(int seqNum, long sendingTime) {
        UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
        RingBufferOutgoingMessage msg = new RingBufferOutgoingMessage(MessagePoolConfig.builder()
                .maxMessageLength(256).beginString("FIX.4.4").senderCompId("CLIENT").targetCompId("BROKER")
                .build());
        msg.wrap(buffer, 0, 256, seqNum, 0, "FIX.4.4", "CLIENT", "BROKER", "D");
        msg.setField(11, "ORD-" + seqNum);
        msg.setField(55, "TEST");
        int length = msg.prepareForSend(sendingTime);
        byte[] bytes = new byte[length];
        buffer.getBytes(RingBufferOutgoingMessage.LENGTH_PREFIX_SIZE, bytes);
        return bytes;
    }

    /** FixReader refuses a message whose BodyLength or CheckSum does not match its bytes. */
    private static IncomingFixMessage parse(byte[] bytes) {
        assertNotNull(bytes, "message was refused");
        FixReader reader = new FixReader();
        reader.addData(new UnsafeBuffer(bytes), 0, bytes.length);
        IncomingFixMessage msg = new IncomingFixMessage();
        assertTrue(reader.readIncomingMessage(msg), "does not parse: " + new String(bytes, StandardCharsets.US_ASCII));
        return msg;
    }
}
