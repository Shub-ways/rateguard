package com.portfolio.ratelimiter.playground;

import java.util.List;

/**
 * What happened to one request. {@code status}, {@code headers} and {@code body} are only ever
 * copied from a response that arrived; when none did, they are null/empty and {@code outcome}
 * says why. Nothing here is inferred or filled in.
 *
 * @param startedMs  send time, relative to the start of the run
 * @param finishedMs completion time, relative to the start of the run
 */
public record CallResult(int seq, Outcome outcome, Integer status, List<Header> headers, String body,
                         double startedMs, double finishedMs) {

    public enum Outcome {
        /** A complete HTTP response arrived, whatever its status. */
        RESPONSE,
        /** No complete response in time. The backend may still have counted the request. */
        TIMEOUT,
        /** The connection could not be opened, so the request was never delivered. */
        CONNECTION_FAILED,
        /** The connection broke after opening. The backend may have counted the request. */
        CONNECTION_LOST,
        /** Status and headers arrived, but the body exceeded the size limit and was discarded. */
        RESPONSE_TOO_LARGE,
        /** The run's time limit passed before this request was sent. */
        NOT_SENT
    }

    public record Header(String name, String value) {
    }

    String header(String name) {
        return headers.stream().filter(h -> h.name().equalsIgnoreCase(name)).map(Header::value)
                .findFirst().orElse(null);
    }

    /** The header as a non-negative integer, or null if absent or not one. */
    Long numericHeader(String name) {
        String value = header(name);
        return value != null && value.matches("\\d{1,18}") ? Long.valueOf(value) : null;
    }
}
