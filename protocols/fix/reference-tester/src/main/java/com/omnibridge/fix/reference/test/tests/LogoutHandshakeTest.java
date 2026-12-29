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
 * A Logout is answered with a Logout before the connection closes.
 */
public class LogoutHandshakeTest extends SessionLevelTest {

    @Override
    public String getName() {
        return "LogoutHandshakeTest";
    }

    @Override
    public String getDescription() {
        return "Engine answers Logout with Logout before the connection closes";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        return onIsolatedSession(shared, context, config -> { }, initiator -> {
            sendOrders(initiator, context, 1);
            initiator.clearCaptured();
            initiator.logout();

            boolean answered = context.waitForCondition(
                    () -> !ReferenceInitiator.ofType(initiator.getAdminReceived(), MsgType.LOGOUT).isEmpty(), 5_000);
            context.assertTrue(answered, "No Logout from the engine within 5 s of QuickFIX/J's Logout");
            context.assertTrue(context.waitForCondition(() -> !initiator.isSessionLoggedOn(), 5_000),
                    "Session still logged on after the Logout exchange");
            return "Logout answered with Logout";
        });
    }
}
