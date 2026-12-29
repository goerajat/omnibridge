@echo off
setlocal EnableDelayedExpansion

REM ==========================================================================
REM Session Test Script, QuickFIX/J counterparty
REM Runs the QuickFIX/J reference acceptor, then session tester (using our FIX engine as
REM initiator) against it, so the engine's session behaviour is checked against a
REM third-party engine and not only against itself
REM Usage: run-session-test-quickfix.bat [test-names] [report-format]
REM   test-names: comma-separated test names or 'all' (default: all)
REM   report-format: text, json, or html (default: text)
REM ==========================================================================

set SCRIPT_DIR=%~dp0
cd /d "%SCRIPT_DIR%..\..\"

set ACCEPTOR_JAR=
for /f "delims=" %%i in ('dir /b protocols\fix\reference-tester\target\reference-tester-*-all.jar 2^>nul') do set ACCEPTOR_JAR=protocols\fix\reference-tester\target\%%i
set TESTER_JAR=
for /f "delims=" %%i in ('dir /b protocols\fix\session-tester\target\session-tester-*-all.jar 2^>nul') do set TESTER_JAR=protocols\fix\session-tester\target\%%i

REM Check if jars exist
if not exist "%ACCEPTOR_JAR%" (
    echo ERROR: Acceptor jar not found at %ACCEPTOR_JAR%
    echo Please run 'mvn install -DskipTests' first.
    exit /b 1
)
if not exist "%TESTER_JAR%" (
    echo ERROR: Session tester jar not found at %TESTER_JAR%
    echo Please run 'mvn install -DskipTests' first.
    exit /b 1
)

REM Default parameters
set TESTS=all
set REPORT_FORMAT=text
if not "%~1"=="" set TESTS=%~1
if not "%~2"=="" set REPORT_FORMAT=%~2

echo ==========================================================================
echo FIX Session Test Suite (against QuickFIX/J acceptor)
echo ==========================================================================
echo Acceptor JAR: %ACCEPTOR_JAR%
echo Tester JAR: %TESTER_JAR%
echo Tests: %TESTS%
echo Report Format: %REPORT_FORMAT%
echo ==========================================================================

REM JVM options for Chronicle Queue (Java 17+)
set CHRONICLE_OPTS=--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED --add-opens java.base/jdk.internal.misc=ALL-UNNAMED --add-exports java.base/jdk.internal.misc=ALL-UNNAMED --add-exports java.base/jdk.internal.ref=ALL-UNNAMED --add-exports java.base/sun.nio.ch=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED

REM Start acceptor in background
echo.
echo Starting QuickFIX/J acceptor in background...
start "" /b java -jar "%ACCEPTOR_JAR%" acceptor --port 9880 --sender EXCHANGE --target CLIENT --daemon > quickfix-acceptor-session-test.log 2>&1

REM Wait for acceptor to start
echo Waiting for acceptor to start...
set ACCEPTOR_READY=0
for /L %%i in (1,1,30) do (
    if !ACCEPTOR_READY!==0 (
        powershell -NoProfile -Command "if (Get-NetTCPConnection -LocalPort 9880 -State Listen -ErrorAction SilentlyContinue) { exit 0 } else { exit 1 }" >nul 2>&1
        if !ERRORLEVEL!==0 (
            set ACCEPTOR_READY=1
            echo Acceptor is ready on port 9880
        ) else (
            powershell -NoProfile -Command "Start-Sleep -Milliseconds 500" >nul 2>&1
        )
    )
)

if !ACCEPTOR_READY!==0 (
    echo ERROR: Acceptor failed to start within 30 seconds
    echo Check quickfix-acceptor-session-test.log for details
    type quickfix-acceptor-session-test.log
    goto :cleanup
)

REM Small delay to ensure acceptor is fully initialized
powershell -NoProfile -Command "Start-Sleep -Seconds 2" >nul 2>&1

REM Run session tester
echo.
echo Running Session Tester (FIX Engine)...
echo ==========================================================================
echo.
java %CHRONICLE_OPTS% -jar "%TESTER_JAR%" --host localhost --port 9880 --sender CLIENT --target EXCHANGE --tests %TESTS% --report-format %REPORT_FORMAT%

set TEST_EXIT_CODE=%ERRORLEVEL%

:cleanup
REM Cleanup: Kill acceptor process
echo.
echo Stopping acceptor...

REM Find and kill Java process listening on port 9880
for /f "tokens=5" %%a in ('netstat -aon ^| findstr ":9880.*LISTENING" 2^>nul') do (
    taskkill /PID %%a /F >nul 2>&1
)

echo ==========================================================================
echo.
echo SUMMARY
echo ==========================================================================
if defined TEST_EXIT_CODE (
    if !TEST_EXIT_CODE!==0 (
        echo Result: ALL TESTS PASSED
    ) else (
        echo Result: SOME TESTS FAILED
    )
) else (
    echo Result: TEST ABORTED
    set TEST_EXIT_CODE=1
)
echo ==========================================================================
echo Acceptor log: quickfix-acceptor-session-test.log
echo ==========================================================================

REM Expand before endlocal discards the variable
endlocal & exit /b %TEST_EXIT_CODE%
