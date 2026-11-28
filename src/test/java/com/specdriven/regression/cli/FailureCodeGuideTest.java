package com.specdriven.regression.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class FailureCodeGuideTest {

    @Test
    void knownFailureCodeReturnsActionableOfflineExplanation() {
        Result result = execute("explain", "--failure-code", "JDBC_SQL_NOT_APPROVED");

        assertThat(result.exit()).isZero();
        assertThat(result.stderr()).isBlank();
        assertThat(result.stdout())
                .contains("failure_code: JDBC_SQL_NOT_APPROVED")
                .contains("outcome: BLOCKED_BEFORE_PROVIDER_IO")
                .contains("meaning:")
                .contains("common_causes:")
                .contains("next_action:")
                .contains("reference: docs/09-operations/driver_setup.md#external-sql-approval");
    }

    @Test
    void missingOrMalformedCodeFailsAsUsageError() {
        assertThat(execute("explain").exit()).isEqualTo(2);
        assertThat(execute("explain", "--failure-code", "bad-code").exit()).isEqualTo(2);
    }

    @Test
    void unknownCodeDoesNotInventAnExplanation() {
        Result result = execute("explain", "--failure-code", "UNKNOWN_FAILURE_CODE");

        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.stderr()).contains("Unknown failure code").contains("Use the exact code");
    }

    @Test
    void sharedFindingPresentationAddsGuideWithoutReplacingExistingFields() {
        ContractFinding finding = new ContractFinding(
                "suite.yaml",
                "status",
                "lifecycle_not_execution_eligible",
                "",
                "",
                "",
                "",
                "Complete owner review before execution.");
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        RegressionCommand.printContractFindings(new PrintStream(output, true, StandardCharsets.UTF_8), List.of(finding));

        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("reason: lifecycle_not_execution_eligible")
                .contains("failure_code: VALIDATION_LIFECYCLE_NOT_EXECUTION_ELIGIBLE")
                .contains("meaning:")
                .contains("owner_action: Complete owner review before execution.")
                .contains("reference: docs/09-operations/test_framework_user_guide.md");
    }

    private Result execute(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService())
                .execute(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exit, String stdout, String stderr) {}
}
