package com.specdriven.regression.fixture;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class SharedSitDataSemanticKeyTest {
    @Test void semanticKeyMatchesIndependentGoldenVector() throws Exception {
        var json = new ObjectMapper();
        var contract = json.createObjectNode().put("contract_version", "shared-sit-data.v1");
        var source = json.createObjectNode().put("lock_sha256", "0".repeat(64))
                .put("composition_root_version", "1".repeat(40));
        source.putArray("artifacts");
        var run = json.createObjectNode().put("run_id", "r").put("run_namespace", "n").put("scope", "CONTRACT");

        assertThat(SharedSitDataContractValidator.semanticKey(contract, source, run))
                .isEqualTo("52691196831130916461027f1d58f624d31721513408d9b57fab0e3b628213d3");
    }
}
