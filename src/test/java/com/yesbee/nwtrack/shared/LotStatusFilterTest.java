package com.yesbee.nwtrack.shared;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LotStatusFilterTest {
    @Test
    void givenNoStatusWhenParsingThenFilteringIsOmitted() {
        assertThat(LotStatusFilter.parse(null).values()).isEmpty();
        assertThat(LotStatusFilter.parse(List.of()).predicate("l.status")).isEqualTo("true");
    }

    @Test
    void givenRepeatedAndCommaSeparatedStatusesWhenParsingThenValuesAreTrimmedAndDeduplicated() {
        var filter = LotStatusFilter.parse(List.of(" READY,DISPATCHED ", "IN_PROCESS", "READY"));
        assertThat(filter.values()).containsExactly("READY", "DISPATCHED", "IN_PROCESS");
        assertThat(filter.predicate("l.status")).isEqualTo("l.status in (?,?,?)");
    }

    @Test
    void givenInvalidOrEmptyValuesWhenParsingThenTheEntireFilterIsRejected() {
        for (String value : List.of("", " ", "ready", "DRAFT", "UNKNOWN", "READY,", ",READY", "READY,,IN_PROCESS", "READY,unknown")) {
            assertThatThrownBy(() -> LotStatusFilter.parse(List.of(value)))
                    .as(value).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> LotStatusFilter.parse(Arrays.asList("READY", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void givenEverySupportedStatusWhenParsingThenAllAreAccepted() {
        assertThat(LotStatusFilter.parse(List.of("READY,DISPATCHED,AT_STATION,IN_PROCESS,IN_STORAGE,AT_QC,READY_FOR_DISPATCH,COMPLETED,CANCELLED")).values())
                .hasSize(9);
    }
}
