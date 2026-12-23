package com.portfolio.ratelimiter.spring;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.ClassUtils;

/**
 * Whether an ERROR dispatch goes to the framework's error handler: Spring MVC's {@code DispatcherServlet}, whose
 * handler for the dispatch is an {@code ErrorController} (Spring Boot's {@code BasicErrorController} or the
 * application's own). Only such a dispatch is shown without a check on a protected path; any other error page
 * there is checked like a forward, because it may be business functionality.
 *
 * <p>The decision is made from the handler that will actually serve the dispatch, not from a configured path, so
 * that the error path ({@code spring.web.error.path}, formerly {@code server.error.path}) pointing at a business
 * endpoint exempts nothing.
 */
@FunctionalInterface
interface ErrorHandlerCheck {

    String ERROR_CONTROLLER = "org.springframework.boot.webmvc.error.ErrorController";
    String DISPATCHER_SERVLET = "org.springframework.web.servlet.DispatcherServlet";

    /** Nothing is the framework's error handler: every error page on a protected path is checked. */
    ErrorHandlerCheck NONE = request -> false;

    boolean isFrameworkErrorHandler(HttpServletRequest request);

    /** Spring MVC's error controller if the application has Spring MVC and Spring Boot's error support; else none. */
    static ErrorHandlerCheck detect() {
        ClassLoader loader = ErrorHandlerCheck.class.getClassLoader();
        if (!ClassUtils.isPresent(DISPATCHER_SERVLET, loader) || !ClassUtils.isPresent(ERROR_CONTROLLER, loader)) {
            return NONE;
        }
        return new MvcErrorHandlerCheck(ClassUtils.resolveClassName(ERROR_CONTROLLER, loader));
    }
}
