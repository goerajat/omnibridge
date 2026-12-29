package com.omnibridge.fix.reference.test.tests;

import com.omnibridge.fix.reference.initiator.InitiatorConfig;
import com.omnibridge.fix.reference.initiator.ReferenceInitiator;
import com.omnibridge.fix.reference.test.SessionLevelTest;
import com.omnibridge.fix.reference.test.TestContext;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.*;

import java.util.List;

/**
 * A valid message of a type the application does not handle (News) must be refused with a
 * BusinessMessageReject or a session-level Reject that names it, not ignored.
 */
public class UnsupportedMsgTypeTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "UnsupportedMsgTypeTest";
    }

    @Override
    public String getDescription() {
        return "Engine rejects a message type it does not support (Reject or BusinessMessageReject with RefSeqNum)";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        Message news = new Message();
        news.getHeader().setString(MsgType.FIELD, MsgType.NEWS);
        news.setString(Headline.FIELD, "reference test");
        quickfix.Group line = new quickfix.Group(NoLinesOfText.FIELD, Text.FIELD);
        line.setString(Text.FIELD, "not an order");
        news.addGroup(line);

        return RequiredTagMissingTest.expectRejection(shared, context, news, "News message");
    }
}
