package com.targetsearch.task;

/** 整体调研任务的执行状态，不表示科学证据的强弱。 */
public enum TaskStatus {
    /** 已接收，等待调度。 */
    QUEUED,
    /** 正在采集、分析或组装报告。 */
    RUNNING,
    /** 所有必需步骤均已完整执行。 */
    COMPLETED,
    /** 已结束，有可用结果，但存在失败步骤或采集缺口。 */
    PARTIAL,
    /** 无法完成调研，例如身份核验失败。 */
    FAILED,
    /** 已取消；请求取消但仍在收尾时尚不能使用此状态。 */
    CANCELLED,
    /** 超过整个任务的时间预算。 */
    TIMED_OUT,
    /** 服务重启等原因导致执行中断，等待后续重跑。 */
    INTERRUPTED;

    /** 是否已经结束当前这次执行。 */
    public boolean isTerminal() {
        return switch (this) {
            case QUEUED, RUNNING -> false;
            default -> true;
        };
    }
}
