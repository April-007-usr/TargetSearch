package com.targetsearch.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@ConfigurationProperties("research.collection")
public class CollectionProperties {
    private Duration timeout = Duration.ofSeconds(20);
    private int pageSize = 20;
    private int maxPages = 20;
    private String omimApiKey = "";
    private final Map<String, String> endpoints = new LinkedHashMap<>(Map.of(
            "hgnc", "https://rest.genenames.org",
            "uniprot", "https://rest.uniprot.org",
            "ensembl", "https://rest.ensembl.org",
            "interpro", "https://www.ebi.ac.uk/interpro/api",
            "open-targets", "https://api.platform.opentargets.org/graphql",
            "gwas", "https://www.ebi.ac.uk/gwas/rest/api/v2",
            "omim", "https://api.omim.org/api",
            "clinvar", "https://eutils.ncbi.nlm.nih.gov/entrez/eutils"));

    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration timeout) { this.timeout = timeout; }
    public int getPageSize() { return pageSize; }
    public void setPageSize(int pageSize) { this.pageSize = pageSize; }
    public int getMaxPages() { return maxPages; }
    public void setMaxPages(int maxPages) { this.maxPages = maxPages; }
    public String getOmimApiKey() { return omimApiKey; }
    public void setOmimApiKey(String omimApiKey) { this.omimApiKey = omimApiKey; }
    public Map<String, String> getEndpoints() { return endpoints; }
}
