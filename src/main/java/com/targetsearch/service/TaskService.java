package com.targetsearch.service;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.task.NodeExecution;
import com.targetsearch.task.NodeStatus;
import com.targetsearch.task.ResearchTask;
import com.targetsearch.task.TaskRepository;
import com.targetsearch.task.TaskStatus;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * 管理任务与步骤的执行状态，不调度线程、不调用数据源或模型。
 * 依赖就绪条件由编排器判断；本类校验状态流转并通过版本校验合并并发更新。
 */
@Service
public class TaskService {
    private static final int MAX_UPDATE_ATTEMPTS = 8;
    private record Step(String id, String name) {}
    private static final List<Step> STEPS = List.of(
            new Step("identity", "靶点身份与可药性"),
            new Step("biology", "生物学与通路"),
            new Step("structure", "PDB 结构实查"),
            new Step("indication", "适应症与证据分级"),
            new Step("competition", "竞争格局"),
            new Step("strategy", "差异化策略"),
            new Step("assessment", "综合评估"));

    private final TaskRepository repository;

    public TaskService(TaskRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository不能为空");
    }

    /** 仅创建任务；identity待调度，其余步骤等待编排器放行。 */
    public ResearchTask createTask(String target) {
        String value = target == null ? "" : target.trim();
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}")) {
            throw new IllegalArgumentException("请输入1–80个字符的人类基因名称，仅允许字母、数字、点、下划线及连字符");
        }
        Instant now = Instant.now();
        List<NodeExecution> nodes = STEPS.stream().map(step -> new NodeExecution(
                step.id(), step.name(), "identity".equals(step.id()) ? NodeStatus.QUEUED : NodeStatus.BLOCKED,
                0, null, null, 0, "identity".equals(step.id()) ? "等待调度" : "等待前置依赖", null)).toList();
        for (int attempt = 0; attempt < 3; attempt++) {
            ResearchTask task = new ResearchTask(UUID.randomUUID().toString(), value, TaskStatus.QUEUED,
                    now, now, null, null, "任务已创建，等待调度", nodes);
            if (repository.create(task)) return task;
        }
        throw new IllegalStateException("无法分配唯一任务编号");
    }

    /** 不存在或已过期时抛出异常，不将存储故障当成任务不存在。 */
    public ResearchTask getTask(String taskId) {
        requireTaskId(taskId);
        return repository.findById(taskId).orElseThrow(() -> missingTask(taskId)).task();
    }

    /**
     * 更新整体状态。同一状态重复提交为幂等操作；终态不能恢复到运行状态。
     * COMPLETED/PARTIAL要求所有步骤结束；节点全部完成也不会自动结束任务，
     * 编排器应在报告组装结束后显式提交整体终态。
     */
    public ResearchTask updateTaskStatus(String taskId, TaskStatus status, String message) {
        Objects.requireNonNull(status, "status不能为空");
        return update(taskId, task -> transitionTask(task, status, message));
    }

    /** 将结果和整体终态在同一次版本更新中写入，避免页面先看到结束却读不到结果。 */
    public ResearchTask finishTaskWithResult(String taskId, TaskStatus status, String message, CollectionResult result) {
        Objects.requireNonNull(result, "result不能为空");
        if (!Objects.equals(taskId, result.requestId())) throw new IllegalArgumentException("结果编号与任务编号不一致");
        if (status != TaskStatus.COMPLETED && status != TaskStatus.PARTIAL && status != TaskStatus.FAILED) {
            throw new IllegalArgumentException("结果只能随完成、部分完成或失败状态一起保存");
        }
        return update(taskId, task -> {
            if (task.status() != TaskStatus.RUNNING) throw new IllegalStateException("任务已结束或尚未开始，拒绝结果写回");
            return transitionTask(task, status, message);
        }, result);
    }

    public Optional<CollectionResult> getTaskResult(String taskId) {
        getTask(taskId);
        return repository.findResultById(taskId);
    }

    private static ResearchTask transitionTask(ResearchTask task, TaskStatus status, String message) {
        if (task.status() == status) return task;
        if (task.status().isTerminal()) throw new IllegalStateException("任务已结束，不能改变状态");
        if (status == TaskStatus.QUEUED) throw new IllegalStateException("任务不能退回排队状态");
        if ((status == TaskStatus.COMPLETED || status == TaskStatus.PARTIAL)
                && task.status() != TaskStatus.RUNNING) {
            throw new IllegalStateException("任务尚未开始，不能标记完成");
        }
        validateCompletion(task, status);
        Instant now = now(task);
        List<NodeExecution> nodes = status.isTerminal() ? closePendingNodes(task.nodes(), status, now) : task.nodes();
        return new ResearchTask(task.taskId(), task.target(), status, task.createdAt(), now,
                status == TaskStatus.RUNNING ? now : task.startedAt(), status.isTerminal() ? now : null,
                message, nodes);
    }

    /**
     * 更新单个步骤，只修改该步骤，保留最新快照中的其他步骤。
     * expectedAttempt必须匹配当前执行次数；首次开始时传0，RUNNING成功后计数变为1，
     * 后续回调传1。重复终态回调保持原结果，不覆盖时间和错误说明。
     * 本模块不提供终态步骤重跑，未来需单独定义重跑及历史保存规则。
     */
    public ResearchTask updateNodeStatus(String taskId, String nodeId, int expectedAttempt,
            NodeStatus status, String message, String errorMessage) {
        if (nodeId == null || nodeId.isBlank()) throw new IllegalArgumentException("nodeId不能为空");
        if (expectedAttempt < 0) throw new IllegalArgumentException("expectedAttempt不能小于0");
        Objects.requireNonNull(status, "status不能为空");
        if (status == NodeStatus.FAILED && (errorMessage == null || errorMessage.isBlank())) {
            throw new IllegalArgumentException("步骤失败时必须提供errorMessage");
        }
        return update(taskId, task -> {
            if (task.status() != TaskStatus.RUNNING) throw new IllegalStateException("只有运行中的任务可以更新步骤");
            List<NodeExecution> nodes = new ArrayList<>(task.nodes());
            int index = -1;
            for (int i = 0; i < nodes.size(); i++) {
                if (nodes.get(i).nodeId().equals(nodeId)) { index = i; break; }
            }
            if (index < 0) throw new NoSuchElementException("任务中不存在步骤：" + nodeId);
            NodeExecution node = nodes.get(index);
            if (node.attempt() != expectedAttempt) throw new IllegalStateException("步骤执行次数已变化，拒绝旧执行结果");
            if (node.status() == status) return task;
            if (!canTransition(node.status(), status)) {
                throw new IllegalStateException("不允许的步骤状态流转：" + node.status() + " → " + status);
            }
            Instant now = now(task);
            boolean starting = status == NodeStatus.RUNNING;
            Instant startedAt = starting ? now : node.startedAt();
            int attempt = starting ? Math.incrementExact(node.attempt()) : node.attempt();
            nodes.set(index, new NodeExecution(node.nodeId(), node.nodeName(), status, attempt,
                    startedAt, status.isTerminal() ? now : null, elapsed(startedAt, now), message, errorMessage));
            return new ResearchTask(task.taskId(), task.target(), task.status(), task.createdAt(), now,
                    task.startedAt(), task.finishedAt(), task.message(), nodes);
        });
    }

    /**
     * 逻辑取消：关闭未结束步骤并拒绝后续结果。
     * 不保证底层HTTP或模型请求已经停止；执行模块仍须检查任务状态并尽力中断调用。
     */
    public ResearchTask cancelTask(String taskId) {
        return updateTaskStatus(taskId, TaskStatus.CANCELLED, "任务已逻辑取消，后续执行结果不再接收");
    }

    private ResearchTask update(String taskId, UnaryOperator<ResearchTask> change) {
        return update(taskId, change, null);
    }

    private ResearchTask update(String taskId, UnaryOperator<ResearchTask> change, CollectionResult result) {
        requireTaskId(taskId);
        for (int attempt = 0; attempt < MAX_UPDATE_ATTEMPTS; attempt++) {
            TaskRepository.StoredTask stored = repository.findById(taskId).orElseThrow(() -> missingTask(taskId));
            ResearchTask updated = change.apply(stored.task());
            if (updated == stored.task()) return stored.task();
            TaskRepository.UpdateResult outcome = result == null ? repository.compareAndSet(updated, stored.version())
                    : repository.compareAndSet(updated, stored.version(), result);
            switch (outcome) {
                case UPDATED -> { return updated; }
                case NOT_FOUND -> throw missingTask(taskId);
                // 只重读和合并状态，绝不在重试函数里执行外部业务调用。
                case VERSION_CONFLICT -> { }
            }
        }
        throw new ConcurrentModificationException("任务更新连续发生版本冲突，请稍后重试");
    }

    private static void validateCompletion(ResearchTask task, TaskStatus status) {
        if (status != TaskStatus.COMPLETED && status != TaskStatus.PARTIAL) return;
        boolean allCompleted = task.nodes().stream().allMatch(n -> n.status() == NodeStatus.COMPLETED);
        if (status == TaskStatus.COMPLETED && !allCompleted) {
            throw new IllegalStateException("仍有步骤未完整完成，不能标记任务完整完成");
        }
        if (status == TaskStatus.PARTIAL) {
            boolean allEnded = task.nodes().stream().allMatch(n -> n.status().isTerminal());
            boolean usable = task.nodes().stream().anyMatch(n -> n.status() == NodeStatus.COMPLETED || n.status() == NodeStatus.PARTIAL);
            if (!allEnded || !usable || allCompleted) {
                throw new IllegalStateException("部分完成要求所有步骤结束，且同时存在可用结果和执行缺口");
            }
        }
    }

    private static boolean canTransition(NodeStatus from, NodeStatus to) {
        return switch (from) {
            case BLOCKED -> to == NodeStatus.QUEUED || to == NodeStatus.SKIPPED
                    || to == NodeStatus.CANCELLED || to == NodeStatus.TIMED_OUT || to == NodeStatus.INTERRUPTED;
            case QUEUED -> to == NodeStatus.RUNNING || to == NodeStatus.FAILED || to == NodeStatus.SKIPPED
                    || to == NodeStatus.CANCELLED || to == NodeStatus.TIMED_OUT || to == NodeStatus.INTERRUPTED;
            case RUNNING -> to.isTerminal() && to != NodeStatus.SKIPPED;
            default -> false;
        };
    }

    private static List<NodeExecution> closePendingNodes(List<NodeExecution> nodes, TaskStatus status, Instant now) {
        return nodes.stream().map(node -> {
            if (node.status().isTerminal()) return node;
            NodeStatus closed = switch (status) {
                case CANCELLED -> NodeStatus.CANCELLED;
                case TIMED_OUT -> NodeStatus.TIMED_OUT;
                case INTERRUPTED -> NodeStatus.INTERRUPTED;
                // 失败导致流程提前结束：等待中的步骤跳过，在途步骤逻辑取消。
                case FAILED -> node.status() == NodeStatus.RUNNING ? NodeStatus.CANCELLED : NodeStatus.SKIPPED;
                default -> throw new IllegalStateException("完成任务时不能遗留未结束步骤");
            };
            return new NodeExecution(node.nodeId(), node.nodeName(), closed, node.attempt(), node.startedAt(), now,
                    elapsed(node.startedAt(), now), "整体任务已结束：" + status + "，本步骤停止接收结果", null);
        }).toList();
    }

    private static long elapsed(Instant startedAt, Instant now) {
        return startedAt == null ? 0 : Math.max(0, Duration.between(startedAt, now).toMillis());
    }

    private static Instant now(ResearchTask task) {
        Instant now = Instant.now();
        return now.isBefore(task.updatedAt()) ? task.updatedAt() : now;
    }

    private static void requireTaskId(String taskId) {
        if (taskId == null || taskId.isBlank()) throw new IllegalArgumentException("taskId不能为空");
    }

    private static NoSuchElementException missingTask(String taskId) {
        return new NoSuchElementException("任务不存在或已过期：" + taskId);
    }
}
