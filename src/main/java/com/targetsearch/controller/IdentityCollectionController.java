package com.targetsearch.controller;

import com.targetsearch.model.collection.CollectionResult;
import com.targetsearch.service.IdentityCollectionService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/research/identity")
public class IdentityCollectionController {
    private final IdentityCollectionService service;
    public IdentityCollectionController(IdentityCollectionService service) { this.service = service; }

    @PostMapping("/collect")
    public ResponseEntity<CollectionResult> collect(@Valid @RequestBody Request request) {
        CollectionResult result = service.collect(request.target().trim());
        int status = result.identity() == null ? 422 : result.analysis() == null ? 200
                : "TIMED_OUT".equals(result.analysis().status()) ? 504
                : "FAILED".equals(result.analysis().status()) ? 502 : 200;
        return ResponseEntity.status(status).body(result);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, String>> invalid(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("message", "请输入1–80个字符的人类基因标准符号、别名或旧符号，仅允许字母、数字、点、下划线及连字符。"));
    }

    public record Request(@NotBlank @Size(max = 80)
            @Pattern(regexp = "\\s*[A-Za-z0-9][A-Za-z0-9._-]*\\s*") String target) {}
}
