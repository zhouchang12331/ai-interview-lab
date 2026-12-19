package cn.interviewlab;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Pattern;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class WorkspaceFilter extends OncePerRequestFilter {
    static final String OWNER = "workspaceOwner";
    private static final String COOKIE = "interview_workspace";
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getServletPath().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        if (!"GET".equals(request.getMethod()) && !"interview-lab".equals(request.getHeader("X-Workspace-Client"))) {
            response.sendError(403);
            return;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (COOKIE.equals(cookie.getName()) && TOKEN.matcher(cookie.getValue()).matches()) {
                    request.setAttribute(OWNER, cookie.getValue());
                    chain.doFilter(request, response);
                    return;
                }
            }
        }
        String owner = UUID.randomUUID().toString();
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, owner)
                .httpOnly(true).sameSite("Strict").secure(request.isSecure()).path("/api")
                .maxAge(Duration.ofDays(90)).build().toString());
        request.setAttribute(OWNER, owner);
        chain.doFilter(request, response);
    }
}
