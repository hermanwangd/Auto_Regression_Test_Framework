package com.specdriven.regression.provider.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import com.specdriven.regression.provider.runtime.ProviderExecutionContext;
import com.specdriven.regression.provider.runtime.ProviderOperationRequest;
import com.specdriven.regression.report.FailureCodeGuide;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JdbcAgentApprovalGuidanceTest {
    @TempDir
    Path tempDir;

    @Test
    void agentTaskFiveSqlApprovalMismatchIsAnActionableStopBeforeDriverLoading() throws Exception {
        Path sql = tempDir.resolve("suite/queries/order_exists.sql");
        Files.createDirectories(sql.getParent());
        Files.writeString(sql, "SELECT 1\n");
        var environment = new java.util.HashMap<String, String>();
        environment.put("JDBC_CONNECTION", "jdbc:oracle:fixture");
        var loads = new java.util.concurrent.atomic.AtomicInteger();
        var loader = new JdbcDriverLoader() {
            @Override public LoadResult load(String selected, JdbcDriverDiscovery.DiscoveryResult discovery) {
                loads.incrementAndGet();
                return new LoadResult(false, "TEST_DRIVER_REACHED", "Recorder reached", "Test fixture");
            }
        };
        var runtime = new JdbcProviderRuntime(environment::get, JdbcDriverDiscovery.missing(tempDir), loader);
        var context = new ProviderExecutionContext("db", "jdbc", "external", "native", tempDir.resolve("suite"),
                tempDir.resolve("run"), Map.of(), Map.of(), Map.of("dialect", "oracle",
                        "connection", Map.of("secret_ref", "env://JDBC_CONNECTION")));
        var request = new ProviderOperationRequest("db_query",
                List.of(Map.of("bind_as", "query_ref", "ref", "queries/order_exists.sql")), Map.of());

        var failure = runtime.execute(context, request).failure();
        var guide = FailureCodeGuide.find(failure.code()).orElseThrow();

        assertThat(failure.code()).isEqualTo("JDBC_SQL_NOT_APPROVED");
        assertThat(guide.outcome()).isEqualTo("BLOCKED_BEFORE_PROVIDER_IO");
        assertThat(guide.nextAction()).contains("Review the SQL independently");
        assertThat(loads.get()).isZero();
    }
}
