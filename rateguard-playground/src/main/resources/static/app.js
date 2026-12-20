"use strict";
// Displays what the playground server reports and nothing else: no response is ever made up here.
// All text goes through textContent, so response bodies and headers can't inject markup.

const $ = id => document.getElementById(id);

const FAILURE_TEXT = {
    TIMEOUT: "Timed out",
    CONNECTION_FAILED: "Could not connect",
    CONNECTION_LOST: "Connection lost",
    RESPONSE_TOO_LARGE: "Body too large",
    NOT_SENT: "Not sent",
};
const FAILURE_DETAIL = {
    TIMEOUT: "No complete response arrived in time. RateGuard may still have counted this request.",
    CONNECTION_FAILED: "No connection to RateGuard could be opened, so this request was not delivered.",
    CONNECTION_LOST: "The connection broke before a complete response arrived. RateGuard may still have counted this request.",
    RESPONSE_TOO_LARGE: "The body was larger than the playground reads, so it was discarded.",
    NOT_SENT: "The time limit for the whole run passed before this request was sent.",
};

let config = null;
let busy = false;
let lastRun = null;
let countdown = null;

function element(tag, text, className) {
    const e = document.createElement(tag);
    if (text !== undefined) e.textContent = text;
    if (className) e.className = className;
    return e;
}

function setStatus(text, isError = false) {
    $("status").textContent = text;
    $("status").classList.toggle("error", isError);
}

function setBusy(value) {
    busy = value;
    for (const id of ["burst", "single", "reset", "client", "count", "concurrency"]) $(id).disabled = value || !config;
    if (value) hideRetry();
}

function hideRetry() {
    clearInterval(countdown);
    $("retry").hidden = true;
}

/** Retrying is always the user's choice; the button only unlocks once the announced wait is over. */
function offerRetry(seconds) {
    hideRetry();
    const button = $("retry");
    const readyAt = Date.now() + seconds * 1000;
    const update = () => {
        const left = Math.ceil((readyAt - Date.now()) / 1000);
        button.disabled = left > 0;
        button.textContent = left > 0 ? `Retry in ${left} s` : "Retry";
        if (left <= 0) clearInterval(countdown);
    };
    button.hidden = false;
    countdown = setInterval(update, 250);
    update();
}

/** Calls the playground's own API. Throws an Error with a displayable message and optional retryAfter. */
async function api(path, body, timeoutMs) {
    const options = {signal: AbortSignal.timeout(timeoutMs), headers: {}};
    if (body !== undefined) {
        options.method = "POST";
        options.headers["X-Playground-Request"] = "1";
        options.headers["Content-Type"] = "application/json";
        options.body = JSON.stringify(body);
    }
    let response, data;
    try {
        response = await fetch(path, options);
        data = await response.json();
    } catch (e) {
        throw new Error(e.name === "TimeoutError"
            ? "The playground server did not answer in time."
            : "The playground server can't be reached. Is it still running?");
    }
    if (!response.ok) {
        const error = new Error(`Playground: ${data.message || "request refused"}`);
        error.retryAfter = data.retryAfterSeconds;
        throw error;
    }
    return data;
}

async function loadConfig() {
    setStatus("Loading…");
    try {
        config = await api("/playground/api/config", undefined, 5000);
    } catch (e) {
        setStatus(`${e.message} Reload the page to try again.`, true);
        return;
    }
    for (const c of config.clients) {
        const option = element("option");
        option.value = c.name;
        $("client").append(option);
        showIdentity(c);
    }
    $("count").max = config.maxRequests;
    $("concurrency").max = config.maxConcurrency;
    $("target").textContent = `${config.method} ${config.path}  (up to ${config.maxRequests} requests, `
        + `${config.maxConcurrency} in parallel, ${config.requestTimeoutMs / 1000} s timeout each)`;
    setStatus("Ready.");
    setBusy(false);
}

function showIdentity(client) {
    const option = [...$("client").options].find(o => o.value === client.name);
    option.textContent = `${client.name} (identity ${client.identity})`;
}

async function run(request) {
    if (busy) return;
    lastRun = request;
    $("report").hidden = true; // never show old results next to a new run's state
    setBusy(true);
    const started = performance.now();
    const tick = () => setStatus(`Waiting for ${request.count} real response${request.count === 1 ? "" : "s"}… `
        + `${((performance.now() - started) / 1000).toFixed(1)} s`);
    tick();
    const timer = setInterval(tick, 100);
    try {
        const report = await api("/playground/api/runs", request, config.runTimeoutMs + 5000);
        clearInterval(timer);
        setBusy(false);
        showReport(report);
    } catch (e) {
        clearInterval(timer);
        setBusy(false);
        setStatus(e.message, true);
        offerRetry(e.retryAfter || 0);
    }
}

async function resetIdentity() {
    if (busy) return;
    const name = $("client").value;
    setBusy(true);
    setStatus("Switching identity…");
    try {
        const client = await api(`/playground/api/clients/${encodeURIComponent(name)}/reset`, {}, 10000);
        showIdentity(client);
        setStatus(`${name} now uses identity ${client.identity}, with its own quota.`);
    } catch (e) {
        setStatus(e.message + (e.retryAfter ? ` Available in ${e.retryAfter} s.` : ""), true);
    } finally {
        setBusy(false);
    }
}

function header(result, name) {
    const found = result.headers.find(h => h.name.toLowerCase() === name);
    return found ? found.value : null;
}

function resultClass(result) {
    if (result.status === null || result.status >= 500 || result.status === 401) return "bad";
    return result.status === 429 ? "limited" : result.status < 300 ? "ok" : "bad";
}

function resultText(result) {
    const failure = FAILURE_TEXT[result.outcome];
    return failure ? (result.status === null ? failure : `${result.status}, ${failure.toLowerCase()}`)
        : String(result.status);
}

function showReport(report) {
    $("report").hidden = false;
    $("report-title").textContent = `${report.client}, identity ${report.identity}: `
        + `${report.requested} request${report.requested === 1 ? "" : "s"}, ${report.concurrency} in parallel`;

    const summary = $("summary");
    summary.replaceChildren();
    for (const [status, n] of Object.entries(report.statusCounts)) {
        summary.append(element("li", `HTTP ${status}: ${n}`,
            resultClass({status: Number(status)})));
    }
    for (const [outcome, n] of Object.entries(report.failures)) {
        summary.append(element("li", `${FAILURE_TEXT[outcome]}: ${n}`, "bad"));
    }
    for (const [instance, n] of Object.entries(report.instances)) {
        summary.append(element("li", `${instance}: ${n}`));
    }
    if (report.limit !== null) summary.append(element("li", `Limit: ${report.limit}`));

    showNotes(report);

    const rows = $("rows");
    rows.replaceChildren();
    for (const result of report.results) {
        const row = element("tr");
        const first = element("td");
        const open = element("button", String(result.seq)); // keyboard access to the details
        open.setAttribute("aria-label", `Show request ${result.seq}`);
        first.append(open);
        const time = result.outcome === "NOT_SENT" ? "–" : `${(result.finishedMs - result.startedMs).toFixed(1)} ms`;
        row.append(first,
            element("td", resultText(result), resultClass(result)),
            element("td", header(result, "x-rateguard-instance") ?? "–"),
            element("td", header(result, "x-ratelimit-remaining") ?? "–"),
            element("td", header(result, "retry-after") ?? "–"),
            element("td", time));
        row.addEventListener("click", () => showDetail(result, row));
        rows.append(row);
    }
    showDetail(report.results[0], rows.firstChild);
    finish(report);
}

function showNotes(report) {
    const notes = [];
    const statuses = report.statusCounts;
    if (report.quotaRenewedDuringRun) {
        notes.push("The quota was renewed during this run (window boundary or refill), so more successes than the limit can be correct.");
    }
    if (report.maybeConsumed > 0) {
        notes.push(`${report.maybeConsumed} request(s) got no response but may have used quota.`);
    }
    if (statuses["401"]) {
        notes.push("401: RateGuard does not accept the playground's keys. Start both with the same PLAYGROUND_API_KEYS.");
    }
    if (report.results.some(r => r.status === 503 && (r.body || "").includes("rate_limiter_unavailable"))) {
        notes.push("503 rate_limiter_unavailable: RateGuard can't reach Redis and fails closed. This is an outage, not a rate limit.");
    }
    if (report.results.some(r => r.status === 200 && header(r, "x-ratelimit-remaining") === null)) {
        notes.push("200 without X-RateLimit headers: no rate-limit decision was made (for example, Redis is down and RateGuard fails open).");
    }
    $("notes").replaceChildren(...notes.map(n => element("li", n)));
}

function finish(report) {
    const last = report.results.reduce((a, b) => (b.finishedMs >= a.finishedMs ? b : a));
    const ok = last.outcome === "RESPONSE" && last.status === 200;
    const text = `Done in ${(report.durationMs / 1000).toFixed(2)} s.`;
    if (ok) {
        setStatus(text);
        return;
    }
    const wait = header(last, "retry-after");
    const seconds = wait !== null && /^\d{1,6}$/.test(wait) ? Number(wait) : 0;
    setStatus(text + (seconds ? ` The last response asked to wait ${seconds} s.` : ""));
    offerRetry(seconds);
}

function showDetail(result, row) {
    for (const r of $("rows").children) r.classList.toggle("selected", r === row);
    $("detail-title").textContent = `Request ${result.seq}`;
    $("detail-request").textContent =
        `${config.method} ${config.path}\nX-API-Key: (kept on the server)`;
    const lines = [];
    if (result.status !== null) {
        lines.push(`HTTP ${result.status}`, ...result.headers.map(h => `${h.name}: ${h.value}`));
    }
    if (result.outcome !== "RESPONSE") lines.push(lines.length ? "" : "No response.", FAILURE_DETAIL[result.outcome]);
    if (result.body !== null) lines.push("", result.body);
    $("detail-response").textContent = lines.join("\n");
}

function requested(count) {
    return {client: $("client").value, count, concurrency: Math.min(count, Number($("concurrency").value))};
}

$("form").addEventListener("submit", e => {
    e.preventDefault();
    run(requested(Number($("count").value)));
});
$("single").addEventListener("click", () => run({client: $("client").value, count: 1, concurrency: 1}));
$("reset").addEventListener("click", resetIdentity);
$("retry").addEventListener("click", () => run(lastRun));

setBusy(false);
loadConfig();
