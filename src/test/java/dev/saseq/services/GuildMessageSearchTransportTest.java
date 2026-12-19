package dev.saseq.services;

import net.dv8tion.jda.api.requests.RestConfig;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.dv8tion.jda.internal.JDAImpl;
import net.dv8tion.jda.internal.utils.config.AuthorizationConfig;
import net.dv8tion.jda.internal.utils.config.MetaConfig;
import net.dv8tion.jda.internal.utils.config.SessionConfig;
import net.dv8tion.jda.internal.utils.config.ThreadingConfig;
import net.dv8tion.jda.internal.utils.config.flags.ConfigFlag;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.UnknownHostException;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class GuildMessageSearchTransportTest {
    private static final String GUILD = "111111111111111111";
    private static final String CHANNEL = "222222222222222222";
    private static final String SECOND_CHANNEL = "333333333333333333";
    private static final String EMPTY_PAGE = "{\"total_results\":0,\"messages\":[]}";

    /**
     * Exercises JDA's actual Requester and RestAction response handling.
     * This fixture never logs in. Its application interceptor returns a synthetic
     * response without chain.proceed(); a .invalid base URL and rejecting DNS
     * provide independent protection against an accidental network attempt.
     */
    private record Reply(int status, String body, String retryAfter) {}

    private static final class OfflineJda implements AutoCloseable {
        final List<Request> requests = new CopyOnWriteArrayList<>();
        final List<Long> dispatchedAt = new CopyOnWriteArrayList<>();
        final AtomicInteger dnsAttempts = new AtomicInteger();
        final OkHttpClient httpClient;
        final ThreadingConfig threads = new ThreadingConfig();
        final JDAImpl jda;

        OfflineJda(int status, String body, String retryAfter) {
            this(List.of(new Reply(status, body, retryAfter)));
        }

        OfflineJda(List<Reply> replies) {
            httpClient = new OkHttpClient.Builder()
                    .retryOnConnectionFailure(false)
                    .dns(host -> {
                        dnsAttempts.incrementAndGet();
                        throw new UnknownHostException("Network is disabled in this test");
                    })
                    .addInterceptor(chain -> {
                        Request request = chain.request();
                        requests.add(request);
                        dispatchedAt.add(System.nanoTime());
                        if (requests.size() > replies.size()) {
                            throw new IOException("Unexpected repeated offline request");
                        }
                        Reply reply = replies.get(requests.size() - 1);
                        var response = new okhttp3.Response.Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(reply.status())
                                .message("Synthetic offline response")
                                .header("Content-Type", "application/json")
                                .body(ResponseBody.create(reply.body(), MediaType.get("application/json")));
                        if (reply.retryAfter() != null) {
                            response.header("Retry-After", reply.retryAfter());
                            response.header("X-RateLimit-Bucket", "offline-search");
                            response.header("X-RateLimit-Scope", "user");
                            response.header("X-RateLimit-Remaining", "0");
                            response.header("X-RateLimit-Reset-After", reply.retryAfter());
                        }
                        return response.build();
                    })
                    .build();
            threads.init(() -> "Offline guild search transport test");
            SessionConfig session = new SessionConfig(
                    null, httpClient, null, null,
                    EnumSet.noneOf(ConfigFlag.class), 900, 250);
            MetaConfig meta = new MetaConfig(
                    2048, null, EnumSet.noneOf(CacheFlag.class), EnumSet.noneOf(ConfigFlag.class));
            jda = new JDAImpl(
                    new AuthorizationConfig("offline-test-token"),
                    session, threads, meta,
                    new RestConfig().setBaseUrl("https://offline-discord.invalid/api/v10/"),
                    null);
            // Initialize only HTTP infrastructure. Never invoke login()/verifyToken().
            jda.initRequester();
        }

        GuildMessageSearchService.SearchResponse search(
                GuildMessageSearchService.SearchRequest request) throws Exception {
            return GuildMessageSearchService.jdaTransport(jda).search(request);
        }

        @Override
        public void close() {
            try {
                jda.shutdownNow();
            } finally {
                threads.shutdownNow();
                httpClient.dispatcher().executorService().shutdownNow();
                httpClient.connectionPool().evictAll();
            }
            assertEquals(0, dnsAttempts.get(), "no DNS lookup is allowed");
        }
    }

    private static GuildMessageSearchService.QueryParameter parameter(String name, String value) {
        return new GuildMessageSearchService.QueryParameter(name, value);
    }

    private static GuildMessageSearchService.SearchRequest request() {
        return new GuildMessageSearchService.SearchRequest(
                GUILD, List.of(CHANNEL),
                List.of(parameter("channel_id", CHANNEL), parameter("limit", "25"),
                        parameter("offset", "0")),
                0, 25);
    }

    @Test
    void jdaEncodesTextAndPreservesRepeatedChannelFilters() throws Exception {
        String content = "release + notes / Q&A \u4e2d\u6587";
        var input = new GuildMessageSearchService.SearchRequest(
                GUILD, List.of(CHANNEL, SECOND_CHANNEL),
                List.of(parameter("channel_id", CHANNEL), parameter("channel_id", SECOND_CHANNEL),
                        parameter("content", content), parameter("limit", "10"),
                        parameter("offset", "25")),
                25, 10);

        try (OfflineJda offline = new OfflineJda(200, EMPTY_PAGE, null)) {
            var result = offline.search(input);
            assertEquals(200, result.status());
            assertEquals(0, result.body().getLong("total_results"));
            assertEquals(1, offline.requests.size());
            Request sent = offline.requests.get(0);
            assertEquals("GET", sent.method());
            assertNull(sent.body());
            assertEquals("offline-discord.invalid", sent.url().host());
            assertEquals("/api/v10/guilds/" + GUILD + "/messages/search", sent.url().encodedPath());
            assertEquals(List.of(CHANNEL, SECOND_CHANNEL), sent.url().queryParameterValues("channel_id"));
            assertEquals(content, sent.url().queryParameter("content"));
            assertEquals("10", sent.url().queryParameter("limit"));
            assertEquals("25", sent.url().queryParameter("offset"));
            // Only this hard-coded dummy value exists in the fixture.
            assertEquals("Bot offline-test-token", sent.header("Authorization"));
        }
    }

    @Test
    void indexingResponseRemains202AndDoesNotTriggerAnotherRequest() throws Exception {
        try (OfflineJda offline = new OfflineJda(
                202, "{\"code\":110000,\"message\":\"Indexing\",\"retry_after\":0.75}", null)) {
            var result = offline.search(request());
            assertEquals(202, result.status());
            assertEquals(110000, result.body().getLong("code"));
            assertEquals(0.75, result.body().getDouble("retry_after"));
            assertEquals(1, offline.requests.size());
        }
    }

    @Test
    void jdaRetriesRateLimitsWithTheSameScopedGetAfterTheDelay() throws Exception {
        try (OfflineJda offline = new OfflineJda(List.of(
                new Reply(429, "{\"message\":\"Rate limited\",\"retry_after\":1,\"global\":false}", "1"),
                new Reply(200, EMPTY_PAGE, null)))) {
            var result = offline.search(request());
            assertEquals(200, result.status());
            assertEquals(2, offline.requests.size());
            Request first = offline.requests.get(0);
            Request second = offline.requests.get(1);
            assertEquals("GET", second.method());
            assertEquals(first.url(), second.url());
            assertEquals(List.of(CHANNEL), second.url().queryParameterValues("channel_id"));
            assertEquals("Bot offline-test-token", second.header("Authorization"));
            long elapsedMillis = (offline.dispatchedAt.get(1) - offline.dispatchedAt.get(0)) / 1_000_000;
            assertTrue(elapsedMillis >= 750, "JDA should honor the synthetic one-second retry delay");
        }
    }

    @Test
    void timedOutSearchDoesNotSendItsQueuedRetryLater() throws Exception {
        try (OfflineJda offline = new OfflineJda(List.of(
                new Reply(200, EMPTY_PAGE, null),
                new Reply(429, "{\"message\":\"Rate limited\",\"retry_after\":1,\"global\":false}", "1"),
                new Reply(200, EMPTY_PAGE, null)))) {
            // Warm up the real requester and callback executor before the short deadline.
            assertEquals(200, offline.search(request()).status());
            assertEquals(1, offline.requests.size());

            var result = GuildMessageSearchService.jdaTransport(offline.jda, 200).search(request());
            assertEquals(0, result.status(), "the search should return a controlled timeout");
            assertEquals(2, offline.requests.size(), "the timed-out search reached its first 429");

            // Keep JDA alive past the retry window; shutdown must not hide a late dispatch.
            Thread.sleep(1_200);
            assertEquals(2, offline.requests.size(), "a timed-out queued retry must never be dispatched");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404})
    void jdaHttpFailuresRemainControlledStatusResults(int status) throws Exception {
        try (OfflineJda offline = new OfflineJda(
                status, "{\"code\":50013,\"message\":\"Synthetic denied response\"}", null)) {
            var result = offline.search(request());
            assertEquals(status, result.status());
            assertEquals(1, offline.requests.size());
        }
    }
}
