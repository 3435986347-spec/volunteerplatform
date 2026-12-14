package com.hengde.api.filter;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.UUID;

@Slf4j
@Component
@Order(1)
public class TraceFilter implements Filter {

    private static final String TRACE_ID = "traceId";
    private static final String TRACE_HEADER = "X-Trace-Id";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        MDC.put(TRACE_ID, traceId);
        if (response instanceof HttpServletResponse httpResp) {
            httpResp.setHeader(TRACE_HEADER, traceId);
        }
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            // 只记路由模板，不记实际 URL、令牌、查询参数或请求体。
            if (log.isDebugEnabled() && request instanceof HttpServletRequest req
                    && response instanceof HttpServletResponse resp) {
                Object route = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                if (route != null) {
                    log.debug("API_TIME {} {} status={} us={}", req.getMethod(), route,
                            resp.getStatus(), (System.nanoTime() - start) / 1000);
                }
            }
            MDC.clear();
        }
    }
}
