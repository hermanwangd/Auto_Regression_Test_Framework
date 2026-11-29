package com.specdriven.regression.report;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** Small checked-in diagnostic guide; it never calls an LLM or external service. */
public final class FailureCodeGuide {
    private static final Pattern CODE = Pattern.compile("[A-Z][A-Z0-9_]{2,127}");

    public record Explanation(String outcome, String meaning, List<String> commonCauses,
            String nextAction, String reference) {}

    private static final Map<String, Explanation> ENTRIES = Map.ofEntries(
            entry("JDBC_SQL_NOT_APPROVED", "BLOCKED_BEFORE_PROVIDER_IO",
                    "The runner has not approved the exact SQL bytes for this external database operation.",
                    List.of("SQL changed after review", "The approval names a different operation, dialect or connection"),
                    "Review the SQL independently and add the exact digest to REGRESS_JDBC_APPROVED_SQL_SHA256.",
                    "docs/09-operations/driver_setup.md#external-sql-approval"),
            entry("MISSING_BINDING_KEY", "BLOCKED_BEFORE_PROVIDER_IO",
                    "A required target binding is absent from the selected Env_Profile.",
                    List.of("The wrong profile was selected", "The binding key is missing or misspelled"),
                    "Add the binding declared by the Provider Contract, then repeat validate and dry-run.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("CONFIGURATION_MISSING_REQUIRED_BINDING_KEY", "BLOCKED_BEFORE_PROVIDER_IO",
                    "A required target binding is absent from the selected Env_Profile.",
                    List.of("The wrong profile was selected", "The binding key is missing or misspelled"),
                    "Add the binding declared by the Provider Contract, then repeat validate and dry-run.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("UNSUPPORTED_OPERATION", "BLOCKED_BEFORE_PROVIDER_IO",
                    "The selected operation is not declared or not executable for this provider.",
                    List.of("The operation is not in the Provider Contract", "The provider is contract-only"),
                    "Use a supported operation or migrate to an executable provider contract.",
                    "docs/09-operations/provider_support_matrix.md"),
            entry("PROVIDER_TIMEOUT", "EXECUTION_FAILED",
                    "A provider exceeded its bounded operation or response deadline.",
                    List.of("The SUT is slow or unavailable", "A peer is not completing the protocol"),
                    "Check provider health and timing evidence; correct the cause before retrying.",
                    "docs/09-operations/troubleshooting.md"),
            entry("PROVIDER_UNAVAILABLE", "EXECUTION_FAILED",
                    "The selected provider could not establish or retain a required connection.",
                    List.of("The service is stopped", "The endpoint or network route is unavailable"),
                    "Check the authorized endpoint and service readiness before retrying.",
                    "docs/09-operations/troubleshooting.md"),
            entry("ASSERTION_FAILED", "VERIFICATION_FAILED",
                    "The observed output does not satisfy the declared assertion.",
                    List.of("Expected and actual values differ", "The result shape or numeric value is outside the contract"),
                    "Compare the bounded expected/actual evidence and correct the product or reviewed oracle.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("SECRET_RESOLUTION_ERROR", "BLOCKED_BEFORE_PROVIDER_IO",
                    "A required secret reference is missing, invalid or could not be resolved safely.",
                    List.of("The runner environment variable is absent", "A raw value was supplied instead of an approved secret ref"),
                    "Supply the secret through the approved runner reference; never paste it into test artifacts.",
                    "SECURITY.md"),
            entry("SECRET_GUARDRAIL_ERROR", "EVIDENCE_BLOCKED",
                    "A result, configuration or evidence artifact contains an unapproved secret-like value.",
                    List.of("Sensitive output was not masked", "A raw credential was included in a result or log"),
                    "Remove or mask the value before validation, reporting or release review.",
                    "SECURITY.md"),
            entry("VALIDATION_LIFECYCLE_NOT_EXECUTION_ELIGIBLE", "BLOCKED_BEFORE_PROVIDER_IO",
                    "The test case has not been promoted to active for public execution.",
                    List.of("The case is draft, needs update, retired or has an invalid status"),
                    "Complete owner review and set status: active before validation or execution.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("EVIDENCE_VALIDATION_FAILED", "EVIDENCE_BLOCKED",
                    "The canonical result references missing, inconsistent or otherwise invalid evidence.",
                    List.of("An evidence file is missing", "Result and evidence identities or counts differ"),
                    "Restore the referenced evidence and rerun validate-evidence before reporting.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("MONGO_OPERATION_FAILED", "EXECUTION_FAILED",
                    "MongoDB did not complete the fixture operation after connection admission.",
                    List.of("The service closed the connection", "The database rejected the operation"),
                    "Review the primary and cleanup failures independently, then verify recovery before retrying.",
                    "docs/09-operations/test_framework_user_guide.md"),
            entry("S3_REQUEST_FAILED", "EXECUTION_FAILED",
                    "The S3-compatible service did not complete the requested object operation.",
                    List.of("The connection was interrupted", "Credentials, bucket access or object state changed"),
                    "Check the authorized endpoint, credentials and object versions before retrying.",
                    "docs/09-operations/test_framework_user_guide.md"));

    private FailureCodeGuide() {}

    public static Optional<Explanation> find(String code) {
        return code == null ? Optional.empty() : Optional.ofNullable(ENTRIES.get(code));
    }

    public static int explain(String code, PrintStream out, PrintStream err) {
        if (code == null || code.isBlank()) {
            err.println("Missing required option: --failure-code");
            return 2;
        }
        if (!CODE.matcher(code).matches()) {
            err.println("Use an exact uppercase failure code containing only letters, digits and underscores.");
            return 2;
        }
        Optional<Explanation> found = find(code);
        if (found.isEmpty()) {
            err.println("Unknown failure code: " + code);
            err.println("owner_action: Use the exact code from the result, or add a reviewed guide entry.");
            return 1;
        }
        Explanation value = found.get();
        out.println("failure_code: " + code);
        out.println("outcome: " + value.outcome());
        out.println("meaning: " + value.meaning());
        out.println("common_causes:");
        value.commonCauses().forEach(cause -> out.println("  - " + cause));
        out.println("next_action: " + value.nextAction());
        out.println("reference: " + value.reference());
        return 0;
    }

    private static Map.Entry<String, Explanation> entry(String code, String outcome, String meaning,
            List<String> causes, String nextAction, String reference) {
        return Map.entry(code, new Explanation(outcome, meaning, causes, nextAction, reference));
    }
}
