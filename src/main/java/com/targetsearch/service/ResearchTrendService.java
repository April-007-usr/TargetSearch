package com.targetsearch.service;

import com.targetsearch.model.collection.CollectionResult.SourceResult;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.*;
import java.time.*;
import java.util.*;

/** 第二章的确定性统计：不访问网络、不调用模型、不改动原始记录或证据编号。 */
@Service
public class ResearchTrendService {
    private static final String SUMMARY = "pubmed-annual:summary";
    private final Clock clock;
    private final JsonMapper json = JsonMapper.builder().build();
    private record Year(long count, int recordIndex) {}
    public record TrendReport(ObjectNode statistics, String markdown) {}

    public ResearchTrendService() { this(Clock.system(ZoneId.of("Asia/Shanghai"))); }
    ResearchTrendService(Clock clock) { this.clock = Objects.requireNonNull(clock); }

    public TrendReport analyze(SourceResult annual) {
        if (annual != null && !annual.source().equals("pubmed-annual")) throw new IllegalArgumentException("趋势统计只接受pubmed-annual来源");
        ObjectNode stats = json.createObjectNode().put("evidenceId", SUMMARY);
        List<String> limitations = new ArrayList<>(List.of(
                "比较只描述本次检索式的年度命中变化，不证明研究质量、靶点发现年份、机制突破、竞争程度或投资时机。",
                "电子和印刷发表日期可能跨年，年度数量之和不是去重论文总数；缺失、重复冲突和非完整年度不补零。"));
        LocalDate today = LocalDate.now(clock), asOf = today;
        JsonNode metadata = annual == null || annual.metadata() == null ? json.createObjectNode() : annual.metadata();
        if (metadata.has("asOfDate")) {
            try {
                LocalDate supplied = LocalDate.parse(metadata.path("asOfDate").asText());
                if (supplied.isAfter(today)) limitations.add("来源asOfDate晚于当前日期，已按当前日期排除未完成年度。");
                else asOf = supplied;
            } catch (DateTimeException error) { limitations.add("来源asOfDate无效，已使用当前日期界定完整年度。"); }
        }
        int last = asOf.getYear() - 1;
        boolean declared = integerYear(metadata.path("firstYear")) && integerYear(metadata.path("lastYear"))
                && metadata.path("lastYear").asInt() >= metadata.path("firstYear").asInt()
                && metadata.path("lastYear").asInt() - metadata.path("firstYear").asInt() < 50;
        if (declared) last = Math.min(last, metadata.path("lastYear").asInt());
        int first = declared ? metadata.path("firstYear").asInt() : last - 24;
        stats.put("asOfDate", asOf.toString()).put("firstYear", first).put("lastYear", last).put("rangeDeclared", declared)
                .put("sourceStatus", annual == null ? "MISSING" : annual.status().name())
                .put("sourceComplete", annual != null && annual.complete());
        if (!declared) limitations.add("来源未声明有效年份范围，按最近25个完整日历年检查覆盖；不能声称原检索范围完整。");
        if (annual != null && metadata.path("query").isString()) stats.put("query", metadata.path("query").asText());

        Map<Integer, Year> years = new TreeMap<>();
        Set<Integer> seen = new HashSet<>(), duplicates = new TreeSet<>(), excludedYears = new TreeSet<>();
        List<Integer> invalidRecords = new ArrayList<>();
        List<JsonNode> records = annual == null ? List.of() : annual.records();
        for (int i = 0; i < records.size(); i++) {
            JsonNode row = records.get(i);
            if (!integerYear(row.path("year"))) { invalidRecords.add(i + 1); continue; }
            int year = row.path("year").asInt();
            if (year < first || year > last) { excludedYears.add(year); continue; }
            if (!seen.add(year)) { duplicates.add(year); years.remove(year); continue; }
            if (!row.path("periodComplete").isBoolean() || !row.path("periodComplete").asBoolean()) { excludedYears.add(year); continue; }
            JsonNode count = row.path("count");
            if (!count.isIntegralNumber() || !count.canConvertToLong() || count.asLong() < 0) { invalidRecords.add(i + 1); continue; }
            years.put(year, new Year(count.asLong(), i));
        }
        duplicates.forEach(years::remove);
        List<Integer> missing = new ArrayList<>();
        for (int year = first; year <= last; year++) if (!years.containsKey(year)) missing.add(year);
        ObjectNode coverage = stats.putObject("coverage").put("expectedYears", Math.max(0, last - first + 1)).put("availableCompleteYears", years.size());
        coverage.set("missingYears", json.valueToTree(missing)); coverage.set("duplicateYears", json.valueToTree(duplicates));
        coverage.set("invalidRecordNumbers", json.valueToTree(invalidRecords)); coverage.set("excludedYears", json.valueToTree(excludedYears));
        if (!duplicates.isEmpty()) limitations.add("重复年份已全部排除，未任意选择其中一个数量，见coverage.duplicateYears。");
        if (!invalidRecords.isEmpty()) limitations.add("无效年份或数量记录未参与计算，原始1-based记录号见coverage.invalidRecordNumbers。");
        stats.put("status", years.isEmpty() ? "UNAVAILABLE" : declared && missing.isEmpty() && invalidRecords.isEmpty() ? "COMPUTED" : "PARTIAL");

        ObjectNode comparison = stats.putObject("comparison");
        ObjectNode recent = window(years, first, last - 2, last), baseline = window(years, first, last - 5, last - 3);
        comparison.set("recentWindow", recent); comparison.set("baselineWindow", baseline);
        comparison.put("direction", "UNAVAILABLE").putNull("percentageChange").putNull("annualMeanDifference");
        if (!recent.path("complete").asBoolean() || !baseline.path("complete").asBoolean()) comparison.put("reason", "MISSING_COMPLETE_YEARS");
        else {
            BigInteger previous = baseline.path("total").bigIntegerValue(), current = recent.path("total").bigIntegerValue();
            int sign = current.compareTo(previous);
            comparison.put("direction", sign > 0 ? "INCREASE" : sign < 0 ? "DECREASE" : "UNCHANGED")
                    .put("annualMeanDifference", new BigDecimal(current.subtract(previous)).divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP));
            if (previous.signum() == 0) comparison.put("reason", "ZERO_BASELINE");
            else comparison.put("percentageChange", percentage(current, previous)).put("reason", "AVAILABLE");
        }
        ObjectNode yoy = stats.putObject("latestYearChange").put("year", last).put("previousYear", last - 1).putNull("percentageChange");
        if (!years.containsKey(last) || !years.containsKey(last - 1)) yoy.put("reason", "MISSING_COMPLETE_YEARS");
        else {
            long current = years.get(last).count(), previous = years.get(last - 1).count();
            yoy.put("count", current).put("previousCount", previous);
            yoy.set("evidenceIds", json.valueToTree(List.of(ref(years.get(last - 1)), ref(years.get(last)))));
            if (previous == 0) yoy.put("reason", "ZERO_BASELINE");
            else yoy.put("percentageChange", percentage(BigInteger.valueOf(current), BigInteger.valueOf(previous))).put("reason", "AVAILABLE");
        }
        ObjectNode peak = stats.putObject("peak").put("scope", "observed_complete_years");
        if (years.isEmpty()) peak.putNull("count").putArray("years");
        else {
            long max = years.values().stream().mapToLong(Year::count).max().orElseThrow();
            List<Integer> peaks = years.entrySet().stream().filter(entry -> entry.getValue().count() == max).map(Map.Entry::getKey).toList();
            peak.put("count", max).set("years", json.valueToTree(peaks));
            peak.set("evidenceIds", json.valueToTree(peaks.stream().map(year -> ref(years.get(year))).toList()));
        }
        stats.set("limitations", json.valueToTree(limitations));
        return new TrendReport(stats, markdown(stats));
    }

    private ObjectNode window(Map<Integer, Year> years, int first, int start, int end) {
        ObjectNode result = json.createObjectNode().put("startYear", start).put("endYear", end);
        List<Integer> missing = new ArrayList<>(); List<String> refs = new ArrayList<>();
        BigInteger sum = BigInteger.ZERO;
        for (int year = start; year <= end; year++) {
            Year value = years.get(year);
            if (year < first || value == null) missing.add(year);
            else { sum = sum.add(BigInteger.valueOf(value.count())); refs.add(ref(value)); }
        }
        result.put("complete", missing.isEmpty()).putNull("total").putNull("annualMean");
        result.set("missingYears", json.valueToTree(missing)); result.set("evidenceIds", json.valueToTree(refs));
        if (missing.isEmpty()) result.put("total", sum).put("annualMean", new BigDecimal(sum).divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP));
        return result;
    }
    private BigDecimal percentage(BigInteger current, BigInteger previous) {
        return new BigDecimal(current.subtract(previous)).multiply(BigDecimal.valueOf(100)).divide(new BigDecimal(previous), 2, RoundingMode.HALF_UP);
    }
    private boolean integerYear(JsonNode value) { return value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 1800 && value.asInt() <= 9999; }
    private String ref(Year year) { return "pubmed-annual:" + (year.recordIndex() + 1); }
    private String markdown(ObjectNode stats) {
        JsonNode comparison = stats.path("comparison"), recent = comparison.path("recentWindow"), baseline = comparison.path("baselineWindow");
        StringBuilder text = new StringBuilder("指标 | 统计结果 | 证据\n--- | --- | ---\n");
        row(text, "完整年度覆盖", stats.path("coverage").path("availableCompleteYears").asInt() + " / " + stats.path("coverage").path("expectedYears").asInt() + " 年");
        row(text, "窗口末3年年均（" + recent.path("startYear").asInt() + "—" + recent.path("endYear").asInt() + "）", mean(recent));
        row(text, "此前3年年均（" + baseline.path("startYear").asInt() + "—" + baseline.path("endYear").asInt() + "）", mean(baseline));
        String change = comparison.path("percentageChange").isNumber() ? comparison.path("percentageChange").asText() + "%"
                : comparison.path("reason").asText().equals("ZERO_BASELINE") ? "基期为零，不计算百分比" : "完整年度不足，未计算";
        row(text, "两窗口年均变化", change);
        JsonNode yoy = stats.path("latestYearChange");
        row(text, stats.path("lastYear").asInt() + "年同比", yoy.path("percentageChange").isNumber() ? yoy.path("percentageChange").asText() + "%"
                : yoy.path("reason").asText().equals("ZERO_BASELINE") ? "上年为零，不计算百分比" : "完整年度不足，未计算");
        JsonNode peak = stats.path("peak");
        row(text, "已取得完整年度的峰值", peak.path("count").isNumber()
                ? peak.path("count").asText() + " 条；年份：" + peak.path("years").toString() : "未取得有效年度，未计算");
        text.append("\n统计范围：");
        if (stats.path("firstYear").asInt() > stats.path("lastYear").asInt()) text.append("查询范围没有已结束的完整年度");
        else text.append(stats.path("firstYear").asInt()).append("—").append(stats.path("lastYear").asInt());
        text.append("；只比较完整、有效且不重复的年度。缺失年份不补零，观察到的峰值不等于未取得年份的全局峰值。[").append(SUMMARY).append("]");
        return text.toString();
    }
    private String mean(JsonNode window) { return window.path("complete").asBoolean() ? window.path("annualMean").asText() + " 条/年" : "完整年度不足，未计算"; }
    private void row(StringBuilder table, String label, String value) { table.append(label).append(" | ").append(value).append(" | [").append(SUMMARY).append("]\n"); }
}
