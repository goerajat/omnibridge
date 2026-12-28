package com.omnibridge.fix.engine.session;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Turns a message as it was first sent into the form it is resent in: PossDupFlag(43)=Y,
 * OrigSendingTime(122) carrying the SendingTime(52) it first went out with, SendingTime set
 * to the time of the resend, and BodyLength(9) and CheckSum(10) recomputed. MsgSeqNum and
 * everything after the header are unchanged.
 *
 * <p>Used only when answering a ResendRequest, so it allocates.</p>
 */
final class ResendMessage {

    private static final byte SOH = 0x01;
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

    private ResendMessage() {
    }

    /**
     * @param original the message as journalled
     * @param nowMillis the time of the resend
     * @return the message to put on the wire, or null if the original has no BodyLength,
     *         SendingTime or CheckSum where a FIX message has them
     */
    static byte[] build(byte[] original, long nowMillis) {
        int beginStringEnd = indexOf(original, SOH, 0);
        if (beginStringEnd < 0 || !startsWith(original, beginStringEnd + 1, '9')) {
            return null;
        }
        int bodyLengthEnd = indexOf(original, SOH, beginStringEnd + 1);
        if (bodyLengthEnd < 0) {
            return null;
        }
        int bodyStart = bodyLengthEnd + 1;
        int bodyEnd = trailerStart(original);
        if (bodyEnd < bodyStart) {
            return null;
        }

        // Header fields up to SendingTime are copied, less any PossDupFlag and OrigSendingTime
        byte[] body = new byte[bodyEnd - bodyStart + 64];
        int out = 0;
        int pos = bodyStart;
        String origSendingTime = null;
        boolean sendingTimeSeen = false;
        while (pos < bodyEnd) {
            int fieldEnd = indexOf(original, SOH, pos);
            if (fieldEnd < 0 || fieldEnd >= bodyEnd) {
                return null;
            }
            int tag = tagAt(original, pos, fieldEnd);
            if (tag == 43 || tag == 122) {
                if (tag == 122) {
                    origSendingTime = value(original, pos, fieldEnd);
                }
                pos = fieldEnd + 1;
                continue;
            }
            if (sendingTimeSeen) {
                // first field after SendingTime that is neither of the two: the rest is copied as is
                break;
            }
            if (tag == 52) {
                sendingTimeSeen = true;
                if (origSendingTime == null) {
                    origSendingTime = value(original, pos, fieldEnd);
                }
                pos = fieldEnd + 1;
                continue;
            }
            int length = fieldEnd + 1 - pos;
            System.arraycopy(original, pos, body, out, length);
            out += length;
            pos = fieldEnd + 1;
        }
        if (!sendingTimeSeen) {
            return null;
        }

        byte[] inserted = ("43=Y\u000152=" + SENDING_TIME.format(Instant.ofEpochMilli(nowMillis))
                + "\u0001122=" + origSendingTime + "\u0001").getBytes(StandardCharsets.US_ASCII);
        int rest = bodyEnd - pos;
        int bodyLength = out + inserted.length + rest;

        byte[] head = (new String(original, 0, beginStringEnd + 1, StandardCharsets.US_ASCII)
                + "9=" + bodyLength + "\u0001").getBytes(StandardCharsets.US_ASCII);
        byte[] message = new byte[head.length + bodyLength + 7];
        int at = 0;
        System.arraycopy(head, 0, message, at, head.length);
        at += head.length;
        System.arraycopy(body, 0, message, at, out);
        at += out;
        System.arraycopy(inserted, 0, message, at, inserted.length);
        at += inserted.length;
        System.arraycopy(original, pos, message, at, rest);
        at += rest;

        int sum = 0;
        for (int i = 0; i < at; i++) {
            sum += message[i];
        }
        sum &= 0xFF;
        message[at++] = '1';
        message[at++] = '0';
        message[at++] = '=';
        message[at++] = (byte) ('0' + sum / 100);
        message[at++] = (byte) ('0' + sum / 10 % 10);
        message[at++] = (byte) ('0' + sum % 10);
        message[at] = SOH;
        return message;
    }

    /** Index of the "10=" that starts the trailer, or -1. */
    private static int trailerStart(byte[] message) {
        for (int i = message.length - 4; i > 0; i--) {
            if (message[i - 1] == SOH && message[i] == '1' && message[i + 1] == '0' && message[i + 2] == '=') {
                return i;
            }
        }
        return -1;
    }

    private static int indexOf(byte[] bytes, byte b, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private static boolean startsWith(byte[] bytes, int at, char tag) {
        return at + 1 < bytes.length && bytes[at] == tag && bytes[at + 1] == '=';
    }

    private static int tagAt(byte[] bytes, int from, int fieldEnd) {
        int tag = 0;
        for (int i = from; i < fieldEnd && bytes[i] != '='; i++) {
            tag = tag * 10 + (bytes[i] - '0');
        }
        return tag;
    }

    private static String value(byte[] bytes, int from, int fieldEnd) {
        int eq = indexOf(bytes, (byte) '=', from);
        return new String(bytes, eq + 1, fieldEnd - eq - 1, StandardCharsets.US_ASCII);
    }
}
