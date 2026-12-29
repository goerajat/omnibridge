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
 * A Logon from a SenderCompID the engine has no session for must not be accepted.
 */
public class UnknownCompIdLogonTest extends SessionLevelTest {

    private static final String UNKNOWN = "NOSUCHCLIENT";

    @Override
    public String getName() {
        return "UnknownCompIdLogonTest";
    }

    @Override
    public String getDescription() {
        return "Engine refuses a Logon from a SenderCompID it has no session for";
    }

    @Override
    protected String execute(ReferenceInitiator shared, TestContext context) throws Exception {
        InitiatorConfig config = isolatedConfig(shared).senderCompId(UNKNOWN).reconnectInterval(30).build();
        ReferenceInitiator stranger = new ReferenceInitiator(config);
        try {
            stranger.start();
            boolean loggedOn = stranger.waitForLogon(5_000);
            context.assertFalse(loggedOn, "The engine accepted a Logon from " + UNKNOWN);
            return "Logon from " + UNKNOWN + " not accepted";
        } finally {
            stranger.stop();
        }
    }
}
