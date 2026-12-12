package com.targetsearch.controller;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.service.ResearchOrchestrator;
import com.targetsearch.service.TaskService;
import com.targetsearch.task.ResearchTask;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.ConcurrentModificationException;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.RejectedExecutionException;

/** Controller只委托服务，不在HTTP请求线程执行调研。 */
@RestController
@RequestMapping("/api/research/tasks")
public class ResearchTaskController {
    private final ResearchOrchestrator orchestrator;
    private final TaskService tasks;

    public ResearchTaskController(ResearchOrchestrator orchestrator, TaskService tasks) {
        this.orchestrator = orchestrator;
        this.tasks = tasks;
    }

    @PostMapping
    public ResponseEntity<CreatedTask> create(@Valid @RequestBody Request request) {
        var submission = orchestrator.submit(request.target().trim());
        return ResponseEntity.accepted().location(URI.create("/api/research/tasks/" + submission.taskId()))
                .body(new CreatedTask(submission.taskId()));
    }

    @GetMapping("/{taskId}")
    public ResearchTask status(@PathVariable String taskId) { return tasks.getTask(taskId); }

    @GetMapping("/{taskId}/result")
    public ResponseEntity<TaskResult> result(@PathVariable String taskId) {
        ResearchTask task = tasks.getTask(taskId);
        if (!task.status().isTerminal()) return ResponseEntity.accepted().body(new TaskResult(task, null));
        return ResponseEntity.ok(new TaskResult(task, tasks.getTaskResult(taskId).orElse(null)));
    }

    @PostMapping("/{taskId}/cancel")
    public ResearchTask cancel(@PathVariable String taskId) { return orchestrator.cancelTask(taskId); }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> notFound(NoSuchElementException error) {
        return ResponseEntity.status(404).body(Map.of("message", "任务不存在或已过期"));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class, IllegalArgumentException.class})
    public ResponseEntity<Map<String, String>> invalid(Exception error) {
        return ResponseEntity.badRequest().body(Map.of("message", "请输入1–80个字符的人类基因名称，仅允许字母、数字、点、下划线及连字符"));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException error) {
        return ResponseEntity.status(409).body(Map.of("message", "任务状态已变化，请重新查询任务状态"));
    }

    @ExceptionHandler({DataAccessException.class, ConcurrentModificationException.class, RejectedExecutionException.class})
    public ResponseEntity<Map<String, String>> unavailable(Exception error) {
        return ResponseEntity.status(503).body(Map.of("message", "任务服务暂不可用，请检查Redis连接或稍后重试"));
    }

    public record Request(@NotBlank @Size(max = 80)
            @Pattern(regexp = "\\s*[A-Za-z0-9][A-Za-z0-9._-]*\\s*") String target) {}
    public record CreatedTask(String taskId) {}
    public record TaskResult(ResearchTask task, CollectionResult result) {}
}
