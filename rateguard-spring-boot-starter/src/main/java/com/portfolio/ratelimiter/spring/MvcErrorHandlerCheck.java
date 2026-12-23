package com.portfolio.ratelimiter.spring;

import jakarta.servlet.http.HttpServletMapping;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ClassUtils;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.support.WebApplicationContextUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

/**
 * Asks Spring MVC which handler will serve an ERROR dispatch, the way its {@code DispatcherServlet} will: the
 * dispatch must go to a {@code DispatcherServlet} of the application context, and the first of its handler mappings
 * that has a handler must choose an error controller. Anything else, or anything that can't be found out, is not
 * the framework's error handler, so the error page is checked.
 *
 * <p>Only loaded if Spring MVC is present (see {@link ErrorHandlerCheck#detect()}). The lookup sees the request
 * through a wrapper that keeps the attributes the handler mappings set to itself, so the real dispatch is unaffected.
 */
final class MvcErrorHandlerCheck implements ErrorHandlerCheck {

    private static final Logger log = LoggerFactory.getLogger(MvcErrorHandlerCheck.class);

    private final Class<?> errorController;

    MvcErrorHandlerCheck(Class<?> errorController) {
        this.errorController = errorController;
    }

    @Override
    public boolean isFrameworkErrorHandler(HttpServletRequest request) {
        try {
            DispatcherServlet servlet = targetServlet(request);
            List<HandlerMapping> mappings = servlet == null ? null : servlet.getHandlerMappings();
            if (mappings == null) {
                return false;
            }
            HttpServletRequest lookup = new OwnAttributes(request);
            ServletRequestPathUtils.parseAndCache(lookup);
            for (HandlerMapping mapping : mappings) {
                HandlerExecutionChain chain = mapping.getHandler(lookup);
                if (chain != null) {
                    Object handler = chain.getHandler();
                    Class<?> type = handler instanceof HandlerMethod method ? method.getBeanType()
                            : ClassUtils.getUserClass(handler);
                    return errorController.isAssignableFrom(type);
                }
            }
            return false;
        } catch (Exception | LinkageError e) {
            log.debug("Could not tell whether an error page is the framework's error handler; checking it", e);
            return false;
        }
    }

    /** The DispatcherServlet the dispatch goes to: the bean registered under the servlet's name, as Spring Boot does. */
    private static DispatcherServlet targetServlet(HttpServletRequest request) {
        HttpServletMapping mapping = request.getHttpServletMapping();
        if (mapping == null || mapping.getServletName() == null) {
            return null;
        }
        WebApplicationContext context = WebApplicationContextUtils.findWebApplicationContext(request.getServletContext());
        String name = mapping.getServletName();
        if (context == null || !context.containsBean(name) || !context.isTypeMatch(name, DispatcherServlet.class)) {
            return null;
        }
        return context.getBean(name, DispatcherServlet.class);
    }

    /** The request with attributes of its own: what the handler mappings set or remove stays here. */
    private static final class OwnAttributes extends HttpServletRequestWrapper {

        private static final Object REMOVED = new Object();
        private final Map<String, Object> changed = new HashMap<>();

        OwnAttributes(HttpServletRequest request) {
            super(request);
        }

        @Override
        public Object getAttribute(String name) {
            if (changed.containsKey(name)) {
                Object value = changed.get(name);
                return value == REMOVED ? null : value;
            }
            return super.getAttribute(name);
        }

        @Override
        public void setAttribute(String name, Object value) {
            changed.put(name, value == null ? REMOVED : value);
        }

        @Override
        public void removeAttribute(String name) {
            changed.put(name, REMOVED);
        }

        @Override
        public Enumeration<String> getAttributeNames() {
            Set<String> names = new LinkedHashSet<>(Collections.list(super.getAttributeNames()));
            changed.forEach((name, value) -> {
                if (value == REMOVED) {
                    names.remove(name);
                } else {
                    names.add(name);
                }
            });
            return Collections.enumeration(names);
        }
    }
}
