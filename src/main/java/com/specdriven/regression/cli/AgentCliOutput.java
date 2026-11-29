package com.specdriven.regression.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
import com.specdriven.regression.contract.ResultDocumentReader;
import com.specdriven.regression.contract.v03.V03OutputRedactor;
import com.specdriven.regression.evidence.EvidenceHardeningService;
import com.specdriven.regression.report.FailureCodeGuide;
import java.io.IOException;
import java.io.PrintStream;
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
    private static final String TRUNCATION_MARKER = "... [truncated]";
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
        Map<String, Object> primary = exit != 0 && primaryFailure.isEmpty() && !findings.isEmpty()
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
            out.write(MAPPER.writeValueAsBytes(response));
            out.write('\n');
            if (!out.checkError()) return exit;
        } catch (IOException error) {
            // A broken output stream and a serialization error both prevent delivering the envelope.
        }
        err.println("agent_json_status: failed");
        err.println("owner_action: Inspect the JSON output failure without retrying provider execution.");
        return 1;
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

    static Map<String, Object> primaryFailure(String code, String category, String message, String ownerAction) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("failure_code", text(code));
        value.put("category", text(category));
        value.put("message", diagnostic(message));
        value.put("owner_action", diagnostic(ownerAction));
        addGuide(value, code);
        return value;
    }

    record RuntimeDiagnostics(Map<String, Object> primaryFailure, BoundedMaps cleanupFailures,
            boolean readable, boolean maskingFailed) {}

    static RuntimeDiagnostics runtimeDiagnostics(Path resultJson) {
        BoundedMaps empty = new BoundedMaps(List.of(), false);
        if (resultJson == null) return new RuntimeDiagnostics(Map.of(), empty, true, false);
        try {
            ResultDocumentReader.Document snapshot = ResultDocumentReader.read(resultJson);
            Map<String, Object> result = snapshot.fields();
            if (result.isEmpty()) throw new IOException("Missing canonical result fields");
            if (!new EvidenceHardeningService().validateResult(resultJson, snapshot).maskingPassed()) {
                return new RuntimeDiagnostics(primaryFailure("SECRET_GUARDRAIL_ERROR", "SECURITY_ERROR",
                        "Evidence masking failed. Run details were withheld.",
                        "Correct the masking findings before sharing evidence."), empty, true, true);
            }
            Map<String, Object> primary = Map.of();
            if (result.get("failure") instanceof Map<?, ?> failure && !text(failure.get("code")).isBlank()) {
                String category = text(failure.get("classification"));
                primary = primaryFailure(text(failure.get("code")),
                        category.isBlank() ? text(failure.get("category")) : category,
                        text(failure.get("reason")), text(failure.get("owner_action")));
            }
            return new RuntimeDiagnostics(primary, cleanupFailures(result.get("cleanup_failures")), true, false);
        } catch (IOException | RuntimeException error) {
            return new RuntimeDiagnostics(primaryFailure("RESULT_EVIDENCE_UNAVAILABLE", "EVIDENCE_ERROR",
                    "The run diagnostics could not be read.", "Inspect the canonical artifacts before retrying."),
                    empty, false, false);
        }
    }

    private static BoundedMaps cleanupFailures(Object rows) throws IOException {
        if (rows == null) return new BoundedMaps(List.of(), false);
        if (!(rows instanceof List<?> failures)) throw new IOException("Invalid cleanup failure list");
        List<Map<String, Object>> values = new ArrayList<>();
        for (int index = 0; index < Math.min(failures.size(), MAX_CLEANUP_FAILURES); index++) {
            if (!(failures.get(index) instanceof Map<?, ?> failure)) throw new IOException("Invalid cleanup failure");
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("test_case_id", text(failure.get("test_case_id")));
            value.put("step_id", text(failure.get("step_id")));
            value.put("failure_code", text(failure.get("failure_code")));
            String reason = text(failure.get("reason"));
            value.put("message", diagnostic(reason.isBlank() ? text(failure.get("message")) : reason));
            value.put("owner_action", diagnostic(text(failure.get("owner_action"))));
            values.add(value);
        }
        return new BoundedMaps(List.copyOf(values), failures.size() > MAX_CLEANUP_FAILURES);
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
        if (masked.length() <= MAX_DIAGNOSTIC_CHARS) return masked;
        int end = MAX_DIAGNOSTIC_CHARS - TRUNCATION_MARKER.length();
        if (Character.isHighSurrogate(masked.charAt(end - 1))) end--;
        return masked.substring(0, end) + TRUNCATION_MARKER;
    }
}
