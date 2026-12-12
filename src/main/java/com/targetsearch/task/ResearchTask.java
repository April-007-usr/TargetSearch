package com.targetsearch.task;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 一次调研任务的不可变快照。状态更新时创建新快照，由后续任务服务负责保存。
 *
 * @param taskId 整个流程共用的任务编号
 * @param target 用户提交的靶点名称；核验后的身份由业务结果保存
 * @param status 整体执行状态
 * @param createdAt 创建时间
 * @param updatedAt 最近一次快照更新时间
 * @param startedAt 实际开始时间，未开始时为 null
 * @param finishedAt 结束时间，未结束时为 null
 * @param message 面向页面的执行说明
 * @param nodes 各步骤的执行快照，不包含原始证据和模型正文
 */
public record ResearchTask(
        String taskId,
        String target,
        TaskStatus status,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant finishedAt,
        String message,
        List<NodeExecution> nodes) {

    public ResearchTask {
        Objects.requireNonNull(taskId, "taskId不能为空");
        Objects.requireNonNull(target, "target不能为空");
        Objects.requireNonNull(status, "status不能为空");
        Objects.requireNonNull(createdAt, "createdAt不能为空");
        Objects.requireNonNull(updatedAt, "updatedAt不能为空");
        // 防止外部修改列表，导致已经发布或保存的快照发生变化。
        nodes = List.copyOf(nodes);
    }
}
