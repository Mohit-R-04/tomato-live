package com.tomato.evaluation;

import com.tomato.common.exception.ApiException;
import com.tomato.config.TomatoProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Evaluation", description = "Actor seeding hook for automated evaluation (requires EVAL_MODE=true)")
public class EvalController {

    private final EvalService evalService;
    private final TomatoProperties properties;

    public EvalController(EvalService evalService, TomatoProperties properties) {
        this.evalService = evalService;
        this.properties = properties;
    }

    @PostMapping("/actors")
    @Operation(summary = "Create real rider, restaurant and customer actors and return their ids and JWTs")
    public EvalService.EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest request) {
        if (!properties.eval().enabled()) {
            throw ApiException.notFound("EVAL_DISABLED", "Evaluation endpoints are disabled on this deployment (set EVAL_MODE=true)");
        }
        return evalService.createActors(request);
    }
}
