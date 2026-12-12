package com.targetsearch.task;

import com.targetsearch.model.collection.CollectionResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 每个任务使用一个 Redis Hash：snapshot 保存 JSON，version 保存递增版本。
 * 活跃任务不过期；进入终态后开始计时，后续查询及终态更新不延长保留期。
 * 任务中断检测、重新执行和冲突合并由后续任务服务负责。
 */
@Repository
public class RedisTaskRepository implements TaskRepository {
    private static final String KEY_PREFIX = "research:task:";
    private static final List<String> FIELDS = List.of("snapshot", "version");

    // TTL 参数：0 表示活跃任务，不设置过期；正数表示终态保留毫秒数。
    private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then
                return 0
            end
            redis.call('HSET', KEYS[1], 'snapshot', ARGV[1])
            redis.call('HSET', KEYS[1], 'version', '1')
            if ARGV[2] ~= '0' then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 1
            """, Long.class);

    // 用字符串比较版本，递增交给 HINCRBY，避免 Lua 浮点数造成大整数精度损失。
    private static final DefaultRedisScript<Long> UPDATE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
                return -1
            end
            local version = redis.call('HGET', KEYS[1], 'version')
            if not version or not redis.call('HGET', KEYS[1], 'snapshot') then
                return redis.error_reply('Invalid task record')
            end
            if version ~= ARGV[1] then
                return 0
            end
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            redis.call('HSET', KEYS[1], 'snapshot', ARGV[2])
            if ARGV[4] ~= '' then
                redis.call('HSET', KEYS[1], 'result', ARGV[4])
            end
            if ARGV[3] == '0' then
                redis.call('PERSIST', KEYS[1])
            elseif redis.call('PTTL', KEYS[1]) == -1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[3])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final JsonMapper json = JsonMapper.builder().build();
    private final long retentionMillis;

    /** 可通过 research.task.retention 配置终态保留时间，默认24小时，使用ISO-8601时长。 */
    public RedisTaskRepository(StringRedisTemplate redis,
            @Value("${research.task.retention:PT24H}") Duration retention) {
        this.redis = Objects.requireNonNull(redis, "redis不能为空");
        Objects.requireNonNull(retention, "retention不能为空");
        try {
            retentionMillis = retention.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("任务保留时间过大", e);
        }
        if (retentionMillis < 1) throw new IllegalArgumentException("任务保留时间必须至少为1毫秒");
    }

    @Override
    public boolean create(ResearchTask task) {
        Objects.requireNonNull(task, "task不能为空");
        Long result = redis.execute(CREATE, List.of(key(task.taskId())),
                json.writeValueAsString(task), ttl(task));
        if (result == null) throw new IllegalStateException("Redis未返回任务创建结果");
        if (result == 1L) return true;
        if (result == 0L) return false;
        throw new IllegalStateException("Redis返回未知任务创建结果");
    }

    @Override
    public Optional<StoredTask> findById(String taskId) {
        // 单次 HMGET 同时读取快照与版本，避免两次查询之间被并发更新。
        List<String> values = redis.<String, String>opsForHash().multiGet(key(taskId), FIELDS);
        Object snapshot = values.get(0);
        Object version = values.get(1);
        if (snapshot == null && version == null) return Optional.empty();
        if (!(snapshot instanceof String payload) || !(version instanceof String text)) {
            throw new DataIntegrityViolationException("Redis任务记录缺少快照或版本");
        }
        try {
            ResearchTask task = json.readValue(payload, ResearchTask.class);
            if (task == null || !taskId.equals(task.taskId())) {
                throw new DataIntegrityViolationException("Redis任务快照与查询编号不一致");
            }
            return Optional.of(new StoredTask(task, Long.parseLong(text)));
        } catch (JacksonException | IllegalArgumentException e) {
            // 不把包含原始JSON的底层异常附加到日志链，避免泄露任务内容。
            throw new DataIntegrityViolationException("Redis任务快照或版本格式无效");
        }
    }

    @Override
    public UpdateResult compareAndSet(ResearchTask task, long expectedVersion, CollectionResult result) {
        Objects.requireNonNull(task, "task不能为空");
        if (expectedVersion < 1 || expectedVersion == Long.MAX_VALUE) {
            throw new IllegalArgumentException("expectedVersion必须大于0且小于Long.MAX_VALUE");
        }
        if (result != null && !task.taskId().equals(result.requestId())) {
            throw new IllegalArgumentException("结果编号必须与任务编号一致");
        }
        Long response = redis.execute(UPDATE, List.of(key(task.taskId())),
                Long.toString(expectedVersion), json.writeValueAsString(task), ttl(task),
                result == null ? "" : json.writeValueAsString(result));
        if (response == null) throw new IllegalStateException("Redis未返回任务更新结果");
        if (response == 1L) return UpdateResult.UPDATED;
        if (response == 0L) return UpdateResult.VERSION_CONFLICT;
        if (response == -1L) return UpdateResult.NOT_FOUND;
        throw new IllegalStateException("Redis返回未知任务更新结果");
    }

    @Override
    public Optional<CollectionResult> findResultById(String taskId) {
        String payload = redis.<String, String>opsForHash().get(key(taskId), "result");
        if (payload == null) return Optional.empty();
        try {
            CollectionResult result = json.readValue(payload, CollectionResult.class);
            if (result == null || !taskId.equals(result.requestId())) {
                throw new DataIntegrityViolationException("Redis结果与任务编号不一致");
            }
            return Optional.of(result);
        } catch (JacksonException e) {
            throw new DataIntegrityViolationException("Redis结果格式无效");
        }
    }

    private String ttl(ResearchTask task) {
        return task.status().isTerminal() ? Long.toString(retentionMillis) : "0";
    }

    private static String key(String taskId) {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("taskId不能为空");
        return KEY_PREFIX + taskId;
    }
}
