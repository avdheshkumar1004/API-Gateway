package com.uber.gateway.model;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class TokenClaims {
    private final String userId;
    private final String role;    // RIDER | DRIVER | ADMIN
    private final String email;
}
