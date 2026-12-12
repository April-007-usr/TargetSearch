package com.targetsearch.task;

/** 工作流中单个步骤的执行状态。 */
public enum NodeStatus {
    /** 前置依赖尚未就绪，不能调度。 */
    BLOCKED,
    /** 依赖已就绪，等待执行资源。 */
    QUEUED,
    RUNNING,
    /** 步骤已完整执行；无命中也可以是正常完成。 */
    COMPLETED,
    /** 已结束并保留可用结果，但部分采集或分析未完成。 */
    PARTIAL,
    FAILED,
    /** 因前置失败或执行规则而跳过，不等同于查询无命中。 */
    SKIPPED,
    CANCELLED,
    TIMED_OUT,
    INTERRUPTED;

    /** 是否已经结束当前这次执行。 */
    public boolean isTerminal() {
        return switch (this) {
            case BLOCKED, QUEUED, RUNNING -> false;
            default -> true;
        };
    }
}
