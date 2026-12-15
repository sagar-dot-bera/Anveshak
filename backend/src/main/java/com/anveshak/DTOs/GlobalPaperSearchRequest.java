package com.anveshak.DTOs;

import jakarta.validation.constraints.*;

public record GlobalPaperSearchRequest(
        @NotBlank @Size(max = 4000) String query,
        @Min(1) @Max(100) int limit,
        @DecimalMin("-1.0") @DecimalMax("1.0") double threshold) {}
