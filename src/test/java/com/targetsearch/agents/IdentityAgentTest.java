package com.targetsearch.agents;

import com.targetsearch.config.CollectionConfiguration;
import com.targetsearch.model.collection.CollectionResult.*;
import com.targetsearch.service.IdentityEvidenceService;
import org.junit.jupiter.api.*;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IdentityAgentTest {
    private final ExecutorService pool = new CollectionConfiguration().llmExecutor(1,1);
    private final IdentityEvidenceService evidence = mock(IdentityEvidenceService.class);
    private final Identity identity = new Identity("MRGPRX2","HGNC:1","ENSG00000183695","Q96LB1",9606,"Homo sapiens",true,List.of());
    private final CountDownLatch release = new CountDownLatch(1);
    private IdentityAgent agent;
    @BeforeEach void setup() throws Exception {
        ChatClient.Builder builder = mock(ChatClient.Builder.class,RETURNS_SELF); when(builder.build()).thenReturn(mock(ChatClient.class));
        agent = new IdentityAgent(pool,builder,new ClassPathResource("prompts/first_targetIndentity/analysis-system.txt"),
                new ClassPathResource("prompts/first_targetIndentity/analysis-user.txt"),new ClassPathResource("prompts/first_targetIndentity/chapter-framework.txt"),
                new ClassPathResource("prompts/first_targetIndentity/chapter-footer.txt"),"local-test-model",evidence);
    }
    @AfterEach void close() throws Exception { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(3,TimeUnit.SECONDS)); }
    private void occupy() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        pool.submit(() -> { entered.countDown(); release.await(); return null; }); assertTrue(entered.await(2,TimeUnit.SECONDS));
    }
    @Test void cancellingAQueuedSectionStopsTheActualTaskBeforeEvidenceOrModelWork() throws Exception {
        occupy(); var future = agent.analyzeSectionAsync("queued",identity,"1.1",List.of(),()->false);
        assertTrue(future.cancel(true)); ((ThreadPoolExecutor)pool).purge();
        release.countDown(); pool.submit(()->null).get(2,TimeUnit.SECONDS);
        verifyNoInteractions(evidence);
    }
    @Test void cancellingWhileSubmittingSectionsCancelsAlreadyQueuedWork() throws Exception {
        occupy(); AtomicInteger checks = new AtomicInteger();
        assertThrows(CancellationException.class, () -> agent.analyze("cancel-submit",identity,List.of(),
                () -> checks.incrementAndGet() >= 3));
        Runnable queued = ((ThreadPoolExecutor)pool).getQueue().peek();
        assertInstanceOf(Future.class,queued); assertTrue(((Future<?>)queued).isCancelled());
        verifyNoInteractions(evidence);
    }
    @Test void cancellingARunningSectionInterruptsItsActualWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), interrupted = new CountDownLatch(1);
        when(evidence.prepare(same(identity),anyList(),eq("1.1"))).thenAnswer(call -> {
            assertTrue(Thread.currentThread().getName().startsWith("research-llm-")); entered.countDown();
            try { release.await(); } catch (InterruptedException error) { interrupted.countDown(); throw new CancellationException(); }
            throw new AssertionError("模型工作应在取消时被中断");
        });
        var future = agent.analyzeSectionAsync("running",identity,"1.1",List.of(),()->false);
        assertTrue(entered.await(2,TimeUnit.SECONDS)); assertTrue(future.cancel(true)); assertTrue(interrupted.await(2,TimeUnit.SECONDS));
    }
    @Test void saturatedModelPoolReturnsAFailedSectionWithoutRunningOnTheCaller() throws Exception {
        occupy(); pool.submit(()->null);
        var result = agent.analyzeSectionAsync("rejected",identity,"1.1",List.of(),()->false).get(1,TimeUnit.SECONDS);
        assertEquals("FAILED",result.status()); assertTrue(result.message().contains("分析线程池繁忙")); verifyNoInteractions(evidence);
    }
}
