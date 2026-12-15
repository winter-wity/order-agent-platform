package com.fitllm.orderagent.controller;

import com.fitllm.orderagent.agent.ProductAnalysisAgent;
import com.fitllm.orderagent.common.ApiResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agent")
public class ProductAgentController {

    private final ProductAnalysisAgent agent;

    public ProductAgentController(ProductAnalysisAgent agent) {
        this.agent = agent;
    }

    @PostMapping("/ask")
    public ApiResponse<ProductAnalysisAgent.AgentAnswer> ask(@RequestBody QuestionRequest request) {
        return ApiResponse.success(agent.ask(request.question()));
    }

    public record QuestionRequest(String question) {
    }
}
