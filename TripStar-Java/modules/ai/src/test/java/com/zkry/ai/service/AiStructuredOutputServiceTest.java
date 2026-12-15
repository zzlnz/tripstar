package com.zkry.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** JSON 缺括号修复：只补结构，不改内容。 */
class AiStructuredOutputServiceTest {

    @Test
    void keepsValidJsonUnchanged() {
        String json = "{\"a\":1,\"b\":[{\"c\":\"x}\"}]}";

        assertThat(AiStructuredOutputService.repairJsonPayload(json)).isEqualTo(json);
    }

    @Test
    void closesMissingObjectBraceBeforeArrayClose() {
        String broken = "{\"route_options\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"]}";

        String repaired = AiStructuredOutputService.repairJsonPayload(broken);

        assertThat(repaired).isEqualTo("{\"route_options\":[{\"id\":\"a\"},{\"id\":\"b\"},{\"id\":\"c\"}]}");
    }

    @Test
    void closesTruncatedNestedStructures() {
        String broken = "{\"a\":[{\"x\":1}";

        assertThat(AiStructuredOutputService.repairJsonPayload(broken))
            .isEqualTo("{\"a\":[{\"x\":1}]}");
    }
}
