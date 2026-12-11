package com.targetsearch.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/research/tasks")
public class ResearchTaskController {

    @PostMapping
    public ResponseEntity<ResearchReceipt> create(@Valid @RequestBody CreateResearchRequest request) {
        // 当前仅确认请求已接收，taskId 是关联标识，尚无任务执行或存储。
        ResearchReceipt receipt = new ResearchReceipt(
                UUID.randomUUID().toString(),
                request.target().trim(),
                "RECEIVED",
                "请求已接收，尚未执行调研。后台执行、存储和结果查询暂未接入。"
        );
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(receipt);
    }

    public record CreateResearchRequest(
            @NotBlank(message = "靶点名称不能为空")
            @Size(max = 80, message = "靶点名称不能超过80个字符")
            String target
    ) {}

    public record ResearchReceipt(String taskId, String target, String status, String message) {}
}
