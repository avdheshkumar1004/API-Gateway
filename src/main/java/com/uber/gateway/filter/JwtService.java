package com.uber.gateway.filter;

import com.uber.gateway.config.AppProperties;
import com.uber.gateway.exception.JwtAuthException;
import com.uber.gateway.model.TokenClaims;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;

@Service
@RequiredArgsConstructor
public class JwtService {

    private final AppProperties properties;
    private SecretKey signingKey;

    @PostConstruct
    void init() {
        byte[] keyBytes = properties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8);
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
    }

    public TokenClaims validate(String token) {
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(signingKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            return TokenClaims.builder()
                    .userId(claims.getSubject())
                    .role(claims.get("role", String.class))
                    .email(claims.get("email", String.class))
                    .build();

        } catch (ExpiredJwtException ex) {
            throw new JwtAuthException("Token has expired");
        } catch (JwtException ex) {
            throw new JwtAuthException("Invalid token: " + ex.getMessage(), ex);
        }
    }
}
