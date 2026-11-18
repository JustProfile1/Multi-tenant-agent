package dev.agentworkbench;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.util.Arrays;
import java.util.stream.Collectors;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtService jwtService;
    private final boolean enforce;

    public JwtAuthenticationFilter(JwtService jwtService,
                                   @Value("${auth.enforce:false}") boolean enforce) {
        this.jwtService = jwtService;
        this.enforce = enforce;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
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
                var authorities = Arrays.stream((roles == null ? "USER" : roles).split(","))
                        .map(String::trim).filter(item -> !item.isBlank())
                        .map(item -> new SimpleGrantedAuthority("ROLE_" + item))
                        .collect(Collectors.toList());
                var authentication = new UsernamePasswordAuthenticationToken(userId, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
                String requestedTenant = request.getHeader("X-Tenant-Id");
                if (requestedTenant != null && !requestedTenant.isBlank() && !requestedTenant.equals(tenantId)) {
                    SecurityContextHolder.clearContext();
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Tenant does not match JWT");
                    return;
                }
                request.setAttribute("authTenantId", tenantId);
                request.setAttribute("authUsername", username);
                request.setAttribute("authUserId", userId);
            } catch (Exception error) {
                SecurityContextHolder.clearContext();
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired JWT");
                return;
            }
        } else if (enforce && !"OPTIONS".equalsIgnoreCase(request.getMethod())
                && !request.getRequestURI().startsWith("/api/v1/auth/")) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Bearer JWT is required");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
