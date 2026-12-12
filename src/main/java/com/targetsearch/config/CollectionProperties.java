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
    private int structureParallelism = 4;
    private String omimApiKey = "";
    private Duration gwasTimeout = Duration.ofSeconds(35);
    private Duration gwasBudget = Duration.ofSeconds(90);
    private int gwasMaxAttempts = 2;
    private int pubmedMaxRetries = 3;
    private Duration pubmedRetryDelay = Duration.ofSeconds(1);
    private Duration ncbiMinInterval = Duration.ofSeconds(1);
    private final Map<String, String> endpoints = new LinkedHashMap<>(Map.of(
            "hgnc", "https://rest.genenames.org",
            "uniprot", "https://rest.uniprot.org",
            "ensembl", "https://rest.ensembl.org",
            "interpro", "https://www.ebi.ac.uk/interpro/api",
            "open-targets", "https://api.platform.opentargets.org/graphql",
            "gwas", "https://www.ebi.ac.uk/gwas/rest/api/v2",
            "omim", "https://api.omim.org/api",
            "clinvar", "https://eutils.ncbi.nlm.nih.gov/entrez/eutils",
            "rcsb", "https://search.rcsb.org/rcsbsearch/v2/query",
            "pdbe", "https://www.ebi.ac.uk/pdbe/api/pdb/entry"));

    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration timeout) { this.timeout = timeout; }
    public int getPageSize() { return pageSize; }
    public void setPageSize(int pageSize) { this.pageSize = pageSize; }
    public int getMaxPages() { return maxPages; }
    public void setMaxPages(int maxPages) { this.maxPages = maxPages; }
    public int getStructureParallelism() { return structureParallelism; }
    public void setStructureParallelism(int value) { this.structureParallelism = value; }
    public String getOmimApiKey() { return omimApiKey; }
    public void setOmimApiKey(String omimApiKey) { this.omimApiKey = omimApiKey; }
    public Duration getGwasTimeout() { return gwasTimeout; }
    public void setGwasTimeout(Duration value) { gwasTimeout = value; }
    public Duration getGwasBudget() { return gwasBudget; }
    public void setGwasBudget(Duration value) { gwasBudget = value; }
    public int getGwasMaxAttempts() { return gwasMaxAttempts; }
    public void setGwasMaxAttempts(int value) { gwasMaxAttempts = value; }
    public int getPubmedMaxRetries() { return pubmedMaxRetries; }
    public void setPubmedMaxRetries(int value) { pubmedMaxRetries = value; }
    public Duration getPubmedRetryDelay() { return pubmedRetryDelay; }
    public void setPubmedRetryDelay(Duration value) { pubmedRetryDelay = value; }
    public Duration getNcbiMinInterval() { return ncbiMinInterval; }
    public void setNcbiMinInterval(Duration value) { ncbiMinInterval = value; }
    public Map<String, String> getEndpoints() { return endpoints; }
}
