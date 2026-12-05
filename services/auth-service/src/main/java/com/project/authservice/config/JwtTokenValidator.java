package com.project.authservice.config;

import com.project.authservice.security.CustomUserDetailsService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class JwtTokenValidator extends OncePerRequestFilter {

    private final JwtProvider jwtProvider;
    private final CustomUserDetailsService customUserDetailsService;

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {

        String requestURI = request.getRequestURI();
        String method = request.getMethod();

        // المسارات العامة (Public) — لا تحتاج JWT
        // /me مقصودة — تمر عبر الفلتر لأنها محمية بالـ Token
        boolean isPublicPath =
                "OPTIONS".equalsIgnoreCase(method) ||
                requestURI.equals("/api/auth/register") ||
                requestURI.equals("/api/auth/login") ||
                requestURI.equals("/api/auth/verify-email") ||
                requestURI.equals("/api/auth/refresh-token") ||
                requestURI.startsWith("/swagger") ||
                requestURI.startsWith("/v3") ||
                requestURI.startsWith("/actuator");

        if (isPublicPath) {
            filterChain.doFilter(request, response);
            return;
        }

        String header = request.getHeader(JwtConstant.JWT_HEADER);

        if (header == null || !header.startsWith("Bearer ")) {
            log.warn("Missing or invalid Authorization header for URI: {}", requestURI);
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Missing or invalid token");
            return;
        }

        String token = header.substring(7);

        if (requestURI.startsWith("/internal/")) {
            if (!authenticateNotificationService(token, response)) return;
            filterChain.doFilter(request, response);
            return;
        }

        try {
            if (jwtProvider.isTokenExpired(token)) {
                response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Token expired");
                return;
            }

            // SERVICE credentials must never become a CUSTOMER/ADMIN by supplying an email claim.
            if (jwtProvider.isServiceToken(token)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Service access denied");
                return;
            }

            String email = jwtProvider.getEmailFromJwtToken(token);
            UserDetails userDetails = customUserDetailsService.loadUserByUsername(email);

            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());

            SecurityContextHolder.getContext().setAuthentication(authentication);
            log.debug("Authenticated user: {}", email);

        } catch (Exception e) {
            log.error("JWT validation failed: {}", e.getMessage());
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired token");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private boolean authenticateNotificationService(String token, HttpServletResponse response) throws IOException {
        try {
            var claims = jwtProvider.validateServiceToken(token);
            if (!"SERVICE".equals(claims.get("role", String.class))
                    || !"SERVICE".equals(claims.get("type", String.class))
                    || !"notification-service".equals(claims.getSubject())) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Service access denied");
                return false;
            }
            var authentication = new UsernamePasswordAuthenticationToken("notification-service", null,
                    List.of(new SimpleGrantedAuthority("SERVICE")));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            return true;
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException ex) {
            // No token contents, parser messages, email or provider exception in response/logs.
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid service token");
            return false;
        }
    }
}
