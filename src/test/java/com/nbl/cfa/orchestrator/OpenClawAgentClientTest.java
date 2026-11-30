package com.nbl.cfa.orchestrator;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;

class OpenClawAgentClientTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void parsesJsonFromOpenClawCli() throws Exception {
        Path fakeCli = createScript("""
                @echo off
                echo OpenClaw banner
                echo {"ok":true,"status":"completed"}
                """);

        OpenClawAgentClient client =
                new OpenClawAgentClient(fakeCli.toString(), 10, jsonMapper);

        AgentInvocationResult result = client.call(
                "triage",
                new AgentTask(
                        "test-1",
                        "triage",
                        Map.of("repo", "nblfrommars/ci-sandbox")));

        assertFalse(result.timedOut());
        assertEquals(0, result.exitCode());
        assertNotNull(result.payload());
        assertTrue(result.payload().get("ok").asBoolean());
        assertEquals("completed", result.payload().get("status").asText());
    }

    @Test
    void sendsTaskOnStdinAndUsesAgentStatusRatherThanGatewayStatus() throws Exception {
        Path fakeCli = createScript("""
                @echo off
                if not "%4"=="--message-file" exit /b 8
                if not "%5"=="-" exit /b 9
                more > "%~dp0prompt.txt"
                findstr /C:"stdin-check" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 10
                findstr /C:"Return exactly one JSON object" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 11
                echo diagnostic {not JSON} 1>&2
                echo {"status":"ok","result":{"payloads":[{"text":"{\\"status\\":\\"failed\\"}"}]}}
                """);
        OpenClawAgentClient client = new OpenClawAgentClient(fakeCli.toString(), 10, jsonMapper);

        AgentInvocationResult result = client.call("deploy",
                new AgentTask("stdin-check", "deploy", Map.of("env", "staging")));

        assertEquals(0, result.exitCode());
        assertNotNull(result.payload());
        assertEquals("failed", result.payload().path("status").asText());
        assertTrue(result.rawOutput().contains("diagnostic"));
    }

    @Test
    void sendsTestReplyContractOnStdin() throws Exception {
        Path fakeCli = createScript("""
                @echo off
                more > "%~dp0prompt.txt"
                findstr /C:"Return exactly one JSON object" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 11
                findstr /C:"testgen-mcp__run_tests confirms Playwright passed" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 12
                findstr /C:"app/src/Counter.tsx" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 13
                findstr /C:"relative page.goto paths" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 14
                findstr /C:"response output must be a JSON object" "%~dp0prompt.txt" > nul
                if errorlevel 1 exit /b 15
                echo {"status":"ok","result":{"payloads":[{"text":"{\\"task_id\\":\\"run-test\\",\\"status\\":\\"ok\\",\\"output\\":{\\"passed\\":true,\\"failures\\":[]},\\"summary\\":\\"Playwright passed\\"}"}]}}
                """);
        OpenClawAgentClient client = new OpenClawAgentClient(fakeCli.toString(), 10, jsonMapper);

        AgentInvocationResult result = client.call("test", new AgentTask("run-test", "test", Map.of(
                "head_sha", "f".repeat(40), "changed_files", java.util.List.of("app/src/Counter.tsx"),
                "diff_summary", "Modified counter component")));

        assertEquals(0, result.exitCode());
        assertNotNull(result.payload());
        assertEquals("run-test", result.payload().path("task_id").asText());
        assertTrue(result.payload().path("output").path("passed").asBoolean());
    }

    @Test
    void rejectsInvalidAgentId() {
        OpenClawAgentClient client =
                new OpenClawAgentClient("openclaw.cmd", 10, jsonMapper);

        assertThrows(
                IllegalArgumentException.class,
                () -> client.call(
                        "triage;del",
                        new AgentTask("test-2", "triage", Map.of())));
    }

    @Test
    void returnsCliFailure() throws Exception {
        Path fakeCli = createScript("""
                @echo off
                exit /b 7
                """);

        OpenClawAgentClient client =
                new OpenClawAgentClient(fakeCli.toString(), 10, jsonMapper);

        AgentInvocationResult result = client.call(
                "triage",
                new AgentTask("test-3", "triage", Map.of()));

        assertFalse(result.timedOut());
        assertEquals(7, result.exitCode());
    }

    @Test
    void timesOutLongRunningCli() throws Exception {
        Path fakeCli = createScript("""
                @echo off
                ping 127.0.0.1 -n 8 > nul
                echo {"ok":true}
                """);

        OpenClawAgentClient client =
                new OpenClawAgentClient(fakeCli.toString(), 1, jsonMapper);

        AgentInvocationResult result = client.call(
                "triage",
                new AgentTask("test-4", "triage", Map.of()));

        assertTrue(result.timedOut());
        assertEquals(-1, result.exitCode());
    }

    @TempDir
    Path tempDir;

    private Path createScript(String content) throws Exception {
        Path script = tempDir.resolve("fake-openclaw.cmd");
        Files.writeString(script, content.replace("\n", "\r\n"));
        return script.toAbsolutePath();
    }
}
