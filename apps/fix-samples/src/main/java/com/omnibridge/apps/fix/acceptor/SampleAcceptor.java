package com.omnibridge.apps.fix.acceptor;

import com.omnibridge.apps.common.ApplicationBase;
import com.omnibridge.fix.engine.FixEngine;
import com.omnibridge.fix.engine.session.FixSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.ArrayList;
import java.util.List;

/**
 * Sample FIX acceptor (exchange simulator).
 * Accepts incoming FIX connections and simulates order handling.
 *
 * <p>Supports both config-driven mode (with components section in config)
 * and legacy mode (without components section).</p>
 */
@Command(name = "sample-acceptor", description = "Sample FIX acceptor (exchange simulator)")
public class SampleAcceptor extends ApplicationBase {

    private static final Logger log = LoggerFactory.getLogger(SampleAcceptor.class);

    @Option(names = {"-c", "--config"}, description = "Configuration file(s)", split = ",")
    private List<String> configFiles = new ArrayList<>();

    @Option(names = {"--fill-rate"}, description = "Probability of a fill for symbols other than NOFILL* (never filled) and PARTIAL* (filled in two parts), 0.0-1.0", defaultValue = "1.0")
    private double fillRate;

    @Option(names = {"--latency"}, description = "Enable latency mode (reduced logging)", defaultValue = "false")
    private boolean latencyMode;

    @Override
    protected List<String> getConfigFiles() {
        if (configFiles.isEmpty()) {
            configFiles.add("acceptor.conf");
        }
        return configFiles;
    }

    // ==================== Config-Driven Mode ====================

    @Override
    protected void preStart() throws Exception {
        // Get engine from provider after it's initialized
        FixEngine engine = provider.getComponent(FixEngine.class);
        List<FixSession> sessions = engine.getAllSessions();

        if (sessions.isEmpty()) {
            log.error("No sessions configured");
            running = false;
            return;
        }

        // Configure listeners before components are started
        configureEngine(engine, sessions);
    }

    @Override
    protected void postStart() throws Exception {
        // Get engine from provider
        FixEngine engine = provider.getComponent(FixEngine.class);
        List<FixSession> sessions = engine.getAllSessions();

        log.info("FIX Acceptor ready, sessions: {}",
                sessions.stream().map(s -> s.getConfig().getSessionId()).toList());
    }

    private void configureEngine(FixEngine engine, List<FixSession> sessions) {
        if (latencyMode) {
            setLogLevel("ERROR");
            System.out.println("Latency mode enabled - log level set to ERROR");
        }

        AcceptorMessageListener messageListener = new AcceptorMessageListener(fillRate, latencyMode);
        engine.addStateListener(new AcceptorStateListener(messageListener));
        engine.addMessageListener(messageListener);

        log.info("Acceptor configured with fill rate: {}", fillRate);
    }

    // ==================== Legacy Mode ====================

    @Override
    protected EngineType getEngineType() {
        return EngineType.FIX;
    }

    @Override
    protected void configureFix(FixEngine engine, List<FixSession> sessions) {
        configureEngine(engine, sessions);
    }

    @Override
    protected int runFix(FixEngine engine, List<FixSession> sessions) throws Exception {
        log.info("Acceptor started. Press Ctrl+C to stop.");

        // Run as daemon - wait indefinitely
        while (isRunning()) {
            Thread.sleep(1000);
        }

        return 0;
    }

    public static void main(String[] args) {
        int exitCode = new CommandLine(new SampleAcceptor()).execute(args);
        System.exit(exitCode);
    }
}
