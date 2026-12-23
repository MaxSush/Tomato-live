package com.tomato.live.eval.dto;

import java.util.UUID;

public record EvalRiderDto(UUID id, String token, int capacity) {
}