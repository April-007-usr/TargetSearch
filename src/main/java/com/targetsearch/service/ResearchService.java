package com.targetsearch.service;

import com.targetsearch.agents.TargetIdentityAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class ResearchService {
    private static final Logger log = LoggerFactory.getLogger(ResearchService.class);
    private final TargetIdentityAgent agent;

    public ResearchService(TargetIdentityAgent agent) {
        this.agent = agent;
    }

    public Result research(String target) {
        String requestId = UUID.randomUUID().toString();
        long started = System.nanoTime();
        try {
            String answer = agent.run(target);
            long elapsedMs = elapsed(started);
            log.info("DeepSeek 调用完成 requestId={} elapsedMs={}", requestId, elapsedMs);
            return new Result(requestId, target, "COMPLETED", answer, elapsedMs, "DeepSeek 调用完成");
        } catch (RuntimeException cause) {
            boolean timeout = isTimeout(cause);
            // 不输出远端错误正文、密钥或模型回答。
            log.warn("DeepSeek 调用失败 requestId={} elapsedMs={} errorType={}",
                    requestId, elapsed(started), cause.getClass().getSimpleName());
            Result result = new Result(requestId, target, "FAILED", "", elapsed(started), timeout
                    ? "DeepSeek 请求超时，请稍后重试。"
                    : "DeepSeek 调用失败，请检查服务端模型名称、密钥、额度或网络。请求未自动重试。");
            throw new CallFailed(result, timeout, cause);
        }
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static boolean isTimeout(Throwable cause) {
        for (Throwable current = cause; current != null; current = current.getCause()) {
            if (current instanceof SocketTimeoutException || current instanceof HttpTimeoutException
                    || current instanceof io.netty.handler.timeout.TimeoutException) return true;
        }
        return false;
    }

    public record Result(String requestId, String target, String status, String answer, long elapsedMs, String message) {}

    public static class CallFailed extends RuntimeException {
        private final Result result;
        private final boolean timeout;

        public CallFailed(Result result, boolean timeout, Throwable cause) {
            super(result.message(), cause);
            this.result = result;
            this.timeout = timeout;
        }

        public Result result() { return result; }
        public boolean timeout() { return timeout; }
    }
}
