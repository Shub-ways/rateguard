package com.portfolio.ratelimiter.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterUnavailableException;
import com.portfolio.ratelimiter.core.SlidingWindowLogRateLimiter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Redis sliding-window log against a real Redis 7.4 (Testcontainers). Boundary tests drive the
 * script with a manual clock, so they are exact to the millisecond. Skipped, not failed, when
 * Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisSlidingWindowLogRateLimiterTest {

    private static final long T0 = 1_700_000_000_000L; // also a multiple of 1,000 ms: a fixed-window boundary

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2-alpine")).withExposedPorts(6379);

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;

    private final MutableClock clock = new MutableClock(T0);

    @BeforeAll
    static void connect() {
        factory = RedisRateLimiterTest.connectionFactory(
                REDIS.getHost(), REDIS.getMappedPort(6379), Duration.ofSeconds(5));
        redis = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void flush() {
        redis.execute((RedisCallback<Void>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
    }

    private RedisSlidingWindowLogRateLimiter limiter(int limit, long windowMs) {
        return new RedisSlidingWindowLogRateLimiter(redis, new RateLimitPolicy(limit, Duration.ofMillis(windowMs)),
                "t", RedisTime.application(clock));
    }

    private static RedisSlidingWindowLogRateLimiter serverClockLimiter(int limit, long windowMs) {
        return new RedisSlidingWindowLogRateLimiter(redis, new RateLimitPolicy(limit, Duration.ofMillis(windowMs)),
                "t", RedisTime.server());
    }

    private static RateLimitResult rejectedFor(int limit, long retryMs) {
        return RateLimitResult.reject(limit, Duration.ofMillis(retryMs));
    }

    private static long size(String key) {
        return redis.opsForZSet().zCard(key);
    }

    // ---- exact semantics ----

    @Test
    void makesExactlyTheSameDecisionsAsInMemory() {
        RateLimitPolicy policy = new RateLimitPolicy(5, Duration.ofMillis(1_000));
        RateLimiter reference = new SlidingWindowLogRateLimiter(policy, clock);
        RateLimiter underTest = limiter(5, 1_000);
        Random random = new Random(21);
        int rejections = 0;
        for (int i = 0; i < 3_000; i++) {
            // A third of the requests share the previous request's millisecond.
            clock.advance(random.nextInt(3) == 0 ? 0 : random.nextInt(100));
            String client = "client-" + random.nextInt(3);
            RateLimitResult expected = reference.tryAcquire(client);
            assertEquals(expected, underTest.tryAcquire(client), "request " + i + " for " + client);
            rejections += expected.allowed() ? 0 : 1;
        }
        assertTrue(rejections > 100, "scenario must exercise rejections, got " + rejections);
    }

    /** Independent of the in-memory implementation: checks the definition itself. */
    @Test
    void noIntervalOfOneWindowEverHoldsMoreThanLimitAndNoRequestIsRefusedNeedlessly() {
        int limit = 4;
        long window = 250;
        RateLimiter limiter = limiter(limit, window);
        Random random = new Random(7);
        List<Long> accepted = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            clock.advance(random.nextInt(60));
            long now = clock.millis();
            long inWindow = accepted.stream().filter(t -> t > now - window).count();
            RateLimitResult r = limiter.tryAcquire("c");
            assertEquals(inWindow < limit, r.allowed(), "request " + i);
            if (r.allowed()) {
                accepted.add(now);
                assertEquals(limit - inWindow - 1, r.remaining());
            }
        }
    }

    @Test
    void quotaReturnsOneRequestAtATimeExactlyWhenEachLeavesTheWindow() {
        RateLimiter limiter = limiter(2, 1_000);
        assertEquals(RateLimitResult.allow(2, 1), limiter.tryAcquire("c"));
        clock.set(T0 + 400);
        assertEquals(RateLimitResult.allow(2, 0), limiter.tryAcquire("c"));
        assertEquals(rejectedFor(2, 600), limiter.tryAcquire("c"));
        clock.set(T0 + 999);
        assertEquals(rejectedFor(2, 1), limiter.tryAcquire("c"), "1 ms before the first request leaves");
        clock.set(T0 + 1_000);
        assertEquals(RateLimitResult.allow(2, 0), limiter.tryAcquire("c"), "the first request has just left");
        assertEquals(rejectedFor(2, 400), limiter.tryAcquire("c"), "the second is still inside");
        clock.set(T0 + 1_400);
        assertEquals(RateLimitResult.allow(2, 0), limiter.tryAcquire("c"));
    }

    @Test
    void refusesTheBoundaryBurstThatAFixedWindowAllows() {
        RateLimitPolicy policy = new RateLimitPolicy(3, Duration.ofMillis(1_000));
        RateLimiter sliding = limiter(3, 1_000);
        RateLimiter fixed = new RedisFixedWindowRateLimiter(redis, policy, "t", RedisTime.application(clock));
        int slidingAccepted = 0;
        int fixedAccepted = 0;
        for (long t : new long[] {T0 + 999, T0 + 1_000}) { // both sides of a fixed-window boundary
            clock.set(t);
            for (int i = 0; i < 3; i++) {
                slidingAccepted += sliding.allowRequest("c") ? 1 : 0;
                fixedAccepted += fixed.allowRequest("c") ? 1 : 0;
            }
        }
        assertEquals(6, fixedAccepted, "2 x limit within 2 ms");
        assertEquals(3, slidingAccepted);
    }

    @Test
    void requestsInTheSameMillisecondAreAllCounted() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(5, 1_000);
        for (int i = 4; i >= 0; i--) {
            assertEquals(RateLimitResult.allow(5, i), limiter.tryAcquire("c"));
        }
        assertEquals(rejectedFor(5, 1_000), limiter.tryAcquire("c"));
        assertEquals(Set.of(T0 + ":0", T0 + ":1", T0 + ":2", T0 + ":3", T0 + ":4"),
                redis.opsForZSet().range(limiter.redisKey("c"), 0, -1));
        clock.advance(1_000);
        assertEquals(RateLimitResult.allow(5, 4), limiter.tryAcquire("c"), "all five leave together");
    }

    @Test
    void retryAfterIsNeverEarlyAndNeverLate() {
        RateLimiter limiter = limiter(3, 500);
        Random random = new Random(3);
        int checked = 0;
        for (int i = 0; i < 1_000; i++) {
            clock.advance(random.nextInt(120));
            RateLimitResult r = limiter.tryAcquire("c");
            if (!r.allowed()) {
                clock.advance(r.retryAfter().toMillis() - 1);
                assertEquals(rejectedFor(3, 1), limiter.tryAcquire("c"), "1 ms early must still be rejected");
                clock.advance(1);
                assertTrue(limiter.allowRequest("c"), "exactly on time must succeed");
                checked++;
            }
        }
        assertTrue(checked > 100, "scenario must exercise rejections, got " + checked);
    }

    @Test
    void clockSteppingBackwardsReopensNothingAndRetryAfterStaysTrue() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(2, 1_000);
        assertTrue(limiter.allowRequest("c"));
        clock.set(T0 - 5_000);
        assertEquals(RateLimitResult.allow(2, 0), limiter.tryAcquire("c"), "counted at T0, not 5 s earlier");
        assertEquals(rejectedFor(2, 6_000), limiter.tryAcquire("c"), "5 s to catch up + 1 s window");
        long pttl = redis.getExpire(limiter.redisKey("c"), TimeUnit.MILLISECONDS);
        assertTrue(pttl > 6_000 && pttl <= 7_000, "state must outlive the catch-up, TTL was " + pttl);
        clock.set(T0 + 999);
        assertFalse(limiter.allowRequest("c"));
        clock.set(T0 + 1_000);
        assertTrue(limiter.allowRequest("c"));
    }

    /**
     * Random jumps in both directions against a plain model. A duplicate member would overwrite an
     * entry instead of adding one, so the stored size would fall behind the model's.
     */
    @Test
    void everyAcceptedRequestKeepsItsOwnEntryWhileTheClockJumpsBothWays() {
        int limit = 8;
        long window = 100;
        RedisSlidingWindowLogRateLimiter limiter = limiter(limit, window);
        List<Long> log = new ArrayList<>(); // effective acceptance times, ascending
        Random random = new Random(11);
        int backwards = 0;
        for (int i = 0; i < 3_000; i++) {
            int step = random.nextInt(4) == 0 ? -random.nextInt(60) : random.nextInt(40);
            clock.advance(step);
            long real = clock.millis();
            long now = log.isEmpty() ? real : Math.max(real, log.getLast());
            backwards += now > real ? 1 : 0;
            log.removeIf(t -> t <= now - window);
            RateLimitResult expected;
            if (log.size() >= limit) {
                expected = rejectedFor(limit, log.getFirst() + window - real);
            } else {
                log.add(now);
                expected = RateLimitResult.allow(limit, limit - log.size());
            }
            assertEquals(expected, limiter.tryAcquire("c"), "request " + i);
            assertEquals(log.size(), size(limiter.redisKey("c")), "entries after request " + i);
        }
        assertTrue(backwards > 300, "scenario must exercise a clock behind the log, got " + backwards);
    }

    @Test
    void concurrentRequestsWithDisagreeingClocksStillAcceptExactlyLimit() throws Exception {
        List<RedisSlidingWindowLogRateLimiter> instances = new ArrayList<>(); // clocks up to 7 s apart
        for (int i = 0; i < 8; i++) {
            instances.add(new RedisSlidingWindowLogRateLimiter(redis,
                    new RateLimitPolicy(100, Duration.ofMinutes(1)), "t",
                    RedisTime.application(new MutableClock(T0 - i * 1_000L))));
        }
        AtomicInteger turn = new AtomicInteger();
        assertExactly100Of1000(key -> instances.get(turn.getAndIncrement() % instances.size()).tryAcquire(key));
        assertEquals(100, size(instances.get(0).redisKey("hot-client")), "no entry overwrote another");
    }

    // ---- bounded state ----

    @Test
    void largestSupportedLimitIsExactAndBoundedInMemory() {
        int limit = RedisSlidingWindowLogRateLimiter.MAX_LIMIT;
        RedisSlidingWindowLogRateLimiter limiter = limiter(limit, 60_000);
        String key = limiter.redisKey("c");
        Set<ZSetOperations.TypedTuple<String>> entries = new HashSet<>(); // seeded as the script would write them
        for (int i = 0; i < limit - 1; i++) {
            entries.add(ZSetOperations.TypedTuple.of((T0 + i) + ":0", (double) (T0 + i)));
        }
        redis.opsForZSet().add(key, entries);
        clock.set(T0 + limit - 1);
        assertEquals(RateLimitResult.allow(limit, 0), limiter.tryAcquire("c"));
        assertEquals(rejectedFor(limit, 60_000 - (limit - 1)), limiter.tryAcquire("c"));
        Long bytes = redis.execute(RedisScript.of(
                "return redis.call('MEMORY', 'USAGE', KEYS[1], 'SAMPLES', 0)", Long.class), List.of(key));
        assertTrue(bytes < 2_000_000, "a full key must stay around 1 MB, was " + bytes);
        clock.advance(60_000);
        assertEquals(RateLimitResult.allow(limit, limit - 1), limiter.tryAcquire("c"), "whole log trimmed at once");
        assertEquals(1, size(key));
    }

    @Test
    void stateNeverExceedsLimitAndRejectionsChangeNothing() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(3, 60_000);
        String key = limiter.redisKey("c");
        for (int i = 0; i < 3; i++) {
            limiter.allowRequest("c");
            clock.advance(10);
        }
        redis.expire(key, 30, TimeUnit.SECONDS); // a marker: any later write would raise it to about 61 s
        Set<String> before = redis.opsForZSet().range(key, 0, -1);
        for (int i = 0; i < 200; i++) {
            assertFalse(limiter.allowRequest("c"));
            clock.advance(10);
        }
        assertEquals(before, redis.opsForZSet().range(key, 0, -1));
        assertTrue(redis.getExpire(key, TimeUnit.MILLISECONDS) <= 30_000, "rejections must not extend the TTL");
    }

    @Test
    void expiredEntriesAreRemovedSoALongLivedClientStaysBounded() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(10, 100);
        for (int i = 0; i < 500; i++) {
            assertTrue(limiter.allowRequest("c")); // one per 25 ms: never more than 4 in the window
            assertTrue(size(limiter.redisKey("c")) <= 4);
            clock.advance(25);
        }
    }

    @Test
    void keyExpiresAfterTheWindowAndThenBehavesLikeANewClient() throws Exception {
        RedisSlidingWindowLogRateLimiter limiter = serverClockLimiter(2, 200);
        limiter.allowRequest("c");
        long pttl = redis.getExpire(limiter.redisKey("c"), TimeUnit.MILLISECONDS);
        assertTrue(pttl > 0 && pttl <= 1_200, "window + 1 s, was " + pttl);
        Thread.sleep(1_500);
        assertFalse(Boolean.TRUE.equals(redis.hasKey(limiter.redisKey("c"))), "key must have expired");
        assertEquals(1, limiter.tryAcquire("c").remaining());
    }

    // ---- Redis server clock and concurrency ----

    @Test
    void onServerClockQuotaReturnsAfterRetryAfter() throws Exception {
        RateLimiter limiter = serverClockLimiter(2, 1_000);
        assertTrue(limiter.allowRequest("c"));
        Thread.sleep(400);
        assertTrue(limiter.allowRequest("c"));
        RateLimitResult rejected = limiter.tryAcquire("c");
        long wait = rejected.retryAfter().toMillis();
        assertTrue(!rejected.allowed() && wait > 0 && wait <= 600, "retryAfter " + wait);
        Thread.sleep(wait);
        assertTrue(limiter.allowRequest("c"), "the first request has left the window");
        assertFalse(limiter.allowRequest("c"), "the second has not");
    }

    /** The clock is frozen, so all 1,000 requests also share one timestamp. */
    @Test
    void acceptsExactlyLimitOutOf1000ConcurrentRequestsInOneMillisecond() throws Exception {
        RedisSlidingWindowLogRateLimiter limiter = limiter(100, 60_000);
        assertExactly100Of1000(limiter);
        assertEquals(100, size(limiter.redisKey("hot-client")));
    }

    @Test
    void acceptsExactlyLimitOutOf1000ConcurrentRequestsOnServerClock() throws Exception {
        assertExactly100Of1000(serverClockLimiter(100, 60_000));
    }

    private static void assertExactly100Of1000(RateLimiter limiter) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(64);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RateLimitResult>> futures = new ArrayList<>();
            for (int i = 0; i < 1_000; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return limiter.tryAcquire("hot-client");
                }));
            }
            start.countDown();
            List<Long> remaining = new ArrayList<>();
            for (Future<RateLimitResult> f : futures) {
                RateLimitResult r = f.get(60, TimeUnit.SECONDS); // also fails on any exception
                if (r.allowed()) {
                    remaining.add(r.remaining());
                }
            }
            remaining.sort(null);
            assertEquals(LongStream.range(0, 100).boxed().toList(), remaining, "100 accepted, each a distinct slot");
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- keys, failures, validation ----

    @Test
    void clientsAndPoliciesHaveSeparateNamespacedKeys() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(1, 1_000);
        assertEquals("t:swl:1:1000:{key:abc}", limiter.redisKey("key:abc"));
        assertTrue(limiter.allowRequest("a"));
        assertFalse(limiter.allowRequest("a"));
        assertTrue(limiter.allowRequest("b"));
        assertTrue(limiter(2, 1_000).allowRequest("a"), "a policy change starts fresh state");
    }

    @Test
    void redisErrorIsReportedAsUnavailableNeverAsADecision() {
        RedisSlidingWindowLogRateLimiter limiter = limiter(1, 1_000);
        redis.opsForValue().set(limiter.redisKey("c"), "not a sorted set");
        assertThrows(RateLimiterUnavailableException.class, () -> limiter.tryAcquire("c"));
    }

    @Test
    void limitIsCappedForThisAlgorithmOnly() {
        int tooLarge = RedisSlidingWindowLogRateLimiter.MAX_LIMIT + 1;
        limiter(tooLarge - 1, 1_000); // the maximum itself is accepted
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> limiter(tooLarge, 1_000));
        assertTrue(e.getMessage().contains("at most 10000, was 10001"), e.getMessage());

        RateLimitPolicy policy = new RateLimitPolicy(tooLarge, Duration.ofSeconds(1));
        assertEquals(tooLarge, new SlidingWindowLogRateLimiter(policy, clock).tryAcquire("c").limit());
        assertEquals(tooLarge, new RedisFixedWindowRateLimiter(redis, policy, "t", RedisTime.server())
                .tryAcquire("c").limit());
        assertEquals(tooLarge, new RedisTokenBucketRateLimiter(redis, tooLarge, 1, Duration.ofSeconds(1), "t",
                RedisTime.server()).tryAcquire("c").limit());
    }

    @Test
    void rejectsWindowsOutsideExactLuaArithmetic() {
        assertThrows(IllegalArgumentException.class, () -> limiter(1, RedisRateLimiter.MAX_SCRIPT_INTEGER));
    }
}
