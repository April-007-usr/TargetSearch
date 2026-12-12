package com.targetsearch.client;

import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.service.TargetIdentityResolver;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.*;

/** 官方来源的采集适配。只保存原始字段，不计算科学结论或混合评分。 */
@Component
public class IdentitySourceClients {
    private final OfficialApiHttpClient http;
    private final CollectionProperties properties;
    public IdentitySourceClients(OfficialApiHttpClient http, CollectionProperties properties) {
        this.http = http;
        this.properties = properties;
    }

    public SourceResult collect(String source, Identity identity) {
        SourceBuffer buffer = new SourceBuffer(source);
        try {
            switch (source) {
                case "ensembl" -> ensembl(buffer, identity);
                case "interpro" -> interpro(buffer, identity);
                case "open-targets" -> openTargets(buffer, identity);
                case "open-targets-genetics" -> { return collectGeneticEvidence(identity, collect("open-targets", identity)); }
                case "gwas" -> gwas(buffer, identity);
                case "omim" -> omim(buffer, identity);
                case "clinvar" -> clinvar(buffer, identity);
                default -> throw new IllegalArgumentException("未知来源");
            }
        } catch (OfficialApiHttpClient.ApiFailure e) {
            buffer.status = SourceStatus.FAILED;
            buffer.complete = false;
            buffer.limitations.add(e.getMessage());
        } catch (RuntimeException e) {
            buffer.status = SourceStatus.FAILED;
            buffer.complete = false;
            buffer.limitations.add("采集响应结构或配置异常（" + e.getClass().getSimpleName() + "）");
        }
        return buffer.result();
    }

    private void ensembl(SourceBuffer b, Identity id) {
        JsonNode gene = get(b, base(b) + "/lookup/id/" + id.ensemblGeneId() + "?content-type=application/json");
        b.require(id.ensemblGeneId().equals(gene.path("id").asText())
                && "homo_sapiens".equals(gene.path("species").asText())
                && id.symbol().equalsIgnoreCase(gene.path("display_name").asText()), "Ensembl身份交叉核验不一致");
        b.require(gene.path("start").isNumber() && gene.path("end").isNumber()
                && !gene.path("assembly_name").asText().isBlank(), "Ensembl缺少坐标或基因组版本");
        b.records.add(gene);
        b.metadata.put("coordinateConvention", "Ensembl: 1-based, inclusive");
        b.total = 1;
        b.complete = true;
    }

    private void interpro(SourceBuffer b, Identity id) {
        URI first = URI.create(base(b) + "/entry/interpro/protein/uniprot/" + id.uniprotAccession() + "/?page_size=" + size());
        URI next = first;
        Set<URI> visited = new HashSet<>();
        for (int page = 0; page < max(); page++) {
            b.require(visited.add(next), "InterPro分页链接循环");
            JsonNode data = get(b, next.toString());
            b.require(data.path("count").isNumber(), "InterPro缺少count");
            b.total = data.path("count").asLong();
            b.append(data.path("results"));
            String link = data.path("next").asText("");
            if (link.isBlank()) { finish(b); return; }
            URI candidate = next.resolve(link);
            b.require(sameEndpoint(first, candidate), "InterPro分页链接越出原官方端点，已停止");
            next = candidate;
        }
        b.truncated();
    }

    private void openTargets(SourceBuffer b, Identity id) {
        b.limitations.add("关联score是靶点—疾病综合关联分数；遗传来源分数保留在datasourceScores中，不将综合分数解释为遗传评分。未采集所有单条遗传研究。");
        b.metadata.put("apiSchema", "Open Targets 26.12+");
        b.metadata.put("associationQuery", "direct associations; indirectWeight=0");
        String query = """
                query($id:String!,$index:Int!,$size:Int!){target(ensemblId:$id){id approvedSymbol
                  tractability{label modality value}
                  associatedDiseases(page:{index:$index,size:$size},indirectWeight:0){count rows{
                    disease{id name} score datasourceScores{id score}}}}}
                """;
        for (int page = 0; page < max(); page++) {
            JsonNode response = http.exchange(URI.create(base(b)), Map.of("query", query,
                    "variables", Map.of("id", id.ensemblGeneId(), "index", page, "size", size())), Map.of(), b.requests);
            b.require(!response.hasNonNull("errors"), "Open Targets GraphQL返回errors；不能视为无命中");
            JsonNode target = response.path("data").path("target");
            b.require(id.ensemblGeneId().equals(target.path("id").asText())
                    && id.symbol().equalsIgnoreCase(target.path("approvedSymbol").asText()), "Open Targets靶点身份不一致或未收录");
            b.require(target.path("tractability").isArray(), "Open Targets缺少tractability");
            b.metadata.set("tractability", target.path("tractability"));
            var smallMolecule = b.metadata.putArray("smallMoleculeTractability");
            for (JsonNode item : target.path("tractability")) if ("SM".equals(item.path("modality").asText())) smallMolecule.add(item);
            JsonNode associations = target.path("associatedDiseases");
            b.require(associations.path("count").isNumber(), "Open Targets缺少关联数量");
            b.total = associations.path("count").asLong();
            b.append(associations.path("rows"));
            if (b.records.size() >= b.total) { b.complete = true; return; }
            b.require(!associations.path("rows").isEmpty(), "Open Targets分页提前返回空结果");
        }
        b.truncated();
    }

    public SourceResult collectGeneticEvidence(Identity identity, SourceResult associations) {
        SourceBuffer buffer = new SourceBuffer("open-targets-genetics");
        try { openTargetsGenetics(buffer, identity, associations); }
        catch (OfficialApiHttpClient.ApiFailure e) {
            buffer.status = SourceStatus.FAILED; buffer.complete = false; buffer.limitations.add(e.getMessage());
        } catch (RuntimeException e) {
            buffer.status = SourceStatus.FAILED; buffer.complete = false;
            buffer.limitations.add("Open Targets具体遗传证据响应结构或配置异常（" + e.getClass().getSimpleName() + "）");
        }
        return buffer.result();
    }

    private void openTargetsGenetics(SourceBuffer b, Identity id, SourceResult associations) {
        b.metadata.put("apiSchema", "Open Targets 26.12+");
        b.metadata.put("queryScope", "target.evidences; explicit diseases from collected direct associatedDiseases; selected human genetics datasources");
        b.metadata.put("associationScopeComplete", associations.complete());
        b.require(associations.status() == SourceStatus.SUCCESS || associations.status() == SourceStatus.NO_HITS,
                "关联清单不可用，未执行具体遗传证据查询；不能视为没有遗传证据");
        Set<String> diseases = new LinkedHashSet<>();
        for (JsonNode row : associations.records()) {
            String disease = row.path("disease").path("id").asText();
            if (!disease.isBlank()) diseases.add(disease);
        }
        b.metadata.put("queriedDiseaseCount", diseases.size());
        if (!associations.complete()) b.limitations.add("关联疾病清单未采集完整，具体遗传证据仅覆盖已提供的疾病范围");
        if (diseases.isEmpty()) {
            b.require(associations.complete() && associations.total() == 0, "关联清单没有可用疾病ID，未执行明细查询");
            b.total = 0; b.complete = true; return;
        }
        b.limitations.add("具体遗传证据与靶点—疾病汇总分开采集；PMID和研究编号不表示已阅读原文。L2G是预测，不是因果确证。");
        String query = """
                query TargetGeneticEvidence($id:String!,$diseases:[String!]!,$index:Int!,$size:Int!){target(ensemblId:$id){id approvedSymbol
                  evidences(efoIds:$diseases,datasourceIds:[gwas_credible_sets,gene_burden,eva,uniprot_variants,orphanet,clingen,genomics_england,gene2phenotype],
                    page:{index:$index,size:$size}){count rows{
                    id datasourceId datatypeId score resourceScore disease{id name} target{id}
                    studyId studyOverview studySampleSize studyCases ancestry pValueMantissa pValueExponent
                    beta betaConfidenceIntervalLower betaConfidenceIntervalUpper oddsRatio oddsRatioConfidenceIntervalLower oddsRatioConfidenceIntervalUpper
                    clinicalSignificances confidence literature variantRsId variant{variantId} qualityControls
                    credibleSet{credibleSetId studyId leadVariantId fineMappingMethod confidence
                      leadPValueMantissa leadPValueExponent leadBeta leadStandardError leadSampleSize qualityControls
                      study{id traitFromSource nSamples nCases nControls pubmedId}}
                  }}}}
                """;
        Set<String> seen = new HashSet<>();
        for (int page = 0; page < max(); page++) {
            JsonNode response = http.exchange(URI.create(properties.getEndpoints().get("open-targets")),
                    Map.of("query", query, "variables", Map.of("id", id.ensemblGeneId(), "diseases", List.copyOf(diseases), "index", page, "size", size())), Map.of(), b.requests);
            b.require(!response.hasNonNull("errors"), "Open Targets具体遗传证据GraphQL返回errors，不能视为没有证据");
            JsonNode target = response.path("data").path("target");
            b.require(id.ensemblGeneId().equals(target.path("id").asText())
                    && id.symbol().equalsIgnoreCase(target.path("approvedSymbol").asText()), "Open Targets具体遗传证据靶点身份不一致");
            JsonNode evidence = target.path("evidences");
            b.require(evidence.path("count").isNumber() && evidence.path("rows").isArray(), "Open Targets具体遗传证据缺少count/rows");
            b.total = evidence.path("count").asLong();
            for (JsonNode record : evidence.path("rows")) {
                b.require(!record.path("id").asText().isBlank() && seen.add(record.path("id").asText()), "Open Targets具体遗传证据编号缺失或分页重复");
                b.require(id.ensemblGeneId().equals(record.path("target").path("id").asText()), "Open Targets遗传记录靶点不一致");
                b.require(diseases.contains(record.path("disease").path("id").asText()), "Open Targets遗传记录疾病越出本次查询范围");
                b.records.add(record);
            }
            if (b.records.size() >= b.total) { finish(b); b.complete = associations.complete(); return; }
            b.require(!evidence.path("rows").isEmpty(), "Open Targets具体遗传证据分页提前返回空结果");
        }
        b.truncated();
    }

    private void gwas(SourceBuffer b, Identity id) {
        b.metadata.put("apiVersion", "v2");
        b.metadata.put("extendedGeneset", false);
        b.metadata.put("requestTimeoutMs", properties.getGwasTimeout().toMillis());
        b.metadata.put("sourceBudgetMs", properties.getGwasBudget().toMillis());
        b.metadata.put("maxAttemptsPerPage", properties.getGwasMaxAttempts());
        b.limitations.add("按mapped_gene获取的位置/邻近基因关联，不等于证明该基因是因果基因；保留全部p值，不自行筛为显著关联。");
        for (int page = 0; page < max(); page++) {
            URI uri = URI.create(base(b) + "/associations?mapped_gene=" + id.symbol()
                    + "&extended_geneset=false&page=" + page + "&size=" + size());
            JsonNode data = gwasPage(b, uri);
            JsonNode info = data.path("page");
            b.require(info.path("totalElements").isNumber() && info.path("totalPages").isNumber(), "GWAS v2响应缺少page元数据");
            b.total = info.path("totalElements").asLong();
            JsonNode rows = data.path("_embedded").path("associations");
            if (rows.isMissingNode() && b.total == 0) { b.complete = true; return; }
            b.append(rows);
            if (page + 1 >= info.path("totalPages").asInt()) { finish(b); return; }
            b.require(!rows.isEmpty(), "GWAS分页提前返回空结果");
        }
        b.truncated();
    }

    private JsonNode gwasPage(SourceBuffer b, URI uri) {
        for (int attempt = 1; ; attempt++) {
            try { return http.get(uri, b.requests, properties.getGwasTimeout(), properties.getGwasBudget()); }
            catch (OfficialApiHttpClient.ApiFailure failure) {
                if (!failure.retryable() || attempt >= properties.getGwasMaxAttempts()) throw failure;
                long delay = Math.max(1000, failure.retryAfter().toMillis());
                long elapsed = b.requests.isEmpty() ? 0 : java.time.Duration.between(b.requests.get(0).requestedAt(), java.time.Instant.now()).toMillis();
                // 不提前忽略 Retry-After，也不因重试突破来源预算或长时间阻塞线程。
                if (delay > 30_000 || elapsed + delay >= properties.getGwasBudget().toMillis()) throw failure;
                b.limitations.add("GWAS临时请求失败（" + failure.getMessage() + "），等待后进行第" + (attempt + 1) + "次尝试；每次尝试保留审计");
                try { Thread.sleep(delay); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new OfficialApiHttpClient.ApiFailure("GWAS采集被中断"); }
            }
        }
    }

    private void omim(SourceBuffer b, Identity id) {
        if (properties.getOmimApiKey().isBlank()) {
            b.status = SourceStatus.NOT_CONFIGURED;
            b.limitations.add("未配置OMIM_API_KEY，未查询OMIM；不能据此判断没有遗传表型证据");
            return;
        }
        // 使用HTTP头传密钥，采集审计URL中不携带密钥。
        for (int page = 0; page < max(); page++) {
            URI uri = URI.create(base(b) + "/entry/search?format=json&include=geneMap&search="
                    + TargetIdentityResolver.encode("approved_gene_symbol:" + id.symbol())
                    + "&start=" + page * size() + "&limit=" + size());
            JsonNode response = http.exchange(uri, null, Map.of("apiKey", properties.getOmimApiKey()), b.requests);
            b.require(!response.path("omim").hasNonNull("error"), "OMIM返回错误");
            JsonNode search = response.path("omim").path("searchResponse");
            b.require(search.path("totalResults").isNumber(), "OMIM缺少searchResponse.totalResults");
            b.total = search.path("totalResults").asLong();
            b.append(search.path("entryList"));
            if (b.records.size() >= b.total) { b.complete = true; return; }
            b.require(!search.path("entryList").isEmpty(), "OMIM分页提前返回空结果");
        }
        b.truncated();
    }

    private void clinvar(SourceBuffer b, Identity id) {
        b.limitations.add("ClinVar摘要分类属于变异记录，不直接证明靶点—疾病因果；多基因变异不能归因于单一基因。摘要不替代原始VCV/RCV记录。");
        String term = TargetIdentityResolver.encode(id.symbol() + "[gene]");
        for (int page = 0; page < max(); page++) {
            JsonNode search = get(b, base(b) + "/esearch.fcgi?db=clinvar&retmode=json&term=" + term
                    + "&retstart=" + page * size() + "&retmax=" + size()).path("esearchresult");
            b.require(!search.isMissingNode() && !search.hasNonNull("ERROR"), "ClinVar检索响应异常");
            b.require(search.path("count").asText().matches("[0-9]+"), "ClinVar缺少有效命中数量");
            b.total = Long.parseLong(search.path("count").asText());
            b.require(search.path("errorlist").path("fieldsnotfound").isMissingNode()
                    || search.path("errorlist").path("fieldsnotfound").isEmpty(), "ClinVar检索字段无效；不能视为无命中");
            if (search.hasNonNull("warninglist")) b.metadata.set("searchWarnings", search.path("warninglist"));
            if (!search.path("errorlist").path("phrasesnotfound").isMissingNode()
                    && !search.path("errorlist").path("phrasesnotfound").isEmpty()) {
                b.require(b.total == 0, "ClinVar未识别部分检索词却返回命中，需人工核对查询口径");
                b.limitations.add("ClinVar未识别该基因检索词，查询返回零记录；仅表示本次查询无命中");
            }
            List<String> ids = TargetIdentityResolver.strings(search.path("idlist"));
            if (b.total == 0) { b.complete = true; return; }
            b.require(!ids.isEmpty(), "ClinVar分页提前返回空ID列表");
            JsonNode summary = get(b, base(b) + "/esummary.fcgi?db=clinvar&retmode=json&id=" + String.join(",", ids)).path("result");
            b.require(!summary.isMissingNode(), "ClinVar摘要缺少result");
            for (String uid : ids) {
                JsonNode record = summary.path(uid);
                b.require(record.isObject() && !record.hasNonNull("error"), "ClinVar摘要缺失记录：" + uid);
                b.records.add(record);
            }
            if ((long) (page + 1) * size() >= b.total) { finish(b); return; }
        }
        b.truncated();
    }

    private JsonNode get(SourceBuffer b, String uri) { return http.get(URI.create(uri), b.requests); }
    private String base(SourceBuffer b) { return properties.getEndpoints().get(b.source).replaceAll("/$", ""); }
    private int size() { return properties.getPageSize(); }
    private int max() { return properties.getMaxPages(); }
    private static void finish(SourceBuffer b) {
        b.require(b.records.size() == b.total, "分页结束但记录数量与官方total不一致");
        b.complete = true;
    }
    private static boolean sameEndpoint(URI first, URI next) {
        return Objects.equals(first.getScheme(), next.getScheme()) && Objects.equals(first.getAuthority(), next.getAuthority())
                && first.getPath().equals(next.getPath()) && next.getUserInfo() == null;
    }
}
