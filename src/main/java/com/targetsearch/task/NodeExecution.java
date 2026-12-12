package com.targetsearch.task;

import java.time.Instant;
import java.util.Objects;

/**
 * 单个步骤在当前执行尝试中的不可变快照。重新执行时增加 attempt，历史另行保存。
 *
 * @param nodeId 稳定的步骤标识，例如 identity、biology、structure
 * @param nodeName 页面展示的步骤名称
 * @param status 当前步骤状态
 * @param attempt 执行尝试次数；尚未执行为 0，首次执行为 1
 * @param startedAt 本次尝试开始时间，未开始时为 null
 * @param finishedAt 本次尝试结束时间，未结束时为 null
 * @param elapsedMs 本次尝试已执行的毫秒数，等待调度的时间不计入
 * @param message 执行说明或部分完成的缺口说明
 * @param errorMessage 失败说明，无错误时为 null；不应包含密钥等敏感信息
 */
public record NodeExecution(
        String nodeId,
        String nodeName,
        NodeStatus status,
        int attempt,
        Instant startedAt,
        Instant finishedAt,
        long elapsedMs,
        String message,
        String errorMessage) {

    public NodeExecution {
        Objects.requireNonNull(nodeId, "nodeId不能为空");
        Objects.requireNonNull(nodeName, "nodeName不能为空");
        Objects.requireNonNull(status, "status不能为空");
        if (attempt < 0) throw new IllegalArgumentException("attempt不能小于0");
        if (elapsedMs < 0) throw new IllegalArgumentException("elapsedMs不能小于0");
    }
}
