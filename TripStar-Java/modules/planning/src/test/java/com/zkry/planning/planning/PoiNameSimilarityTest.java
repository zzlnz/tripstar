package com.zkry.planning.planning;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 轻量语义向量：字符二元组余弦。 */
class PoiNameSimilarityTest {

    @Test
    void identicalNamesHaveFullSimilarity() {
        assertThat(PoiNameSimilarity.cosine("故宫", "故宫")).isEqualTo(1.0);
    }

    @Test
    void semanticVariantIsMoreSimilarThanUnrelatedName() {
        assertThat(PoiNameSimilarity.cosine("越秀公园", "越秀山公园")).isGreaterThan(0.5);
        assertThat(PoiNameSimilarity.cosine("人民公园", "人民广场")).isLessThan(0.5);
    }

    @Test
    void emptyNameHasZeroSimilarity() {
        assertThat(PoiNameSimilarity.cosine("", "故宫")).isZero();
        assertThat(PoiNameSimilarity.cosine(null, "故宫")).isZero();
    }
}
