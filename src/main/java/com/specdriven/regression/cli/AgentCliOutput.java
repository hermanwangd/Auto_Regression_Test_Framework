package com.specdriven.regression.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
import com.specdriven.regression.contract.v03.V03OutputRedactor;
import com.specdriven.regression.report.FailureCodeGuide;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Stable, bounded JSON transport for non-interactive agents. */
final class AgentCliOutput {
    static final String SCHEMA_VERSION = "agent-cli.v1";
    static final int MAX_FINDINGS = 64;
    static final int MAX_STEPS = 128;
    static final int MAX_CLEANUP_FAILURES = 32;
    private static final int MAX_DIAGNOSTIC_CHARS = 2048;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AgentCliOutput() {}

    record BoundedMaps(List<Map<String, Object>> values, boolean truncated) {
        static BoundedMaps of(List<Map<String, Object>> values, int limit) {
            return new BoundedMaps(List.copyOf(values.subList(0, Math.min(values.size(), limit))), values.size() > limit);
        }
    }

    static int usage(String command, String message, PrintStream out, PrintStream err) {
        return emit(command, "usage_error", Map.of(), List.of(), Map.of(),
                primaryFailure("CLI_USAGE_ERROR", "USAGE_ERROR", message,
                        "Correct the invocation; no provider operation was attempted."),
                false, 2, out, err);
    }

    static int failure(String command, String status, String code, String category, String message,
            String ownerAction, int exit, PrintStream out, PrintStream err) {
        return emit(command, status, Map.of(), List.of(), Map.of(),
                primaryFailure(code, category, message, ownerAction), false, exit, out, err);
    }

    static int emit(String command, String status, Map<String, Object> data, List<ContractFinding> findings,
            Map<String, Object> artifacts, Map<String, Object> primaryFailure, boolean truncated, int exit,
            PrintStream out, PrintStream err) {
        List<Map<String, Object>> mappedFindings = new ArrayList<>();
        for (int index = 0; index < Math.min(findings.size(), MAX_FINDINGS); index++) {
            mappedFindings.add(finding(findings.get(index)));
        }
        Map<String, Object> primary = primaryFailure.isEmpty() && !findings.isEmpty()
                ? primaryFailure(findings.get(0).failureCode(), findings.get(0).category(), findings.get(0).reason(),
                        findings.get(0).ownerAction())
                : primaryFailure;
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", SCHEMA_VERSION);
        response.put("command", command);
        response.put("status", status);
        response.put("data", data);
        response.put("primary_failure", primary);
        response.put("findings", mappedFindings);
        response.put("artifacts", artifacts);
        response.put("truncated", truncated || findings.size() > MAX_FINDINGS);
        try {
            out.println(MAPPER.writeValueAsString(response));
            return exit;
        } catch (IOException error) {
            err.println("agent_json_status: failed");
            err.println("owner_action: Inspect the JSON serialization failure without retrying provider execution.");
            return 1;
        }
    }

    static Map<String, Object> finding(ContractFinding finding) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("file_path", text(finding.filePath()));
        value.put("field_path", text(finding.fieldPath()));
        value.put("reason", diagnostic(finding.reason()));
        value.put("failure_code", text(finding.failureCode()));
        value.put("category", text(finding.category()));
        value.put("provider_id", text(finding.providerId()));
        value.put("provider_type", text(finding.providerType()));
        value.put("profile", text(finding.profile()));
        value.put("operation", text(finding.operation()));
        value.put("original_cause", diagnostic(finding.originalCause()));
        value.put("owner_action", diagnostic(finding.ownerAction()));
        addGuide(value, finding.failureCode());
        return value;
    }

    static Map<String, Object> primaryFailure(Map<String, Object> failure) {
        return primaryFailure(text(failure.get("code")), text(failure.get("classification")),
                text(failure.get("reason")), text(failure.get("owner_action")));
    }

    static Map<String, Object> primaryFailure(String code, String category, String message, String ownerAction) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("failure_code", text(code));
        value.put("category", text(category));
        value.put("message", diagnostic(message));
        value.put("owner_action", diagnostic(ownerAction));
        addGuide(value, code);
        return value;
    }

    static BoundedMaps cleanupFailures(Path resultJson) {
        if (resultJson == null || !Files.isRegularFile(resultJson)) return new BoundedMaps(List.of(), false);
        try {
            JsonNode failures = MAPPER.readTree(resultJson.toFile()).get("cleanup_failures");
            if (failures == null || !failures.isArray()) return new BoundedMaps(List.of(), false);
            List<Map<String, Object>> values = new ArrayList<>();
            for (int index = 0; index < Math.min(failures.size(), MAX_CLEANUP_FAILURES); index++) {
                JsonNode failure = failures.get(index);
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("test_case_id", failure.path("test_case_id").asText(""));
                value.put("step_id", failure.path("step_id").asText(""));
                value.put("failure_code", failure.path("failure_code").asText(""));
                String reason = failure.path("reason").asText("");
                value.put("message", diagnostic(reason.isBlank() ? failure.path("message").asText("") : reason));
                value.put("owner_action", diagnostic(failure.path("owner_action").asText("")));
                values.add(value);
            }
            return new BoundedMaps(List.copyOf(values), failures.size() > MAX_CLEANUP_FAILURES);
        } catch (IOException | RuntimeException error) {
            return new BoundedMaps(List.of(), false);
        }
    }

    static BoundedMaps boundedSteps(List<Map<String, Object>> steps) {
        return BoundedMaps.of(steps, MAX_STEPS);
    }

    static String path(Path path) {
        return path == null ? "" : path.toAbsolutePath().normalize().toString();
    }

    static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    private static void addGuide(Map<String, Object> value, String code) {
        FailureCodeGuide.find(text(code)).ifPresentOrElse(explanation -> {
            value.put("outcome", explanation.outcome());
            value.put("meaning", explanation.meaning());
            value.put("common_causes", explanation.commonCauses());
            value.put("next_action", explanation.nextAction());
            value.put("reference", explanation.reference());
        }, () -> {
            value.put("outcome", "");
            value.put("meaning", "");
            value.put("common_causes", List.of());
            value.put("next_action", "");
            value.put("reference", "");
        });
    }

    private static String diagnostic(String value) {
        String masked = V03OutputRedactor.redactProviderDiagnostic(text(value));
        return masked.length() <= MAX_DIAGNOSTIC_CHARS
                ? masked
                : masked.substring(0, MAX_DIAGNOSTIC_CHARS) + "... [truncated]";
    }
}
