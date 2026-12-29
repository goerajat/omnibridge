#!/bin/bash

# ==========================================================================
# Session Test Script, QuickFIX/J counterparty
# Runs the QuickFIX/J reference acceptor, then session tester (using our FIX engine as
# initiator) against it, so the engine's session behaviour is checked against a
# third-party engine and not only against itself
# Usage: run-session-test-quickfix.sh [test-names] [report-format]
#   test-names: comma-separated test names or 'all' (default: all)
#   report-format: text, json, or html (default: text)
# ==========================================================================

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR/../.."

ACCEPTOR_JAR=$(ls protocols/fix/reference-tester/target/reference-tester-*-all.jar 2>/dev/null | head -1)
TESTER_JAR=$(ls protocols/fix/session-tester/target/session-tester-*-all.jar 2>/dev/null | head -1)

# Check if jars exist
if [ ! -f "$ACCEPTOR_JAR" ]; then
    echo "ERROR: Acceptor jar not found at $ACCEPTOR_JAR"
    echo "Please run 'mvn install -DskipTests' first."
    exit 1
fi
if [ ! -f "$TESTER_JAR" ]; then
    echo "ERROR: Session tester jar not found at $TESTER_JAR"
    echo "Please run 'mvn install -DskipTests' first."
    exit 1
fi

# Default parameters
TESTS=${1:-all}
REPORT_FORMAT=${2:-text}

echo "=========================================================================="
echo "FIX Session Test Suite (against QuickFIX/J acceptor)"
echo "=========================================================================="
echo "Acceptor JAR: $ACCEPTOR_JAR"
echo "Tester JAR: $TESTER_JAR"
echo "Tests: $TESTS"
echo "Report Format: $REPORT_FORMAT"
echo "=========================================================================="

ACCEPTOR_PID=""

# Cleanup function
cleanup() {
    echo ""
    echo "Stopping acceptor..."
    if [ -n "$ACCEPTOR_PID" ] && kill -0 "$ACCEPTOR_PID" 2>/dev/null; then
        kill "$ACCEPTOR_PID" 2>/dev/null || true
        sleep 1
        kill -9 "$ACCEPTOR_PID" 2>/dev/null || true
    fi
    # Also kill any process on port 9880
    if command -v lsof &> /dev/null; then
        lsof -ti:9880 2>/dev/null | xargs -r kill -9 2>/dev/null || true
    elif command -v fuser &> /dev/null; then
        fuser -k 9880/tcp 2>/dev/null || true
    fi
}

trap cleanup EXIT

# JVM options for Chronicle Queue (Java 17+)
CHRONICLE_OPTS="--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-exports java.base/jdk.internal.misc=ALL-UNNAMED --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-exports java.base/sun.nio.ch=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED"

# Start acceptor in background
echo ""
echo "Starting QuickFIX/J acceptor in background..."
java -jar "$ACCEPTOR_JAR" acceptor --port 9880 --sender EXCHANGE --target CLIENT --daemon > quickfix-acceptor-session-test.log 2>&1 &
ACCEPTOR_PID=$!

# Wait for acceptor to start
echo "Waiting for acceptor to start..."
ACCEPTOR_READY=0
for i in {1..30}; do
    if nc -z localhost 9880 2>/dev/null || (echo >/dev/tcp/localhost/9880) 2>/dev/null; then
        ACCEPTOR_READY=1
        echo "Acceptor is ready on port 9880"
        break
    fi
    sleep 1
done

if [ $ACCEPTOR_READY -eq 0 ]; then
    echo "ERROR: Acceptor failed to start within 30 seconds"
    echo "Check quickfix-acceptor-session-test.log for details"
    cat quickfix-acceptor-session-test.log
    exit 1
fi

# Small delay to ensure acceptor is fully initialized
sleep 2

# Run session tester
echo ""
echo "Running Session Tester (FIX Engine)..."
echo "=========================================================================="
echo ""

TEST_EXIT_CODE=0
java $CHRONICLE_OPTS -jar "$TESTER_JAR" --host localhost --port 9880 --sender CLIENT --target EXCHANGE --tests $TESTS --report-format $REPORT_FORMAT || TEST_EXIT_CODE=$?

echo ""
echo "=========================================================================="
echo ""
echo "SUMMARY"
echo "=========================================================================="
if [ $TEST_EXIT_CODE -eq 0 ]; then
    echo "Result: ALL TESTS PASSED"
else
    echo "Result: SOME TESTS FAILED"
fi
echo "=========================================================================="
echo "Acceptor log: quickfix-acceptor-session-test.log"
echo "=========================================================================="

exit $TEST_EXIT_CODE
