package com.sqlmanager.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sqlmanager.common.result.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

/** Fail business HTTP closed independently of route names, including clone/reset/start variants. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public final class RuntimeExecutionGateFilter extends OncePerRequestFilter {
    private final RuntimeExecutionGate gate;
    private final ObjectMapper json;
    private final String healthPath;

    public RuntimeExecutionGateFilter(RuntimeExecutionGate gate, ObjectMapper json,
                                      @Value("${spring.mvc.servlet.path:/api}") String servletPath) {
        this.gate = gate;
        this.json = json;
        String prefix = servletPath == null || "/".equals(servletPath) ? "" : servletPath;
        this.healthPath = prefix.replaceAll("/+$", "") + "/health";
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        // Liveness must survive loss of ownership. Readiness performs its own gate + database check.
        if (healthPath.equals(path) || (healthPath + "/ready").equals(path) || gate.isReady()) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), Result.fail(503, "运行门禁未就绪，已拒绝新请求"));
    }
}
