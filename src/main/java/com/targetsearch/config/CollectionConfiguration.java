package com.targetsearch.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
@EnableConfigurationProperties(CollectionProperties.class)
public class CollectionConfiguration {
    /** 保留原bean名称供现有采集服务使用，sourceExecutor为同一个池的别名。 */
    @Bean(name = {"collectionExecutor", "sourceExecutor"}, destroyMethod = "shutdownNow")
    public ExecutorService collectionExecutor(
            @Value("${research.executors.source.threads:8}") int threads,
            @Value("${research.executors.source.queue-capacity:64}") int capacity) {
        return pool("research-source-", threads, capacity);
    }

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService llmExecutor(
            @Value("${research.executors.llm.threads:3}") int threads,
            @Value("${research.executors.llm.queue-capacity:16}") int capacity) {
        return pool("research-llm-", threads, capacity);
    }

    /**
     * 执行身份门槛与第一、二、三步的同步协调，不能放进其子任务使用的采集/模型池。
     * 编排器用完成回调衔接分支，不在本池等待本池子任务；工作线程和队列均有界。
     */
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService workflowExecutor(
            @Value("${research.executors.workflow.threads:3}") int threads,
            @Value("${research.executors.workflow.queue-capacity:8}") int capacity) {
        return pool("research-workflow-", threads, capacity);
    }

    private static ExecutorService pool(String prefix, int threads, int capacity) {
        if (threads < 1 || capacity < 1) throw new IllegalArgumentException("线程数和队列容量必须大于0");
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory delegate = Executors.defaultThreadFactory();
        ThreadFactory factory = work -> {
            Thread thread = delegate.newThread(work);
            thread.setName(prefix + sequence.incrementAndGet());
            return thread;
        };
        // 饱和时拒绝提交，不能把采集或模型调用推回HTTP请求线程执行。
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), factory, new ThreadPoolExecutor.AbortPolicy());
    }
}
