package com.tomato.live.ratelimit.filter;

import com.tomato.live.auth.security.ActorPrincipal;
import com.tomato.live.common.error.ApiErrorResponse;
import com.tomato.live.ratelimit.config.RateLimitProperties;
import com.tomato.live.ratelimit.service.RateLimitBucket;
import com.tomato.live.ratelimit.service.RateLimitDecision;
import com.tomato.live.ratelimit.service.RateLimitService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

public class RateLimitFilter extends OncePerRequestFilter {

    private static final Pattern RIDER_LOCATION_PATTERN = Pattern.compile("^/api/riders/[^/]+/location$");
    private static final Pattern RIDER_OFFERS_PATTERN = Pattern.compile("^/api/riders/[^/]+/offers(?:/.*)?$");

    private final RateLimitService rateLimitService;
    private final RateLimitProperties properties;
    private final JsonMapper jsonMapper;

    public RateLimitFilter(RateLimitService rateLimitService, RateLimitProperties properties, JsonMapper jsonMapper) {
        this.rateLimitService = rateLimitService;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain filterChain) throws ServletException, IOException {
        if (!properties.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = normalizePath(request);
        if (isExempt(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        RateLimitBucket bucket = resolveBucket(path);
        String subjectKey = resolveSubjectKey(bucket, request);
        if (subjectKey == null) {
            // Unauthenticated call to a protected route — let Spring Security return 401 UNAUTHORIZED
            filterChain.doFilter(request, response);
            return;
        }

        RateLimitDecision decision = rateLimitService.tryConsume(bucket, subjectKey);
        response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Long.toString(decision.remaining()));

        if (!decision.allowed()) {
            response.setHeader("Retry-After", Long.toString(decision.retryAfterSeconds()));
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);

            ApiErrorResponse error = new ApiErrorResponse(
                    "RATE_LIMIT_EXCEEDED",
                    "Rate limit exceeded. Please retry later.",
                    List.of(),
                    Instant.now(),
                    request.getRequestURI()
            );
            jsonMapper.writeValue(response.getOutputStream(), error);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private String normalizePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private boolean isExempt(String path) {
        return path.equals("/api/eval/actors")
                || path.equals("/api/payments/webhook")
                || path.equals("/actuator/health")
                || path.startsWith("/actuator/health/")
                || path.equals("/docs")
                || path.startsWith("/docs/")
                || path.equals("/swagger-ui.html")
                || path.startsWith("/swagger-ui/")
                || path.equals("/v3/api-docs")
                || path.startsWith("/v3/api-docs/");
    }

    private RateLimitBucket resolveBucket(String path) {
        if (path.equals("/api/support/ask") || path.startsWith("/api/support/")) {
            return RateLimitBucket.SUPPORT;
        }
        if (RIDER_LOCATION_PATTERN.matcher(path).matches()) {
            return RateLimitBucket.LOCATION;
        }
        if (path.equals("/api/orders")
                || path.startsWith("/api/orders/")
                || RIDER_OFFERS_PATTERN.matcher(path).matches()) {
            return RateLimitBucket.ORDERS;
        }
        if (path.equals("/api/auth/register") || path.equals("/api/auth/token")) {
            return RateLimitBucket.AUTH;
        }
        return RateLimitBucket.DEFAULT;
    }

    private String resolveSubjectKey(RateLimitBucket bucket, HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof ActorPrincipal principal) {
            return principal.actorId().toString();
        }
        if (bucket == RateLimitBucket.AUTH) {
            String remoteAddr = request.getRemoteAddr();
            return "ip:" + (remoteAddr != null ? remoteAddr : "unknown");
        }
        return null;
    }
}
