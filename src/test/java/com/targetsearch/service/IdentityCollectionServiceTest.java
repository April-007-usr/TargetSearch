package com.targetsearch.service;

import com.targetsearch.agents.IdentityAgent;
import com.targetsearch.client.IdentitySourceClients;
import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IdentityCollectionServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final TargetIdentityResolver resolver = mock(TargetIdentityResolver.class);
    private final IdentitySourceClients clients = mock(IdentitySourceClients.class);
    private final IdentityAgent agent = mock(IdentityAgent.class);
    private final ExecutorService workflow = Executors.newSingleThreadExecutor();
    private ExecutorService source = new CollectionConfiguration().collectionExecutor(3, 16);
    private final Identity identity = new Identity("MRGPRX2", "HGNC:1", "ENSG00000183695", "Q96LB1",9606,"Homo sapiens",true,List.of());
    private final Map<String,List<String>> dependencies = new LinkedHashMap<>();
    private TargetIdentityResolver.Resolved resolved;

    @BeforeEach void setup() {
        dependencies.put("1.1",List.of("hgnc","uniprot","ensembl","interpro"));
        dependencies.put("1.2",List.of("open-targets","open-targets-genetics"));
        dependencies.put("1.3",List.of("gwas","omim","clinvar"));
        resolved = new TargetIdentityResolver.Resolved(identity,List.of(row("hgnc"),row("uniprot")),"");
        when(agent.sectionDependencies()).thenReturn(dependencies);
        when(clients.collect(anyString(),same(identity))).thenAnswer(call -> { assertTrue(Thread.currentThread().getName().startsWith("research-source-")); return row(call.getArgument(0)); });
        when(clients.collectGeneticEvidence(same(identity),any())).thenAnswer(call -> {
            assertEquals("open-targets", ((SourceResult) call.getArgument(1)).source());
            assertTrue(Thread.currentThread().getName().startsWith("research-source-")); return row("open-targets-genetics");
        });
        when(agent.analyzeSectionAsync(anyString(),same(identity),anyString(),anyList(),any())).thenAnswer(call -> {
            String id = call.getArgument(2); List<SourceResult> snapshot = call.getArgument(3);
            assertEquals(dependencies.get(id),snapshot.stream().map(SourceResult::source).toList());
            return CompletableFuture.completedFuture(section(id));
        });
        when(agent.assemble(anyList(),anyLong())).thenAnswer(call -> {
            List<SectionAnalysis> sections = List.copyOf(call.getArgument(0));
            return new Analysis(sections.stream().allMatch(s -> s.status().equals("COMPLETED")) ? "COMPLETED" : "FAILED", "已保留正文", call.getArgument(1), "完成", List.of(),sections,json.createObjectNode());
        });
        when(agent.unavailableSection(anyString(),anyString())).thenAnswer(call -> new SectionAnalysis(call.getArgument(0),call.getArgument(0),"FAILED","",0,call.getArgument(1),List.of()));
    }
    @AfterEach void close() throws Exception {
        workflow.shutdownNow(); source.shutdownNow();
        assertTrue(workflow.awaitTermination(3,TimeUnit.SECONDS)); assertTrue(source.awaitTermination(3,TimeUnit.SECONDS));
    }
    private IdentityCollectionService service() { return new IdentityCollectionService(resolver,clients,source,agent); }
    private SourceResult row(String name) { return new SourceResult(name,SourceStatus.SUCCESS,true,0,List.of(),json.createObjectNode(),List.of(),List.of()); }
    private SectionAnalysis section(String id) { return new SectionAnalysis(id,id,"COMPLETED","正文",1,"完成",List.of()); }

    @Test void ownSectionCanStartBeforeAnUnrelatedSourceFinishesAndSourcesStayOrdered() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        when(clients.collect(eq("clinvar"),same(identity))).thenAnswer(call -> { assertTrue(firstStarted.await(2,TimeUnit.SECONDS)); return row("clinvar"); });
        when(agent.analyzeSectionAsync(anyString(),same(identity),eq("1.1"),anyList(),any())).thenAnswer(call -> {
            firstStarted.countDown(); return CompletableFuture.completedFuture(section("1.1"));
        });
        var result = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2","early",resolved,()->false)).get(3,TimeUnit.SECONDS);
        assertEquals("COMPLETED",result.analysis().status());
        assertEquals(List.of("hgnc","uniprot","ensembl","interpro","open-targets","gwas","omim","clinvar","open-targets-genetics"),result.sources().stream().map(SourceResult::source).toList());
        assertEquals(List.of("1.1","1.2","1.3"),result.analysis().sections().stream().map(SectionAnalysis::id).toList());
        verifyNoInteractions(resolver);
    }

    @Test void sourceExceptionBecomesAFailedSnapshotWithoutDiscardingOtherSourcesOrSections() throws Exception {
        when(clients.collect(eq("ensembl"),same(identity))).thenThrow(new IllegalStateException("private-source-error"));
        var result = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2","partial",resolved,()->false)).get(3,TimeUnit.SECONDS);
        assertEquals("PARTIAL",result.status()); assertEquals(9,result.sources().size());
        assertEquals(SourceStatus.FAILED,result.sources().stream().filter(s->s.source().equals("ensembl")).findFirst().orElseThrow().status());
        assertEquals(3,result.analysis().sections().size()); assertFalse(result.toString().contains("private-source-error"));
    }

    @Test void cancellationDuringPendingModelWorkCancelsItsActualFuture() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        CompletableFuture<SectionAnalysis> model = new CompletableFuture<>();
        CountDownLatch submitted = new CountDownLatch(1);
        when(agent.analyzeSectionAsync(anyString(),same(identity),eq("1.1"),anyList(),any())).thenAnswer(call -> { submitted.countDown(); return model; });
        var running = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2","cancel",resolved,cancelled::get));
        assertTrue(submitted.await(2,TimeUnit.SECONDS));
        cancelled.set(true);
        ExecutionException error = assertThrows(ExecutionException.class,()->running.get(2,TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class,error.getCause()); assertTrue(model.isCancelled());
        verify(agent,never()).assemble(anyList(),anyLong());
    }

    @Test void shuttingDownSourcePoolDoesNotLeaveQueuedDependenciesHanging() throws Exception {
        source.shutdownNow(); assertTrue(source.awaitTermination(3,TimeUnit.SECONDS));
        source = new CollectionConfiguration().collectionExecutor(1,16);
        CountDownLatch entered = new CountDownLatch(1);
        when(clients.collect(eq("ensembl"),same(identity))).thenAnswer(call -> {
            entered.countDown(); new CountDownLatch(1).await(); return row("ensembl");
        });
        var running = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2","shutdown",resolved,()->false));
        assertTrue(entered.await(2,TimeUnit.SECONDS)); source.shutdownNow();
        var result = running.get(2,TimeUnit.SECONDS);
        assertEquals("PARTIAL",result.status()); assertEquals(9,result.sources().size());
    }

    @Test void shuttingDownModelPoolKeepsCompletedSourcesAndMarksPendingSectionsFailed() throws Exception {
        AtomicBoolean shutdown = new AtomicBoolean(); CountDownLatch submitted = new CountDownLatch(1);
        when(agent.analysisExecutorShutdown()).thenAnswer(call -> shutdown.get());
        when(agent.analyzeSectionAsync(anyString(),same(identity),anyString(),anyList(),any())).thenAnswer(call -> {
            submitted.countDown(); return new CompletableFuture<SectionAnalysis>();
        });
        var running = workflow.submit(() -> service().collectAfterIdentity("MRGPRX2","model-shutdown",resolved,()->false));
        assertTrue(submitted.await(2,TimeUnit.SECONDS)); shutdown.set(true);
        var result = running.get(2,TimeUnit.SECONDS);
        assertEquals(9,result.sources().size()); assertEquals("FAILED",result.analysis().status());
    }

    @Test void anUnresolvedIdentityNeverStartsSourcesOrModels() {
        var result=service().collectAfterIdentity("UNKNOWN","unresolved",new TargetIdentityResolver.Resolved(null,List.of(),"未核验"),()->false);
        assertEquals("IDENTITY_UNRESOLVED",result.status()); verifyNoInteractions(clients);
        verify(agent,never()).analyzeSectionAsync(anyString(),any(),anyString(),anyList(),any());
    }
}
