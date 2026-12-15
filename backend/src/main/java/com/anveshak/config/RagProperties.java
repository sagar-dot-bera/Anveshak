package com.anveshak.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties("rag")
@Validated
public record RagProperties(
        @DefaultValue("8") @Min(1) @Max(40) int topK,
        @DefaultValue("0.25") @DecimalMin("-1.0") @DecimalMax("1.0") double minSimilarity,
        @DefaultValue("6") @Min(1) @Max(20) int historyTurns,
        @DefaultValue("3000") @Min(256) @Max(16000) int historyBudget,
        @DefaultValue("10000") @Min(512) @Max(32000) int evidenceBudget) {}
