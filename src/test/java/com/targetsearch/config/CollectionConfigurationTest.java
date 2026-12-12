package com.targetsearch.config;

import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class CollectionConfigurationTest {
    private final CollectionConfiguration configuration = new CollectionConfiguration();

    @Test void validatesPoolCapacity() {
        assertThrows(IllegalArgumentException.class, () -> configuration.collectionExecutor(0, 1));
        assertThrows(IllegalArgumentException.class, () -> configuration.llmExecutor(1, 0));
        assertThrows(IllegalArgumentException.class, () -> configuration.workflowExecutor(-1, 1));
    }

    @Test void rejectsOverflowAndDoesNotRunWorkOnCaller() throws Exception {
        ExecutorService executor = configuration.collectionExecutor(1, 1);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<String> queued = executor.submit(() -> Thread.currentThread().getName());
            assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> fail("不能在调用线程执行")));
            release.countDown();
            assertTrue(queued.get(5, TimeUnit.SECONDS).startsWith("research-source-"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
