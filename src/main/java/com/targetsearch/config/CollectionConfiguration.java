package com.targetsearch.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.concurrent.*;

@Configuration
@EnableConfigurationProperties(CollectionProperties.class)
public class CollectionConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService collectionExecutor() {
        return new ThreadPoolExecutor(6, 6, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(48), new ThreadPoolExecutor.AbortPolicy());
    }
}
