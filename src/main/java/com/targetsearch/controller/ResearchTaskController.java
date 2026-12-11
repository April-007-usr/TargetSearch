package com.targetsearch.controller;

import com.targetsearch.service.ResearchService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/research/tasks")
public class ResearchTaskController {
    private final ResearchService researchService;

    public ResearchTaskController(ResearchService researchService) {
        this.researchService = researchService;
    }

    @PostMapping
    public ResearchService.Result create(@Valid @RequestBody CreateResearchRequest request) {
        return researchService.research(request.target().trim());
    }

    @ExceptionHandler(ResearchService.CallFailed.class)
    public ResponseEntity<ResearchService.Result> callFailed(ResearchService.CallFailed failure) {
        return ResponseEntity.status(failure.timeout() ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY)
                .body(failure.result());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, String>> invalidRequest(Exception failure) {
        return ResponseEntity.badRequest().body(Map.of("message", "请提交 JSON 格式的 target，靶点名称须为1–80个字符且不能为空。"));
    }

    public record CreateResearchRequest(
            @NotBlank(message = "靶点名称不能为空")
            @Size(max = 80, message = "靶点名称不能超过80个字符")
            String target
    ) {}

}
