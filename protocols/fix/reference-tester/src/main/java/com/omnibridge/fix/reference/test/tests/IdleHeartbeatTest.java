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
 * With a two-second HeartBtInt in the Logon and no traffic, the engine must send Heartbeats
 * of its own at that interval.
 */
public class IdleHeartbeatTest extends SessionLevelTest {

    private static final int INTERVAL_SECONDS = 2;

    @Override
    public String getName() {
        return "IdleHeartbeatTest";
    }

    @Override
    public String getDescription() {
        return "Engine sends Heartbeats on an idle session at the HeartBtInt agreed at logon";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> config.heartbeatInterval(INTERVAL_SECONDS), initiator -> {
            List<Message> logons = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.LOGON);
            context.assertEquals(1, logons.size(), "Logons received");
            int confirmed = logons.get(0).getInt(HeartBtInt.FIELD);

            initiator.clearCaptured();
            context.sleep(INTERVAL_SECONDS * 3_500L);

            long unsolicited = ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.HEARTBEAT).stream()
                    .filter(m -> !m.isSetField(TestReqID.FIELD)).count();
            long testRequests = ReferenceInitiator.ofType(initiator.getAdminSent(), MsgType.TEST_REQUEST).size();
            context.assertTrue(unsolicited >= 2, "Heartbeats from the engine in " + (INTERVAL_SECONDS * 3.5)
                    + " idle seconds at a " + INTERVAL_SECONDS + " s interval: " + unsolicited
                    + " (the engine's Logon carried HeartBtInt " + confirmed + "; QuickFIX/J had to send "
                    + testRequests + " TestRequests)");
            context.assertEquals(INTERVAL_SECONDS, confirmed,
                    "HeartBtInt in the engine's Logon (it should confirm the interval asked for)");
            context.assertTrue(initiator.isSessionLoggedOn(), "Session should still be logged on");
            return unsolicited + " Heartbeats in " + (INTERVAL_SECONDS * 3.5) + " idle seconds";
        });
    }
}
