package com.jar.flowcapture.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jar.flowcapture.settings.OutputPathService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.util.Map;

/**
 * Nothing but the Setup page works until the FE automation repo is set.
 *
 * Checked per request rather than by refusing to start: the repo's folder is chosen on the
 * Setup page, so a studio that would not start could never be given one.
 */
@Configuration
public class RepoGate implements WebMvcConfigurer, HandlerInterceptor {

    private final OutputPathService outputPath;
    private final ObjectMapper json = new ObjectMapper();

    public RepoGate(OutputPathService outputPath) {
        this.outputPath = outputPath;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this)
                .addPathPatterns("/", "/plans", "/api/**")
                .excludePathPatterns("/api/setup", "/api/setup/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        String problem = outputPath.repoProblem();
        if (problem == null) return true;
        if (request.getRequestURI().startsWith("/api/")) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(json.writeValueAsString(Map.of("error", problem)));
        } else {
            response.sendRedirect("/setup");
        }
        return false;
    }
}
