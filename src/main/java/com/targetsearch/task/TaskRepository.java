package com.targetsearch.task;

import com.targetsearch.model.collection.CollectionResult;
import java.util.Objects;
import java.util.Optional;

/**
 * 任务快照存储。这里只负责存取和并发版本校验，不决定业务状态如何流转。
 * 存储故障应抛出异常，不能当成任务不存在或版本冲突。
 */
public interface TaskRepository {

    /** 创建版本为 1 的任务；编号已存在时返回 false，不覆盖原记录。 */
    boolean create(ResearchTask task);

    /** 查询快照及版本；不存在或已过期时返回空，不刷新保留期限。 */
    Optional<StoredTask> findById(String taskId);

    /**
     * 仅当存储版本等于 expectedVersion 时替换快照，成功后版本加 1。
     * 冲突时调用方应重读最新任务并合并自己的修改，不能直接重放旧快照。
     * 不存在的任务不会被重新创建。此方法不自动重试，也不执行任何采集。
     */
    default UpdateResult compareAndSet(ResearchTask task, long expectedVersion) {
        return compareAndSet(task, expectedVersion, null);
    }

    /** 原子更新快照及第一步结果；result为null时保留已有结果，不删除。 */
    UpdateResult compareAndSet(ResearchTask task, long expectedVersion, CollectionResult result);

    /** 结果与任务存放在同一个Redis Hash内，共享保留期限。 */
    Optional<CollectionResult> findResultById(String taskId);

    /** 存储版本独立于任务业务字段，调用方更新时必须保留所读取的版本。 */
    record StoredTask(ResearchTask task, long version) {
        public StoredTask {
            Objects.requireNonNull(task, "task不能为空");
            if (version < 1) throw new IllegalArgumentException("version必须大于0");
        }
    }

    enum UpdateResult {
        UPDATED,
        VERSION_CONFLICT,
        NOT_FOUND
    }
}
