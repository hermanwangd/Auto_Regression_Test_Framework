package com.specdriven.regression.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HtmlReportOutputSafetyTest {
    private static final Path SAMPLES = Path.of("samples/40-evidence-reporting/evidence_hardening");
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir Path temporary;

    @Test
    void existingEvidenceCannotBeReplacedByTheReport() throws Exception {
        Path run = temporary.toRealPath();
        Path evidence = Files.writeString(run.resolve("assertion.html"), "original assertion evidence");
        ObjectNode document = (ObjectNode) JSON.readTree(SAMPLES.resolve("valid_result.json").toFile());
        document.putNull("evidence_index_ref");
        document.withArray("evidence_refs").add("assertion.html");
        Path result = run.resolve("result.json");
        JSON.writeValue(result.toFile(), document);

        assertThat(report(result, evidence)).isOne();
        assertThat(Files.readString(evidence)).isEqualTo("original assertion evidence");
        assertThat(report(result, run.resolve("review.html"))).isZero();
    }

    @Test
    void rejectsLinkedParentBeforeCreatingMissingDirectories() throws Exception {
        Path root = temporary.toRealPath();
        Path realParent = Files.createDirectory(root.resolve("actual"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), realParent);

        assertThat(report(SAMPLES.resolve("valid_result.json"), alias.resolve("missing/report.html"))).isOne();
        assertThat(realParent.resolve("missing")).doesNotExist();
    }

    @Test
    void failedEvidenceMaskingPublishesOnlyTheWithheldNotice() throws Exception {
        Path html = temporary.toRealPath().resolve("masked.html");

        assertThat(report(SAMPLES.resolve("invalid_secret_leak_result.json"), html)).isOne();
        assertThat(Files.readString(html)).contains("Evidence masking failed")
                .doesNotContain("raw-secret-value", "RUN-EVIDENCE-001", "href=");
    }

    @Test
    void unindexedFailureRedactsSensitiveDiagnosticsAndPreservesOrdinaryDetails() throws Exception {
        Path run = temporary.toRealPath();
        ObjectNode document = (ObjectNode) JSON.readTree(SAMPLES.resolve("valid_result.json").toFile());
        document.putNull("evidence_index_ref");
        document.put("status", "failed");
        document.withArray("test_results").forEach(row -> ((ObjectNode) row).put("status", "failed"));
        document.putObject("failure").put("code", "ASSERTION_FAILED").put("classification", "VERIFICATION_FAILED")
                .put("reason", "password=sample-sensitive-value").put("owner_action", "Review assertion output");
        Path result = run.resolve("result.json");
        JSON.writeValue(result.toFile(), document);
        Path html = run.resolve("report.html");

        assertThat(report(result, html)).isZero();
        assertThat(Files.readString(html)).contains("Review assertion output", "[MASKED]")
                .doesNotContain("sample-sensitive-value");
    }

    private static int report(Path result, Path output) {
        try (PrintStream sink = new PrintStream(OutputStream.nullOutputStream())) {
            return new RegressionCommand(new ProductRepoService(), new ReleasePackageService()).execute(
                    new String[]{"report", "--result", result.toString(), "--format", "html", "--out", output.toString()},
                    sink, sink);
        }
    }
}
