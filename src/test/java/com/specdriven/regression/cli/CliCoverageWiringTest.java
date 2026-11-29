package com.specdriven.regression.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import com.specdriven.regression.producttest.ProductTestHandoffService.InvocationRequirement;
import com.specdriven.regression.report.CanonicalCoverageReportResult;
import com.specdriven.regression.report.CoverageReportResult;
import com.specdriven.regression.report.CoverageReportService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CliCoverageWiringTest {
    @Test
    void suiteAndLegacyReportsUseTheSameCoverageService(@TempDir Path root) {
        var coverage = new CoverageReportService() {
            int suiteCalls;
            int legacyCalls;

            @Override
            public CanonicalCoverageReportResult projectCanonical(Path result, Path directory, Path catalog,
                    Path selection, Path authority, String expectedSha) {
                suiteCalls++;
                return super.projectCanonical(result, directory, catalog, selection, authority, expectedSha);
            }

            @Override
            public CoverageReportResult generate(Path packageRoot, String runId) {
                legacyCalls++;
                return new CoverageReportResult(true, 1, 1, 100, packageRoot.resolve("review"), List.of());
            }
        };
        var cli = new RegressionCommand(new ProductRepoService(), new ReleasePackageService(), coverage,
                InvocationRequirement.fromEnvironment(java.util.Map.of()));
        Path result = Path.of("samples/40-evidence-reporting/evidence_hardening/valid_result.json").toAbsolutePath();
        var buffer = new ByteArrayOutputStream();
        try (var output = new PrintStream(buffer)) {
            int suite = cli.execute(new String[]{"report", "--root", root.toString(), "--result", result.toString(),
                    "--coverage-dir", "coverage"}, output, output);
            int legacy = cli.execute(new String[]{"report", "--root", root.toString(), "--rp-id", "example",
                    "--run-id", "one"}, output, output);
            assertThat(List.of(suite, legacy)).as(buffer.toString()).containsExactly(0, 0);
        }
        assertThat(coverage.suiteCalls).isOne();
        assertThat(coverage.legacyCalls).isOne();
    }
}
