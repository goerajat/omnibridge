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
 * The Heartbeat that answers a TestRequest must carry the TestRequest's TestReqID.
 */
public class TestRequestEchoTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "TestRequestEchoTest";
    }

    @Override
    public String getDescription() {
        return "Engine answers a TestRequest with a Heartbeat carrying the same TestReqID";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        shared.clearCaptured();
        String testReqId = shared.sendTestRequest();
        context.assertNotNull(testReqId, "TestRequest was not sent");

        boolean echoed = context.waitForCondition(() -> hasEcho(shared, testReqId), 5_000);
        context.assertTrue(echoed, "No Heartbeat with TestReqID " + testReqId + " within 5 s; Heartbeats received: "
                + ReferenceInitiator.ofType(shared.getAdminReceived(), MsgType.HEARTBEAT));
        return "Heartbeat echoed TestReqID " + testReqId;
    }

    static boolean hasEcho(ReferenceInitiator initiator, String testReqId) {
        for (Message heartbeat : ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.HEARTBEAT)) {
            try {
                if (heartbeat.isSetField(TestReqID.FIELD) && testReqId.equals(heartbeat.getString(TestReqID.FIELD))) {
                    return true;
                }
            } catch (FieldNotFound e) {
                // checked above
            }
        }
        return false;
    }
}
