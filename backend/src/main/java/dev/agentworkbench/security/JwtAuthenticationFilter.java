package dev.agentworkbench.security;

import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Collectors;

import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stateless JWT filter that binds authenticated user identity and tenant boundary to every request.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    public static final String ATTR_TENANT_ID = "authTenantId";
    public static final String ATTR_USERNAME = "authUsername";
    public static final String ATTR_USER_ID = "authUserId";
    public static final String ATTR_ROLES = "authRoles";

    private final JwtService jwtService;
    private final boolean enforce;

    public JwtAuthenticationFilter(
            JwtService jwtService,
            @Value("${app.auth.enforce:${auth.enforce:true}}") boolean enforce) {
        this.jwtService = jwtService;
        this.enforce = enforce;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : null;

        if (token != null && !token.isBlank()) {
            try {
                Claims claims = jwtService.parse(token);
                String userId = claims.getSubject();
                String tenantId = claims.get("tenant_id", String.class);
                String username = claims.get("username", String.class);
                String roles = claims.get("roles", String.class);
                if (userId == null || userId.isBlank() || tenantId == null || tenantId.isBlank()) {
                    throw new IllegalArgumentException("Missing required JWT subject or tenant_id claim");
                }
                String requestedTenant = request.getHeader("X-Tenant-Id");
                if (requestedTenant != null && !requestedTenant.isBlank() && !requestedTenant.equals(tenantId)) {
                    SecurityContextHolder.clearContext();
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Tenant header does not match authenticated JWT");
                    return;
                }
                var authorities = Arrays.stream((roles == null ? "USER" : roles).split(","))
                        .map(String::trim)
                        .filter(item -> !item.isBlank())
                        .map(item -> new SimpleGrantedAuthority("ROLE_" + item))
                        .collect(Collectors.toList());
                var authentication = new UsernamePasswordAuthenticationToken(userId, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);

                request.setAttribute(ATTR_TENANT_ID, tenantId);
                request.setAttribute(ATTR_USERNAME, username);
                request.setAttribute(ATTR_USER_ID, userId);
                request.setAttribute(ATTR_ROLES, roles == null ? "USER" : roles);
            } catch (Exception error) {
                SecurityContextHolder.clearContext();
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired JWT");
                return;
            }
        } else if (enforce && isProtectedPath(request)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Bearer JWT is required");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean isProtectedPath(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        String uri = request.getRequestURI();
        return !uri.startsWith("/api/v1/auth/")
                && !uri.equals("/actuator/health")
                && !uri.equals("/error")
                && !uri.equals("/health");
    }
}
