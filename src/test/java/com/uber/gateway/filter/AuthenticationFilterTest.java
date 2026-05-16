package com.uber.gateway.filter;

import com.uber.gateway.config.AppProperties;
import com.uber.gateway.exception.JwtAuthException;
import com.uber.gateway.model.TokenClaims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthenticationFilterTest {

    @Mock
    private JwtService jwtService;

    @Mock
    private AppProperties properties;

    @Mock
    private AppProperties.Auth authProps;

    @Mock
    private GatewayFilterChain chain;

    private AuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        when(properties.getAuth()).thenReturn(authProps);
        when(authProps.getPublicPaths()).thenReturn(List.of("/actuator/health", "/fallback/**"));
        filter = new AuthenticationFilter(jwtService, properties);
        // chain.filter() stub only in tests that reach it; declared lenient so Mockito
        // doesn't complain when tests short-circuit with 401/403 before calling the chain.
        lenient().when(chain.filter(any())).thenReturn(Mono.empty());
    }

    @Test
    void publicPath_skipsAuthentication() {
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build());

        var gatewayFilter = filter.apply(new AuthenticationFilter.Config());
        StepVerifier.create(gatewayFilter.filter(exchange, chain))
                .verifyComplete();

        verify(jwtService, never()).validate(any());
    }

    @Test
    void missingAuthHeader_returns401() {
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/ride/request").build());

        var gatewayFilter = filter.apply(new AuthenticationFilter.Config());
        StepVerifier.create(gatewayFilter.filter(exchange, chain))
                .verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void validToken_propagatesUserHeaders() {
        var claims = TokenClaims.builder().userId("u-123").role("RIDER").email("r@uber.com").build();
        when(jwtService.validate("valid-token")).thenReturn(claims);

        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/ride/request")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
                        .build());

        var gatewayFilter = filter.apply(new AuthenticationFilter.Config());
        StepVerifier.create(gatewayFilter.filter(exchange, chain))
                .verifyComplete();

        verify(chain).filter(argThat(ex ->
                "u-123".equals(ex.getRequest().getHeaders().getFirst("X-User-Id")) &&
                "RIDER".equals(ex.getRequest().getHeaders().getFirst("X-User-Role"))));
    }

    @Test
    void wrongRole_returns403() {
        var claims = TokenClaims.builder().userId("u-456").role("RIDER").email("r@uber.com").build();
        when(jwtService.validate("valid-token")).thenReturn(claims);

        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.patch("/ride/driver/accept")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer valid-token")
                        .build());

        var config = new AuthenticationFilter.Config();
        config.setRequiredRole("DRIVER");

        StepVerifier.create(filter.apply(config).filter(exchange, chain))
                .verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void expiredToken_returns401() {
        when(jwtService.validate(any())).thenThrow(new JwtAuthException("Token has expired"));

        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/ride/request")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer expired-token")
                        .build());

        StepVerifier.create(filter.apply(new AuthenticationFilter.Config()).filter(exchange, chain))
                .verifyComplete();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
