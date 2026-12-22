package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Thin client for the Anthropic Messages API (tool use). */
@Component
public class LlmClient {

    private final RestClient http;
    private final ObjectMapper om;
    private final String apiKey;
    private final String model;
    private final int maxTokens;

    public LlmClient(ObjectMapper om,
                     @Value("${app.support.llm.api-key:}") String apiKey,
                     @Value("${app.support.llm.base-url}") String baseUrl,
                     @Value("${app.support.llm.model}") String model,
                     @Value("${app.support.llm.max-tokens}") int maxTokens,
                     @Value("${app.support.llm.timeout-seconds}") int timeoutSeconds) {
        this.om = om;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.maxTokens = maxTokens;

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(timeoutSeconds * 1000);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public boolean enabled() {
        return !apiKey.isEmpty();
    }

    public JsonNode create(String system, ArrayNode tools, ArrayNode messages) {
        ObjectNode body = om.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("system", system);
        body.set("tools", tools);
        body.set("messages", messages);

        return http.post()
                .uri("/v1/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode.class);
    }
}