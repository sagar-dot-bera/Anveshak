package com.anveshak.DTOs;

import jakarta.validation.constraints.*;

public record LocalPaperSearchRequest(
        @NotBlank @Size(max = 4000) String query,
        @DecimalMin("-1.0") @DecimalMax("1.0") double threshold) {}
