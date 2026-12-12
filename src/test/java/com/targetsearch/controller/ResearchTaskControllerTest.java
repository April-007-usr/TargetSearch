package com.targetsearch.controller;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.service.ResearchOrchestrator;
import com.targetsearch.service.TaskService;
import com.targetsearch.task.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResearchTaskControllerTest {
    private final ResearchOrchestrator orchestrator = mock(ResearchOrchestrator.class);
    private final TaskService tasks = mock(TaskService.class);
    private MockMvc mvc;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new ResearchTaskController(orchestrator, tasks)).build();
    }

    @Test void submitsToOrchestratorAndImmediatelyReturnsTaskId() throws Exception {
        when(orchestrator.submit("MRGPRX2")).thenReturn(new ResearchOrchestrator.Submission("test-task", new CompletableFuture<>()));
        mvc.perform(post("/api/research/tasks").contentType("application/json").content("{\"target\":\" MRGPRX2 \"}"))
                .andExpect(status().isAccepted()).andExpect(header().string("Location", "/api/research/tasks/test-task"))
                .andExpect(jsonPath("$.taskId").value("test-task"));
        verify(orchestrator).submit("MRGPRX2");
        verifyNoInteractions(tasks);
    }

    @Test void validatesInputBeforeCreatingTask() throws Exception {
        mvc.perform(post("/api/research/tasks").contentType("application/json").content("{\"target\":\"bad query\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(orchestrator);
    }

    @Test void exposesStateWithoutReturningLargeResult() throws Exception {
        when(tasks.getTask("test-task")).thenReturn(task(TaskStatus.RUNNING));
        mvc.perform(get("/api/research/tasks/test-task")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RUNNING")).andExpect(jsonPath("$.nodes").isArray());
        verify(tasks, never()).getTaskResult(anyString());
    }

    @Test void resultIsPendingUntilTaskEnds() throws Exception {
        when(tasks.getTask("test-task")).thenReturn(task(TaskStatus.RUNNING));
        mvc.perform(get("/api/research/tasks/test-task/result")).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.task.status").value("RUNNING")).andExpect(jsonPath("$.result").doesNotExist());
        verify(tasks, never()).getTaskResult(anyString());
    }

    @Test void completedResultComesFromStorage() throws Exception {
        when(tasks.getTask("test-task")).thenReturn(task(TaskStatus.PARTIAL));
        when(tasks.getTaskResult("test-task")).thenReturn(Optional.of(new CollectionResult("test-task", "MRGPRX2",
                "PARTIAL", null, 10, "保留诊断数据", List.of(), List.of(), null)));
        mvc.perform(get("/api/research/tasks/test-task/result")).andExpect(status().isOk())
                .andExpect(jsonPath("$.task.status").value("PARTIAL")).andExpect(jsonPath("$.result.requestId").value("test-task"));
    }

    @Test void failedTaskMayHaveNoCollectionResult() throws Exception {
        when(tasks.getTask("test-task")).thenReturn(task(TaskStatus.FAILED));
        when(tasks.getTaskResult("test-task")).thenReturn(Optional.empty());
        mvc.perform(get("/api/research/tasks/test-task/result")).andExpect(status().isOk())
                .andExpect(jsonPath("$.task.status").value("FAILED")).andExpect(jsonPath("$.result").doesNotExist());
    }

    @Test void cancellationDelegatesToOrchestrator() throws Exception {
        when(orchestrator.cancelTask("test-task")).thenReturn(task(TaskStatus.CANCELLED));
        mvc.perform(post("/api/research/tasks/test-task/cancel")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        verify(orchestrator).cancelTask("test-task");
    }

    @Test void returnsUsefulHttpErrorsWithoutInternalDetails() throws Exception {
        when(tasks.getTask("missing")).thenThrow(new NoSuchElementException("private"));
        mvc.perform(get("/api/research/tasks/missing")).andExpect(status().isNotFound());
        when(tasks.getTask("outage")).thenThrow(new DataAccessResourceFailureException("private"));
        mvc.perform(get("/api/research/tasks/outage")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("任务服务暂不可用，请检查Redis连接或稍后重试"));
        when(orchestrator.cancelTask("ended")).thenThrow(new IllegalStateException("private"));
        mvc.perform(post("/api/research/tasks/ended/cancel")).andExpect(status().isConflict());
    }

    private ResearchTask task(TaskStatus status) {
        Instant time = Instant.parse("2026-12-12T01:00:00Z");
        return new ResearchTask("test-task", "MRGPRX2", status, time, time, time,
                status.isTerminal() ? time : null, "执行说明", List.of());
    }
}
