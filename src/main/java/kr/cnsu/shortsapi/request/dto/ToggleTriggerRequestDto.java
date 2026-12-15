package kr.cnsu.shortsapi.request.dto;

import jakarta.validation.constraints.NotNull;

public record ToggleTriggerRequestDto(@NotNull Boolean active) {}
