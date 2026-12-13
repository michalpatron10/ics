package com.ics.gateway;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.DefaultRedirectStrategy;
import org.springframework.security.web.RedirectStrategy;
import org.springframework.security.web.savedrequest.RequestCache;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

public final class TenantLoginFilter extends OncePerRequestFilter {

    private static final Set<String> RESERVED_PATHS = Set.of("actuator", "oauth2", "login", "logout", "error",
            "favicon.ico");

    private final RequestMatcher tenantRoute = PathPatternRequestMatcher.pathPattern("/{tenant}/**");
    private final ClientRegistrationRepository registrations;
    private final RequestCache requestCache;
    private final RedirectStrategy redirectStrategy = new DefaultRedirectStrategy();

    TenantLoginFilter(ClientRegistrationRepository registrations, RequestCache requestCache) {
        this.registrations = registrations;
        this.requestCache = requestCache;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        RequestMatcher.MatchResult match = tenantRoute.matcher(request);
        if (!match.isMatch()) {
            chain.doFilter(request, response);
            return;
        }

        String tenant = match.getVariables().get("tenant");
        if (RESERVED_PATHS.contains(tenant)) {
            chain.doFilter(request, response);
            return;
        }
        if (!tenant.matches("[A-Za-z0-9][A-Za-z0-9_-]*") || registrations.findByRegistrationId(tenant) == null) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }

        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof OAuth2AuthenticationToken oauth
                && oauth.isAuthenticated() && tenant.equals(oauth.getAuthorizedClientRegistrationId())) {
            chain.doFilter(request, response);
            return;
        }

        requestCache.saveRequest(request, response);
        redirectStrategy.sendRedirect(request, response, "/oauth2/authorization/" + tenant);
    }
}
