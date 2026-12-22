package com.tomato.live.eval;

import com.tomato.live.eval.EvalDtos.ActorsRequest;
import com.tomato.live.eval.EvalDtos.ActorsResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
@Tag(name = "Eval hooks")
public class EvalController {

    private final EvalService service;

    public EvalController(EvalService service) {
        this.service = service;
    }

    @PostMapping("/actors")
    public ActorsResponse actors(@Valid @RequestBody ActorsRequest req) {
        return service.create(req);
    }
}