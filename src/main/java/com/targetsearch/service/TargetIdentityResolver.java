package com.targetsearch.service;

import com.targetsearch.client.*;
import com.targetsearch.config.CollectionProperties;
import com.targetsearch.model.collection.CollectionResult.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

@Service
public class TargetIdentityResolver {
    private final OfficialApiHttpClient http;
    private final CollectionProperties properties;

    public TargetIdentityResolver(OfficialApiHttpClient http, CollectionProperties properties) {
        this.http = http;
        this.properties = properties;
    }

    public Resolved resolve(String input) {
        SourceBuffer hgnc = new SourceBuffer("hgnc");
        SourceBuffer uniprot = new SourceBuffer("uniprot");
        SourceBuffer active = hgnc;
        try {
            hgnc.require(input.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"), "当前仅支持人类基因标准符号、别名或旧符号，不支持任意搜索表达式");
            String term = input.toUpperCase(Locale.ROOT);
            List<JsonNode> matches = new ArrayList<>();
            for (String field : List.of("symbol", "alias_symbol", "prev_symbol")) {
                URI uri = URI.create(base("hgnc") + "/fetch/" + field + "/" + term);
                JsonNode response = http.get(uri, hgnc.requests).path("response");
                hgnc.require(response.path("docs").isArray() && response.path("numFound").isNumber(), "HGNC响应缺少docs或numFound");
                hgnc.require(response.path("numFound").asLong() == response.path("docs").size(), "HGNC返回结果不完整，无法唯一核验身份");
                for (JsonNode doc : response.path("docs")) {
                    if ("Approved".equals(doc.path("status").asText()) && exact(doc, field, term)) matches.add(doc);
                }
                if (!matches.isEmpty()) break;
            }
            hgnc.records.addAll(matches);
            hgnc.total = matches.size();
            hgnc.complete = true;
            hgnc.require(matches.size() == 1, matches.isEmpty() ? "HGNC未找到已批准的人类基因；停止后续采集" : "该别名对应多个基因，需输入标准符号；停止后续采集");
            JsonNode gene = matches.get(0);
            String symbol = gene.path("symbol").asText();
            String ensembl = gene.path("ensembl_gene_id").asText();
            hgnc.require(symbol.matches("[A-Za-z0-9][A-Za-z0-9._-]*") && ensembl.matches("ENSG[0-9]+"), "HGNC缺少可核验的标准基因名或Ensembl ID");

            URI uri = URI.create(base("uniprot") + "/uniprotkb/search?format=json&size=2&query="
                    + encode("gene_exact:" + symbol + " AND organism_id:9606 AND reviewed:true"));
            active = uniprot;
            JsonNode entries = http.get(uri, uniprot.requests).path("results");
            uniprot.require(entries.isArray(), "UniProt响应缺少results数组");
            uniprot.append(entries);
            uniprot.total = entries.size();
            uniprot.complete = entries.size() < 2;
            uniprot.require(entries.size() == 1, entries.isEmpty() ? "UniProt未命中人类reviewed蛋白，停止后续采集" : "UniProt命中多个蛋白，无法唯一核验，停止后续采集");
            JsonNode protein = entries.get(0);
            String accession = protein.path("primaryAccession").asText();
            boolean matchingGene = false;
            for (JsonNode name : protein.path("genes")) {
                if (symbol.equalsIgnoreCase(name.path("geneName").path("value").asText())) matchingGene = true;
            }
            uniprot.require(protein.path("organism").path("taxonId").asInt() == 9606
                    && "UniProtKB reviewed (Swiss-Prot)".equals(protein.path("entryType").asText()) && matchingGene,
                    "UniProt物种、reviewed状态或标准基因名不一致");
            uniprot.require(strings(gene.path("uniprot_ids")).contains(accession), "HGNC与UniProt accession交叉核验不一致");
            for (JsonNode ref : protein.path("uniProtKBCrossReferences")) {
                if ("Ensembl".equals(ref.path("database").asText())) {
                    for (JsonNode property : ref.path("properties")) {
                        if ("GeneId".equals(property.path("key").asText())) {
                            uniprot.require(ensembl.equals(property.path("value").asText().split("\\.")[0]), "UniProt与HGNC的Ensembl gene ID不一致");
                        }
                    }
                }
            }
            uniprot.complete = true;
            uniprot.metadata.set("entryAudit", protein.path("entryAudit"));
            Identity identity = new Identity(symbol, gene.path("hgnc_id").asText(), ensembl, accession, 9606,
                    "Homo sapiens", true, strings(gene.path("alias_symbol")));
            return new Resolved(identity, List.of(hgnc.result(), uniprot.result()), "");
        } catch (OfficialApiHttpClient.ApiFailure failure) {
            active.status = active.complete && active.records.isEmpty() ? SourceStatus.NO_HITS : SourceStatus.FAILED;
            active.limitations.add(failure.getMessage());
            if (active.status == SourceStatus.FAILED) active.complete = false;
            List<SourceResult> sources = new ArrayList<>();
            sources.add(hgnc.result());
            if (active == uniprot) sources.add(uniprot.result());
            return new Resolved(null, sources, failure.getMessage());
        }
    }

    private String base(String source) { return properties.getEndpoints().get(source).replaceAll("/$", ""); }
    public static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    public static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array.isArray()) for (JsonNode value : array) values.add(value.asText());
        return values;
    }
    private static boolean exact(JsonNode doc, String field, String term) {
        if ("symbol".equals(field)) return term.equalsIgnoreCase(doc.path(field).asText());
        return strings(doc.path(field)).stream().anyMatch(term::equalsIgnoreCase);
    }
    public record Resolved(Identity identity, List<SourceResult> sources, String error) {}
}
