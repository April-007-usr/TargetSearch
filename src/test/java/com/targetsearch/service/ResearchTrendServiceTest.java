package com.targetsearch.service;

import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ResearchTrendServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ResearchTrendService service = new ResearchTrendService(Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"), ZoneId.of("Asia/Shanghai")));
    private JsonNode row(int year, long count) { return json.createObjectNode().put("year", year).put("count", count).put("periodComplete", true); }
    private SourceResult source(List<JsonNode> rows) {
        return new SourceResult("pubmed-annual", SourceStatus.SUCCESS, true, 6, rows,
                json.createObjectNode().put("firstYear", 2020).put("lastYear", 2025).put("asOfDate", "2026-12-12"), List.of(), List.of());
    }
    private List<JsonNode> sixYears() { return new ArrayList<>(List.of(row(2020,10),row(2021,20),row(2022,30),row(2023,40),row(2024,50),row(2025,60))); }

    @Test void computesThreeYearMeansGrowthYoyAndPeakFromTheSameScopeWithoutMutatingEvidence() {
        SourceResult annual = source(sixYears()); String before = json.writeValueAsString(annual);
        var report = service.analyze(annual); var stats = report.statistics();
        assertEquals("COMPUTED", stats.path("status").asText());
        assertEquals(20, stats.at("/comparison/baselineWindow/annualMean").asDouble());
        assertEquals(50, stats.at("/comparison/recentWindow/annualMean").asDouble());
        assertEquals(150, stats.at("/comparison/percentageChange").asDouble());
        assertEquals(30, stats.at("/comparison/annualMeanDifference").asDouble());
        assertEquals("INCREASE", stats.at("/comparison/direction").asText());
        assertEquals(20, stats.at("/latestYearChange/percentageChange").asDouble());
        assertEquals("[2025]", stats.at("/peak/years").toString());
        assertEquals("pubmed-annual:6", stats.at("/peak/evidenceIds/0").asText());
        assertTrue(report.markdown().contains("[pubmed-annual:summary]")); assertTrue(report.markdown().contains("150"));
        assertEquals(before, json.writeValueAsString(annual));
    }

    @Test void zeroBaselineDoesNotProduceInfinityOrAnInventedPercentage() {
        var stats = service.analyze(source(List.of(row(2020,0),row(2021,0),row(2022,0),row(2023,1),row(2024,0),row(2025,2)))).statistics();
        assertTrue(stats.at("/comparison/percentageChange").isNull()); assertEquals("ZERO_BASELINE", stats.at("/comparison/reason").asText());
        assertEquals("INCREASE", stats.at("/comparison/direction").asText());
        assertTrue(stats.at("/latestYearChange/percentageChange").isNull());
        var zero = service.analyze(source(List.of(row(2020,0),row(2021,0),row(2022,0),row(2023,0),row(2024,0),row(2025,0))));
        assertEquals("COMPUTED", zero.statistics().path("status").asText());
        assertEquals("UNCHANGED", zero.statistics().at("/comparison/direction").asText());
        assertTrue(zero.markdown().contains("基期为零，不计算百分比"));
    }

    @Test void missingLatestYearDoesNotSlideTheRecentWindowBackOrFillZero() {
        var rows = sixYears(); rows.remove(5);
        var report = service.analyze(source(rows)); var stats = report.statistics();
        assertEquals("PARTIAL", stats.path("status").asText()); assertEquals("[2025]", stats.at("/coverage/missingYears").toString());
        assertEquals(2025, stats.at("/comparison/recentWindow/endYear").asInt());
        assertTrue(stats.at("/comparison/recentWindow/annualMean").isNull()); assertTrue(stats.at("/comparison/percentageChange").isNull());
        assertEquals(20, stats.at("/comparison/baselineWindow/annualMean").asDouble());
        assertEquals("[2024]", stats.at("/peak/years").toString());
        assertTrue(report.markdown().contains("观察到的峰值不等于未取得年份的全局峰值"));
    }

    @Test void missingOlderYearsCanPreserveACompleteRecentWindowButNotAComparison() {
        var rows = sixYears(); rows.remove(0);
        var stats = service.analyze(source(rows)).statistics();
        assertEquals(50, stats.at("/comparison/recentWindow/annualMean").asDouble());
        assertTrue(stats.at("/comparison/baselineWindow/annualMean").isNull());
        assertEquals("UNAVAILABLE", stats.at("/comparison/direction").asText());
    }

    @Test void excludesCurrentAndUnmarkedPartialYearsFromMeansAndPeak() {
        var rows = sixYears(); rows.add(row(2026,100000));
        var annual = source(rows); ((tools.jackson.databind.node.ObjectNode) annual.metadata()).put("lastYear", 2026);
        var stats = service.analyze(annual).statistics();
        assertEquals(2025, stats.path("lastYear").asInt()); assertEquals(60, stats.at("/peak/count").asLong());
        assertEquals("[2026]", stats.at("/coverage/excludedYears").toString());
        ((tools.jackson.databind.node.ObjectNode) rows.get(5)).remove("periodComplete");
        assertTrue(service.analyze(annual).statistics().at("/comparison/recentWindow/annualMean").isNull());
    }

    @Test void duplicateYearsAreRejectedAndOriginalUnsortedRecordIndicesArePreserved() {
        List<JsonNode> rows = new ArrayList<>(List.of(row(2025,60),row(2020,10),row(2022,30),row(2021,20),row(2024,50),row(2023,40)));
        assertEquals("pubmed-annual:1", service.analyze(source(rows)).statistics().at("/peak/evidenceIds/0").asText());
        rows.add(row(2023,900));
        var stats = service.analyze(source(rows)).statistics();
        assertEquals("[2023]", stats.at("/coverage/duplicateYears").toString());
        assertTrue(stats.at("/comparison/recentWindow/total").isNull()); assertEquals(60, stats.at("/peak/count").asLong());
    }

    @Test void longCountsDoNotOverflowAndGrowthUsesUnroundedTotals() {
        List<JsonNode> rows = new ArrayList<>(); for (int year=2020; year<=2025; year++) rows.add(row(year,Long.MAX_VALUE));
        var stats = service.analyze(source(rows)).statistics();
        assertEquals(BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(3)), stats.at("/comparison/recentWindow/total").bigIntegerValue());
        assertEquals(0, stats.at("/comparison/percentageChange").asDouble());
        var small = service.analyze(source(List.of(row(2020,0),row(2021,0),row(2022,1),row(2023,0),row(2024,0),row(2025,2)))).statistics();
        assertEquals(100, small.at("/comparison/percentageChange").asDouble());
    }

    @Test void invalidCountsAreNotTreatedAsZeroAndEmptyOrShortScopesCannotImplyACompleteComparison() {
        var rows = sixYears(); rows.set(5,json.createObjectNode().put("year",2025).put("count",-1).put("periodComplete",true));
        var stats = service.analyze(source(rows)).statistics();
        assertEquals("[6]", stats.at("/coverage/invalidRecordNumbers").toString()); assertTrue(stats.at("/comparison/percentageChange").isNull());
        assertEquals("UNAVAILABLE", service.analyze(null).statistics().path("status").asText());
        assertEquals("UNAVAILABLE", service.analyze(source(List.of())).statistics().path("status").asText());
        var shortScope = source(List.of(row(2025,9))); ((tools.jackson.databind.node.ObjectNode) shortScope.metadata()).put("firstYear",2025);
        assertTrue(service.analyze(shortScope).statistics().at("/comparison/recentWindow/total").isNull());
        assertThrows(IllegalArgumentException.class, () -> service.analyze(new SourceResult("other",SourceStatus.SUCCESS,true,0,List.of(),json.createObjectNode(),List.of(),List.of())));
    }

    @Test void anEntirelyCurrentYearScopeIsUnavailableWithoutAnInvertedRangeInTheReport() {
        var current = source(List.of(row(2026,1)));
        ((tools.jackson.databind.node.ObjectNode) current.metadata()).put("firstYear",2026).put("lastYear",2026);
        var report = service.analyze(current);
        assertEquals("UNAVAILABLE", report.statistics().path("status").asText());
        assertTrue(report.markdown().contains("没有已结束的完整年度")); assertFalse(report.markdown().contains("2026—2025"));
    }
}
