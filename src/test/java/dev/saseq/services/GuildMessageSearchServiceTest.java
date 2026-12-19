package dev.saseq.services;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ForumChannel;
import net.dv8tion.jda.api.entities.channel.concrete.MediaChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GuildMessageSearchServiceTest {
    private static final String GUILD = "111111111111111111";
    private static final String CHANNEL = "222222222222222222";
    private static final String SECOND_CHANNEL = "333333333333333333";
    private static final String THREAD = "444444444444444444";
    private static final String AUTHOR = "555555555555555555";
    private static final String MESSAGE = "666666666666666666";

    private static final class Fixture {
        final JDA jda = mock(JDA.class);
        final Guild guild = mock(Guild.class);
        final SelfMember self = mock(SelfMember.class);
        final List<GuildMessageSearchService.SearchRequest> requests = new ArrayList<>();
        GuildMessageSearchService.SearchResponse response = ok(0, false, "[]");
        final GuildMessageSearchService service;
        final ThreadChannel channel;

        Fixture(String scope) {
            this(scope, null);
        }

        Fixture(String scope, String parentScope) {
            when(jda.getGuildById(GUILD)).thenReturn(guild);
            when(guild.getId()).thenReturn(GUILD);
            when(jda.getUnavailableGuilds()).thenReturn(Set.of());
            when(guild.getSelfMember()).thenReturn(self);
            channel = addChannel(CHANNEL);
            GuildMessageSearchService.SearchTransport transport = request -> {
                requests.add(request);
                return response;
            };
            service = parentScope == null
                    ? new GuildMessageSearchService(jda, transport, GUILD, scope)
                    : new GuildMessageSearchService(jda, transport, GUILD, scope, parentScope);
        }

        ThreadChannel addChannel(String id) {
            ThreadChannel result = mock(ThreadChannel.class);
            when(result.getId()).thenReturn(id);
            when(result.getGuild()).thenReturn(guild);
            when(result.getName()).thenReturn("sample-thread");
            when(result.getType()).thenReturn(ChannelType.GUILD_PUBLIC_THREAD);
            when(guild.getThreadChannelById(id)).thenReturn(result);
            allow(result);
            return result;
        }

        TextChannel addParent(String id) {
            TextChannel parent = mock(TextChannel.class);
            when(parent.getId()).thenReturn(id);
            when(parent.getGuild()).thenReturn(guild);
            when(parent.getName()).thenReturn("sample-parent");
            when(parent.getType()).thenReturn(ChannelType.TEXT);
            when(guild.getGuildChannelById(id)).thenReturn(parent);
            allow(parent);
            return parent;
        }

        void allow(GuildChannel channel) {
            when(self.hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                    .thenReturn(true);
        }

        String search() {
            return search(null, "release", null, null, null, null, null, null, null, null);
        }

        String search(String guildId, String content, String authorId, String mentions,
                      String channelId, String has, String minId, String maxId,
                      String offset, String limit) {
            return service.searchGuildMessages(guildId, content, authorId, mentions,
                    channelId, has, minId, maxId, offset, limit);
        }
    }

    private static GuildMessageSearchService.SearchResponse ok(long total, boolean indexing, String messages) {
        return new GuildMessageSearchService.SearchResponse(200, DataObject.fromJson(
                "{\"total_results\":" + total
                        + ",\"doing_deep_historical_index\":" + indexing
                        + ",\"messages\":" + messages + "}"), 0);
    }

    private static String message(String channel, String content) {
        return """
                {"id":"%s","channel_id":"%s","content":"%s",
                 "timestamp":"2026-01-01T12:00:00.000000+00:00",
                 "author":{"id":"%s","username":"sample-user","discriminator":"0"},
                 "attachments":[],"embeds":[]}
                """.formatted(MESSAGE, channel, content, AUTHOR);
    }

    private static List<String> query(GuildMessageSearchService.SearchRequest request, String name) {
        return request.parameters().stream().filter(p -> p.name().equals(name))
                .map(GuildMessageSearchService.QueryParameter::value).toList();
    }

    private static void assertNoRequest(Fixture f, org.junit.jupiter.api.function.Executable action) {
        RuntimeException error = assertThrows(RuntimeException.class, action);
        assertTrue(error instanceof IllegalArgumentException || error instanceof IllegalStateException,
                "rejection must be a controlled validation or authorization failure");
        assertTrue(f.requests.isEmpty(), "invalid or unauthorized input must not reach the transport");
    }

    @Test
    void emptyConfiguredScopeDisablesSearchBeforeAnyDiscordRequest() {
        Fixture f = new Fixture("");
        assertNoRequest(f, f::search);
    }

    @Test
    void defaultGuildAndConfiguredChannelArePassedToOneBoundedRequest() {
        Fixture f = new Fixture(CHANNEL);
        String result = f.search();
        assertEquals(1, f.requests.size());
        var request = f.requests.get(0);
        assertEquals(GUILD, request.guildId());
        assertEquals(List.of(CHANNEL), request.channelIds());
        assertEquals(List.of(CHANNEL), query(request, "channel_id"));
        assertEquals(0, request.offset());
        assertEquals(25, request.limit());
        assertEquals(List.of("25"), query(request, "limit"));
        assertFalse(result.startsWith("Error:"));
    }

    @Test
    void noDefaultGuildRequiresAnExplicitGuild() {
        Fixture f = new Fixture(CHANNEL);
        var service = new GuildMessageSearchService(f.jda, request -> {
            f.requests.add(request);
            return f.response;
        }, "", CHANNEL);
        assertNoRequest(f, () -> service.searchGuildMessages(
                null, "release", null, null, null, null, null, null, null, null));
    }

    @Test
    void omittedChannelSearchesOnlyTheExplicitConfiguredSet() {
        Fixture f = new Fixture(CHANNEL + "," + SECOND_CHANNEL);
        f.addChannel(SECOND_CHANNEL);
        f.search();
        assertEquals(List.of(CHANNEL, SECOND_CHANNEL), f.requests.get(0).channelIds());
        assertEquals(List.of(CHANNEL, SECOND_CHANNEL), query(f.requests.get(0), "channel_id"));
        verify(f.guild, never()).getChannels();
    }

    @Test
    void explicitChannelNarrowsTheConfiguredSet() {
        Fixture f = new Fixture(CHANNEL + "," + SECOND_CHANNEL);
        f.addChannel(SECOND_CHANNEL);
        f.search(null, "release", null, null, SECOND_CHANNEL, null, null, null, null, null);
        assertEquals(List.of(SECOND_CHANNEL), f.requests.get(0).channelIds());
        assertEquals(List.of(SECOND_CHANNEL), query(f.requests.get(0), "channel_id"));
    }

    @Test
    void unconfiguredChannelCannotExpandTheSearchScope() {
        Fixture f = new Fixture(CHANNEL);
        assertNoRequest(f, () -> f.search(
                null, "release", null, null, SECOND_CHANNEL, null, null, null, null, null));
    }

    @Test
    void anUnconfiguredThreadCannotInheritAnotherThreadsSearchScope() {
        Fixture f = new Fixture(CHANNEL);
        assertNoRequest(f, () -> f.search(
                null, "release", null, null, THREAD, null, null, null, null, null));
        verify(f.guild, never()).getThreadChannelById(THREAD);
    }

    @Test
    void aParentChannelIsRejectedBeforeItsImplicitChildThreadsCanBeSearched() {
        Fixture f = new Fixture(CHANNEL);
        TextChannel parent = mock(TextChannel.class);
        when(parent.getId()).thenReturn(CHANNEL);
        when(parent.getGuild()).thenReturn(f.guild);
        when(parent.getName()).thenReturn("sample-parent-channel");
        when(f.guild.getGuildChannelById(CHANNEL)).thenReturn(parent);
        when(f.guild.getThreadChannelById(CHANNEL)).thenReturn(null);
        f.allow(parent);
        RuntimeException error = assertThrows(RuntimeException.class, f::search);
        assertTrue(error.getMessage().toLowerCase(Locale.ROOT).contains("thread"));
        assertTrue(f.requests.isEmpty(), "a parent filter must not implicitly read unconfigured threads");
    }

    @Test
    void anExplicitConfiguredThreadCanBeSearched() {
        Fixture f = new Fixture(THREAD);
        ThreadChannel thread = mock(ThreadChannel.class);
        when(thread.getId()).thenReturn(THREAD);
        when(thread.getGuild()).thenReturn(f.guild);
        when(thread.getName()).thenReturn("sample-thread");
        when(thread.getType()).thenReturn(ChannelType.GUILD_PUBLIC_THREAD);
        when(f.guild.getThreadChannelById(THREAD)).thenReturn(thread);
        f.allow(thread);
        f.search();
        assertEquals(List.of(THREAD), f.requests.get(0).channelIds());
    }

    private static ThreadChannel privateThread(Fixture f, boolean joined) {
        ThreadChannel thread = mock(ThreadChannel.class);
        when(thread.getId()).thenReturn(THREAD);
        when(thread.getGuild()).thenReturn(f.guild);
        when(thread.getName()).thenReturn("sample-private-thread");
        when(thread.getType()).thenReturn(ChannelType.GUILD_PRIVATE_THREAD);
        when(thread.isJoined()).thenReturn(joined);
        when(f.guild.getThreadChannelById(THREAD)).thenReturn(thread);
        f.allow(thread);
        return thread;
    }

    @Test
    void anUnjoinedPrivateThreadIsRejectedWithoutJoiningIt() {
        Fixture f = new Fixture(THREAD);
        ThreadChannel thread = privateThread(f, false);
        assertNoRequest(f, f::search);
        verify(thread, never()).join();
    }

    @Test
    void anExplicitJoinedPrivateThreadCanBeSearchedWithoutJoiningAgain() {
        Fixture f = new Fixture(THREAD);
        ThreadChannel thread = privateThread(f, true);
        f.search();
        assertEquals(List.of(THREAD), f.requests.get(0).channelIds());
        verify(thread, never()).join();
    }

    @Test
    void aConfiguredChannelUnavailableInTheSelectedGuildDoesNotTriggerSearch() {
        Fixture f = new Fixture(SECOND_CHANNEL);
        assertNoRequest(f, f::search);
    }

    @Test
    void unavailableGuildDoesNotTriggerSearch() {
        Fixture f = new Fixture(CHANNEL);
        when(f.jda.getUnavailableGuilds()).thenReturn(Set.of(GUILD));
        assertNoRequest(f, f::search);
    }

    @Test
    void insufficientViewOrHistoryPermissionDoesNotBecomeNoMatches() {
        Fixture f = new Fixture(CHANNEL);
        when(f.self.hasPermission(f.channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                .thenReturn(false);
        RuntimeException error = assertThrows(RuntimeException.class, f::search);
        assertTrue(error.getMessage().contains("View Channel"));
        assertTrue(error.getMessage().contains("Read Message History"));
        assertTrue(f.requests.isEmpty());
    }

    @Test
    void oneForbiddenConfiguredChannelRejectsTheWholeRequestedScope() {
        Fixture f = new Fixture(CHANNEL + "," + SECOND_CHANNEL);
        ThreadChannel second = f.addChannel(SECOND_CHANNEL);
        when(f.self.hasPermission(second, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                .thenReturn(false);
        assertNoRequest(f, f::search);
    }

    @Test
    void aChannelResolvedToAnotherGuildCannotBeSearched() {
        Fixture f = new Fixture(CHANNEL);
        Guild otherGuild = mock(Guild.class);
        when(otherGuild.getId()).thenReturn("777777777777777777");
        when(f.channel.getGuild()).thenReturn(otherGuild);
        assertNoRequest(f, f::search);
    }

    @Test
    void authorMentionAttachmentAndDateFiltersArePreserved() {
        Fixture f = new Fixture(CHANNEL);
        f.search(GUILD, null, AUTHOR, AUTHOR, null, "file",
                "100000000000000000", "700000000000000000", "25", "10");
        var request = f.requests.get(0);
        assertEquals(List.of(AUTHOR), query(request, "author_id"));
        assertEquals(List.of(AUTHOR), query(request, "mentions"));
        assertEquals(List.of("file"), query(request, "has"));
        assertEquals(List.of("100000000000000000"), query(request, "min_id"));
        assertEquals(List.of("700000000000000000"), query(request, "max_id"));
        assertEquals(List.of("25"), query(request, "offset"));
        assertEquals(25, request.offset());
        assertEquals(10, request.limit());
    }

    @Test
    void unicodeAndQueryPunctuationRemainOneContentValue() {
        Fixture f = new Fixture(CHANNEL);
        f.search(null, "发布 & release=ready + notes", null, null, null,
                null, null, null, null, null);
        assertEquals(List.of("发布 & release=ready + notes"), query(f.requests.get(0), "content"));
    }

    static Stream<Arguments> invalidInputs() {
        return Stream.of(
                Arguments.of(0, "not-an-id"),
                Arguments.of(0, "18446744073709551616"),
                Arguments.of(1, "x".repeat(1025)),
                Arguments.of(2, "not-an-id"),
                Arguments.of(3, "not-an-id"),
                Arguments.of(4, "not-an-id"),
                Arguments.of(5, "unsupported"),
                Arguments.of(6, "not-an-id"),
                Arguments.of(7, "not-an-id"),
                Arguments.of(8, "-1"),
                Arguments.of(8, "9976"),
                Arguments.of(8, "1.5"),
                Arguments.of(9, "0"),
                Arguments.of(9, "26"),
                Arguments.of(9, "many")
        );
    }

    @ParameterizedTest
    @MethodSource("invalidInputs")
    void invalidInputsAreRejectedBeforeTransport(int index, String value) {
        Fixture f = new Fixture(CHANNEL);
        String[] args = {null, "release", null, null, null, null, null, null, null, null};
        args[index] = value;
        assertNoRequest(f, () -> f.search(args[0], args[1], args[2], args[3], args[4],
                args[5], args[6], args[7], args[8], args[9]));
    }

    @Test
    void invertedSnowflakeRangeIsRejectedBeforeTransport() {
        Fixture f = new Fixture(CHANNEL);
        assertNoRequest(f, () -> f.search(null, "release", null, null, null,
                null, "700000000000000000", "100000000000000000", null, null));
    }

    @Test
    void nativeNestedMessagesDoNotNeedAnUndocumentedHitFlag() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(1, false, "[[" + message(CHANNEL, "release notes") + "]]");
        String result = f.search();
        assertTrue(result.contains("release notes"));
        assertTrue(result.contains(MESSAGE));
        assertTrue(result.contains(AUTHOR));
        assertTrue(result.contains("https://discord.com/channels/" + GUILD + "/" + CHANNEL + "/" + MESSAGE));
        assertTrue(result.toLowerCase(Locale.ROOT).contains("untrusted"));
        assertFalse(result.startsWith("Error:"));
        assertEquals(1, f.requests.size());
    }

    @Test
    void successfulEmptyResultsAreDistinctFromErrorsAndIndexing() {
        Fixture f = new Fixture(CHANNEL);
        String result = f.search();
        assertFalse(result.startsWith("Error:"));
        assertTrue(result.toLowerCase(Locale.ROOT).contains("0"));
        assertFalse(result.toLowerCase(Locale.ROOT).contains("not yet indexed"));
        assertEquals(1, f.requests.size());
    }

    @Test
    void attachmentMetadataIsReturnedWithoutDownloadingTheAttachment() {
        Fixture f = new Fixture(CHANNEL);
        String row = message(CHANNEL, "release notes").replace("\"attachments\":[]",
                "\"attachments\":[{\"id\":\"777777777777777777\",\"filename\":\"sample.txt\","
                        + "\"size\":12,\"content_type\":\"text/plain\","
                        + "\"url\":\"https://cdn.discordapp.com/attachments/sample.txt\"}]");
        f.response = ok(1, false, "[[" + row + "]]");
        String result = f.search();
        assertTrue(result.contains("sample.txt"));
        assertTrue(result.matches("(?s).*\"size_bytes\"\\s*:\\s*12.*"));
        assertEquals(1, f.requests.size(), "the transport only receives the search request");
    }

    @Test
    void shortPageDoesNotClaimThatTheSearchIsExhausted() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(90, false, "[[" + message(CHANNEL, "release notes") + "]]");
        String result = f.search();
        assertTrue(result.contains("90"));
        assertTrue(result.contains("Next offset: 25"), "next offset advances by requested page size");
        assertTrue(result.toLowerCase(Locale.ROOT).matches("(?s).*(partial|short|fewer).*"));
        assertEquals(1, f.requests.size(), "paging is caller-controlled");
    }

    @Test
    void deepHistoricalIndexingIsReportedAsPartialCoverage() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(1, true, "[[" + message(CHANNEL, "release notes") + "]]");
        String result = f.search();
        assertTrue(result.toLowerCase(Locale.ROOT).contains("index"));
        assertTrue(result.toLowerCase(Locale.ROOT).matches("(?s).*(partial|incomplete).*"));
    }

    @Test
    void paginationAtTheLastAllowedOffsetDoesNotAdvertiseAnInvalidNextOffset() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(12000, false, "[[" + message(CHANNEL, "release notes") + "]]");
        String result = f.search(null, "release", null, null, null, null, null, null, "9975", "25");
        assertEquals(9975, f.requests.get(0).offset());
        assertFalse(result.matches("(?s).*Next offset:\\s*10000.*"));
        assertTrue(result.toLowerCase(Locale.ROOT).matches("(?s).*(limit|cap).*"));
    }

    @Test
    void notYetIndexedReturnsRetryGuidanceAndMakesNoAutomaticRetry() {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(202, DataObject.fromJson(
                "{\"code\":110000,\"documents_indexed\":0,\"retry_after\":2}"), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
        assertTrue(result.toLowerCase(Locale.ROOT).contains("index"));
        assertTrue(result.contains("2"));
        assertEquals(1, f.requests.size());
    }

    @Test
    void zeroIndexDelayStillAsksTheCallerToWait() {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(202, DataObject.fromJson(
                "{\"code\":110000,\"documents_indexed\":0,\"retry_after\":0}"), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
        assertTrue(result.toLowerCase(Locale.ROOT).matches("(?s).*(wait|delay|retry).*"));
        assertEquals(1, f.requests.size());
    }

    static Stream<Arguments> failureResponses() {
        return Stream.of(
                Arguments.of(401, "credential|token|authentication|unauthorized"),
                Arguments.of(403, "permission|access|forbidden|intent"),
                Arguments.of(404, "unavailable|not found|access"),
                Arguments.of(500, "unavailable|failed|error|500")
        );
    }

    @ParameterizedTest
    @MethodSource("failureResponses")
    void failuresAreNotReportedAsNoMatches(int status, String hint) {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(status, DataObject.empty(), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
        assertTrue(result.toLowerCase(Locale.ROOT).matches("(?s).*(" + hint + ").*"));
        assertEquals(1, f.requests.size());
    }

    @Test
    void rateLimitingReportsRetryDelayWithoutRetrying() {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(429,
                DataObject.fromJson("{\"retry_after\":3.5,\"global\":true}"), 3.5);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
        assertTrue(result.toLowerCase(Locale.ROOT).contains("rate"));
        assertTrue(result.matches("(?s).*(3\\.5|4).*"));
        assertEquals(1, f.requests.size());
    }

    @Test
    void messagesOutsideTheSelectedChannelAreNotExposed() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(1, false, "[[" + message(SECOND_CHANNEL, "out-of-scope fixture") + "]]");
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
        assertFalse(result.contains("out-of-scope fixture"));
    }

    @Test
    void missingRequiredIndexingStateDoesNotImplyCompleteSearch() {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(200,
                DataObject.fromJson("{\"total_results\":0,\"messages\":[]}"), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
    }

    @Test
    void malformedSuccessCannotBeMistakenForZeroResults() {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(200, DataObject.empty(), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"));
    }

    @Test
    void springCanConstructTheServiceAndDefaultScopeDeniesAccess() {
        JDA jda = mock(JDA.class);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "offline-search-test", Map.of("DISCORD_GUILD_ID", GUILD,
                    "DISCORD_SEARCH_CHANNEL_IDS", "",
                    "DISCORD_SEARCH_CHANNELS_WITH_THREADS", "")));
            context.registerBean(JDA.class, () -> jda);
            context.register(GuildMessageSearchService.class);
            context.refresh();
            GuildMessageSearchService service = context.getBean(GuildMessageSearchService.class);
            assertThrows(IllegalStateException.class, () -> service.searchGuildMessages(
                    null, "release", null, null, null, null, null, null, null, null));
            verifyNoInteractions(jda);
        }
    }

    @Test
    void toolDiscoveryAndJsonInvocationUseTheActualSpringToolEntryPoint() {
        Fixture f = new Fixture(CHANNEL);
        f.response = ok(1, false, "[[" + message(CHANNEL, "release notes") + "]]");
        ToolCallback[] callbacks = MethodToolCallbackProvider.builder()
                .toolObjects(f.service).build().getToolCallbacks();
        ToolCallback callback = Arrays.stream(callbacks)
                .filter(tool -> tool.getToolDefinition().name().equals("search_guild_messages"))
                .findFirst().orElseThrow();
        String schema = callback.getToolDefinition().inputSchema();
        for (String parameter : List.of("guildId", "content", "authorId", "mentions",
                "channelId", "has", "minId", "maxId", "offset", "limit")) {
            assertTrue(schema.contains("\"" + parameter + "\""), parameter);
        }
        String result = callback.call("{\"content\":\"release\",\"channelId\":\"" + CHANNEL
                + "\",\"limit\":\"1\"}");
        assertTrue(result.contains("release notes"));
        assertEquals(1, f.requests.size());
        assertEquals(1, f.requests.get(0).limit());
        assertEquals(List.of(CHANNEL), f.requests.get(0).channelIds());
    }

    private static final String PARENT = "777777777777777777";
    private static final String SECOND_PARENT = "888888888888888888";
    private static final String OUTSIDE = "999999999999999999";

    private static GuildMessageSearchService.SearchResponse withThreads(
            String messages, String threadMetadata) {
        return new GuildMessageSearchService.SearchResponse(200, DataObject.fromJson(
                "{\"total_results\":2,\"doing_deep_historical_index\":false,\"messages\":"
                        + messages + ",\"threads\":" + threadMetadata + "}"), 0);
    }

    private static String threadMetadata(String id, String guild, String parent, int type) {
        return "{\"id\":\"" + id + "\",\"guild_id\":\"" + guild
                + "\",\"parent_id\":\"" + parent + "\",\"type\":" + type + "}";
    }

    private static ThreadChannel cachedChild(Fixture f, String id, TextChannel parent) {
        ThreadChannel child = f.addChannel(id);
        IThreadContainerUnion parentView = mock(IThreadContainerUnion.class);
        when(parentView.getId()).thenAnswer(ignored -> parent.getId());
        when(parentView.getGuild()).thenAnswer(ignored -> parent.getGuild());
        when(parentView.getType()).thenAnswer(ignored -> parent.getType());
        when(child.getParentChannel()).thenReturn(parentView);
        return child;
    }

    private static void assertNoResultBody(String result, String... content) {
        assertTrue(result.startsWith("Error:"), result);
        for (String value : content) {
            assertFalse(result.contains(value), "an invalid page must not expose even its valid messages");
        }
    }

    @Test
    void blankParentScopeKeepsTheLegacyExactThreadDefault() {
        Fixture f = new Fixture(CHANNEL, "   ");
        f.addParent(PARENT);
        assertNoRequest(f, () -> f.search(null, "release", null, null, PARENT,
                null, null, null, null, null));
    }

    @Test
    void bothScopeListsEmptyStillDenyBeforeAnySearchRequest() {
        Fixture f = new Fixture("", "");
        assertNoRequest(f, f::search);
    }

    @Test
    void anExplicitParentOptInUsesOnlyItsRootFilterAndDisclosesChildScope() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        f.response = ok(1, false, "[[" + message(PARENT, "parent release notes") + "]]");
        String result = f.search();
        assertFalse(result.startsWith("Error:"));
        assertEquals(1, f.requests.size());
        assertEquals(List.of(PARENT), f.requests.get(0).channelIds());
        assertEquals(List.of(PARENT), query(f.requests.get(0), "channel_id"));
        assertEquals(Set.of(PARENT), f.requests.get(0).authorizedParentIds());
        assertTrue(result.contains("Parent channels including child threads: [" + PARENT + "]"));
        assertTrue(result.contains("Exact thread IDs: []"));
    }

    @Test
    void mixedExactAndParentScopesProduceRepeatedExplicitRootFilters() {
        Fixture f = new Fixture(CHANNEL, PARENT);
        f.addParent(PARENT);
        f.search();
        var request = f.requests.get(0);
        assertEquals(List.of(CHANNEL, PARENT), request.channelIds());
        assertEquals(List.of(CHANNEL, PARENT), query(request, "channel_id"));
        assertEquals(Set.of(PARENT), request.authorizedParentIds());
    }

    @Test
    void selectingAnExactThreadDoesNotCarryUnselectedParentAuthorization() {
        Fixture f = new Fixture(CHANNEL, PARENT);
        f.addParent(PARENT);
        f.search(null, "release", null, null, CHANNEL, null, null, null, null, null);
        assertEquals(List.of(CHANNEL), f.requests.get(0).channelIds());
        assertTrue(f.requests.get(0).authorizedParentIds().isEmpty());
    }

    @Test
    void selectingOneParentDoesNotSearchOtherConfiguredRoots() {
        Fixture f = new Fixture(CHANNEL, PARENT + "," + SECOND_PARENT);
        f.addParent(PARENT);
        f.addParent(SECOND_PARENT);
        f.search(null, "release", null, null, SECOND_PARENT, null, null, null, null, null);
        assertEquals(List.of(SECOND_PARENT), query(f.requests.get(0), "channel_id"));
        assertEquals(Set.of(SECOND_PARENT), f.requests.get(0).authorizedParentIds());
    }

    @Test
    void anUnlistedParentIsRejectedBeforeSearchEvenIfCachedAndReadable() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        f.addParent(SECOND_PARENT);
        assertNoRequest(f, () -> f.search(null, "release", null, null, SECOND_PARENT,
                null, null, null, null, null));
    }

    @Test
    void overlappingExactAndParentScopeListsAreRejected() {
        Fixture f = new Fixture(PARENT, PARENT);
        f.addParent(PARENT);
        assertNoRequest(f, f::search);
    }

    @Test
    void authorizingOneParentsChildrenDoesNotMakeAnExactListedParentLegal() {
        Fixture f = new Fixture(PARENT, SECOND_PARENT);
        f.addParent(PARENT);
        f.addParent(SECOND_PARENT);
        assertNoRequest(f, () -> f.search(null, "release", null, null, PARENT,
                null, null, null, null, null));
    }

    @Test
    void configuredParentMustBelongToTheRequestedGuild() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        Guild other = mock(Guild.class);
        when(other.getId()).thenReturn(OUTSIDE);
        when(parent.getGuild()).thenReturn(other);
        assertNoRequest(f, f::search);
    }

    @Test
    void configuredParentNeedsViewAndHistoryPermissionBeforeSearch() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        when(f.self.hasPermission(parent, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                .thenReturn(false);
        assertNoRequest(f, f::search);
    }

    @Test
    void responseThreadMetadataCanProveAnUncachedPublicChildsAuthorizedParent() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        f.response = withThreads("[[" + message(THREAD, "child release notes") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        String result = f.search();
        assertTrue(result.contains("child release notes"), result);
        assertTrue(result.contains("Parent channels including child threads: [" + PARENT + "]"));
        assertEquals(List.of(PARENT), query(f.requests.get(0), "channel_id"));
        assertEquals(1, f.requests.size(), "do not enumerate or fetch children to discover scope");
        verify(f.guild, never()).getChannels();
        verify(parent, never()).getThreadChannels();
    }

    @Test
    void aCachedSameGuildChildCanProveParentageWithoutResponseThreadMetadata() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        f.response = ok(1, false, "[[" + message(THREAD, "cached child notes") + "]]");
        String result = f.search();
        assertTrue(result.contains("cached child notes"), result);
        assertEquals(1, f.requests.size());
        verify(child, never()).join();
        verify(parent, never()).getThreadChannels();
    }

    @Test
    void anUnmappedChildRejectsTheWholePageIncludingOtherwiseValidParentMessages() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        String parentMessage = message(PARENT, "valid parent fixture");
        String childMessage = message(THREAD, "unmapped child fixture")
                .replace(MESSAGE, "666666666666666667");
        f.response = ok(2, false, "[[" + parentMessage + "],[" + childMessage + "]]");
        assertNoResultBody(f.search(), "valid parent fixture", "unmapped child fixture");
    }

    static Stream<Arguments> invalidThreadMetadata() {
        return Stream.of(
                Arguments.of(OUTSIDE, PARENT, 11),
                Arguments.of(GUILD, SECOND_PARENT, 11),
                Arguments.of(GUILD, PARENT, 0),
                Arguments.of(GUILD, PARENT, 12)
        );
    }

    @ParameterizedTest
    @MethodSource("invalidThreadMetadata")
    void wrongGuildParentTypeOrUnprovenPrivateMembershipRejectsThePage(
            String guild, String parent, int type) {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        f.response = withThreads("[[" + message(THREAD, "rejected child fixture") + "]]",
                "[" + threadMetadata(THREAD, guild, parent, type) + "]");
        assertNoResultBody(f.search(), "rejected child fixture");
    }

    @Test
    void conflictingResponseMetadataForTheSameChildRejectsTheWholePage() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        f.response = withThreads("[[" + message(THREAD, "conflicted child fixture") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + ","
                        + threadMetadata(THREAD, GUILD, SECOND_PARENT, 11) + "]");
        assertNoResultBody(f.search(), "conflicted child fixture");
    }

    @Test
    void cachedAndResponseParentageMustAgree() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        TextChannel other = f.addParent(SECOND_PARENT);
        cachedChild(f, THREAD, other);
        f.response = withThreads("[[" + message(THREAD, "conflicting cache fixture") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        assertNoResultBody(f.search(), "conflicting cache fixture");
    }

    @Test
    void anUnrelatedCachedChildCannotBorrowAnotherParentsAuthorization() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        TextChannel other = f.addParent(SECOND_PARENT);
        cachedChild(f, THREAD, other);
        f.response = ok(1, false, "[[" + message(THREAD, "unrelated cached fixture") + "]]");
        assertNoResultBody(f.search(), "unrelated cached fixture");
    }

    @Test
    void aCachedChildWithUnavailablePermissionsIsNotExposed() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        when(f.self.hasPermission(child, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                .thenReturn(false);
        f.response = withThreads("[[" + message(THREAD, "permission denied child") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        assertNoResultBody(f.search(), "permission denied child");
        verify(child, never()).join();
    }

    @Test
    void aCachedPrivateChildRequiresExistingMembershipEvenUnderAnApprovedParent() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        when(child.getType()).thenReturn(ChannelType.GUILD_PRIVATE_THREAD);
        when(child.isJoined()).thenReturn(false);
        f.response = withThreads("[[" + message(THREAD, "unjoined child fixture") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 12) + "]");
        assertNoResultBody(f.search(), "unjoined child fixture");
        verify(child, never()).join();
    }

    @Test
    void anAlreadyJoinedReadablePrivateChildCanBeReturnedUnderItsApprovedParent() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        when(child.getType()).thenReturn(ChannelType.GUILD_PRIVATE_THREAD);
        when(child.isJoined()).thenReturn(true);
        f.response = withThreads("[[" + message(THREAD, "joined child fixture") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 12) + "]");
        String result = f.search();
        assertTrue(result.contains("joined child fixture"), result);
        verify(child, never()).join();
    }

    @Test
    void springBindsParentOptInWithoutBypassingPermissionChecksOrUsingTransport() {
        Fixture f = new Fixture("", "");
        TextChannel parent = f.addParent(PARENT);
        when(f.self.hasPermission(parent, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY))
                .thenReturn(false);
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "offline-parent-scope-test", Map.of("DISCORD_GUILD_ID", GUILD,
                    "DISCORD_SEARCH_CHANNEL_IDS", "",
                    "DISCORD_SEARCH_CHANNELS_WITH_THREADS", PARENT)));
            context.registerBean(JDA.class, () -> f.jda);
            context.register(GuildMessageSearchService.class);
            context.refresh();
            GuildMessageSearchService service = context.getBean(GuildMessageSearchService.class);
            RuntimeException error = assertThrows(RuntimeException.class, () ->
                    service.searchGuildMessages(null, "release", null, null,
                            null, null, null, null, null, null));
            assertTrue(error.getMessage().contains("Read Message History"),
                    "configured parent opt-in should reach the permission check, not fail as empty scope");
        }
        assertTrue(f.requests.isEmpty());
        verify(f.jda, never()).getHttpClient();
    }

    @Test
    void parentAndChildSearchWorksThroughTheSpringJsonToolEntryPoint() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        String parentMessage = message(PARENT, "parent callback fixture");
        String childMessage = message(THREAD, "child callback fixture")
                .replace(MESSAGE, "666666666666666667");
        f.response = withThreads("[[" + parentMessage + "],[" + childMessage + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        ToolCallback callback = Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(f.service).build().getToolCallbacks())
                .filter(tool -> tool.getToolDefinition().name().equals("search_guild_messages"))
                .findFirst().orElseThrow();
        String result = callback.call("{\"content\":\"release\",\"channelId\":\"" + PARENT
                + "\",\"limit\":\"2\"}");
        assertTrue(result.contains("parent callback fixture"), result);
        assertTrue(result.contains("child callback fixture"), result);
        assertTrue(result.contains("Parent channels including child threads: [" + PARENT + "]"));
        assertEquals(List.of(PARENT), f.requests.get(0).channelIds());
        assertEquals(2, f.requests.get(0).limit());
        assertEquals(1, f.requests.size());
    }


    @Test
    void missingMetadataGuildIdCanBeAnchoredToTheRequestedGuildAndApprovedParent() {
        Fixture f = new Fixture("", PARENT);
        f.addParent(PARENT);
        String metadata = "{\"id\":\"" + THREAD + "\",\"parent_id\":\"" + PARENT + "\",\"type\":11}";
        f.response = withThreads("[[" + message(THREAD, "route anchored child") + "]]",
                "[" + metadata + "]");
        assertTrue(f.search().contains("route anchored child"));
    }

    @Test
    void cachedAndResponseThreadTypesMustAgree() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        when(child.getType()).thenReturn(ChannelType.GUILD_PRIVATE_THREAD);
        when(child.isJoined()).thenReturn(true);
        f.response = withThreads("[[" + message(THREAD, "type conflict child") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        assertNoResultBody(f.search(), "type conflict child");
    }

    @Test
    void cachedChildGuildMustAgreeWithTheRequestedGuildAndResponseMetadata() {
        Fixture f = new Fixture("", PARENT);
        TextChannel parent = f.addParent(PARENT);
        ThreadChannel child = cachedChild(f, THREAD, parent);
        Guild other = mock(Guild.class);
        when(other.getId()).thenReturn(OUTSIDE);
        when(child.getGuild()).thenReturn(other);
        f.response = withThreads("[[" + message(THREAD, "guild conflict child") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, 11) + "]");
        assertNoResultBody(f.search(), "guild conflict child");
    }

    static Stream<Arguments> parentContainerTypes() {
        return Stream.of(
                Arguments.of(TextChannel.class, ChannelType.TEXT),
                Arguments.of(NewsChannel.class, ChannelType.NEWS),
                Arguments.of(ForumChannel.class, ChannelType.FORUM),
                Arguments.of(MediaChannel.class, ChannelType.MEDIA)
        );
    }

    @ParameterizedTest
    @MethodSource("parentContainerTypes")
    void approvedTextNewsForumAndMediaParentsUseTheSameExplicitOptIn(
            Class<? extends GuildChannel> channelClass, ChannelType channelType) {
        Fixture f = new Fixture("", PARENT);
        GuildChannel parent = mock(channelClass);
        when(parent.getId()).thenReturn(PARENT);
        when(parent.getGuild()).thenReturn(f.guild);
        when(parent.getName()).thenReturn("sample-approved-parent");
        when(parent.getType()).thenReturn(channelType);
        when(f.guild.getGuildChannelById(PARENT)).thenReturn(parent);
        f.allow(parent);
        int threadType = channelType == ChannelType.NEWS ? 10 : 11;
        f.response = withThreads("[[" + message(THREAD, "container child") + "]]",
                "[" + threadMetadata(THREAD, GUILD, PARENT, threadType) + "]");
        String result = f.search();
        assertTrue(result.contains("container child"), result);
        assertEquals(List.of(PARENT), query(f.requests.get(0), "channel_id"));
    }


    @Test
    void combinedScopeCannotExceedTheApiChannelFilterBound() {
        StringBuilder exact = new StringBuilder(CHANNEL);
        for (int i = 1; i < 500; i++) {
            exact.append(',').append(100000000000000000L + i);
        }
        Fixture f = new Fixture(exact.toString(), PARENT);
        RuntimeException error = assertThrows(RuntimeException.class, () ->
                f.search(null, "release", null, null, CHANNEL, null, null, null, null, null));
        assertTrue(error.getMessage().contains("500"));
        assertTrue(f.requests.isEmpty());
        verify(f.jda, never()).getGuildById(anyString());
    }


    static Stream<String> invalidRequiredSearchFields() {
        return Stream.of(
                "{\"doing_deep_historical_index\":false,\"messages\":[]}",
                "{\"total_results\":\"0\",\"doing_deep_historical_index\":false,\"messages\":[]}",
                "{\"total_results\":true,\"doing_deep_historical_index\":false,\"messages\":[]}",
                "{\"total_results\":0.5,\"doing_deep_historical_index\":false,\"messages\":[]}",
                "{\"total_results\":0,\"doing_deep_historical_index\":\"false\",\"messages\":[]}",
                "{\"total_results\":0,\"doing_deep_historical_index\":0,\"messages\":[]}",
                "{\"total_results\":0,\"doing_deep_historical_index\":null,\"messages\":[]}"
        );
    }

    @ParameterizedTest
    @MethodSource("invalidRequiredSearchFields")
    void requiredSearchResultFieldsCannotBeCoercedIntoSuccessfulZeroResults(String body) {
        Fixture f = new Fixture(CHANNEL);
        f.response = new GuildMessageSearchService.SearchResponse(200, DataObject.fromJson(body), 0);
        String result = f.search();
        assertTrue(result.startsWith("Error:"), result);
    }

    static Stream<Arguments> nonMessageParentTypes() {
        return Stream.of(
                Arguments.of(ForumChannel.class, ChannelType.FORUM),
                Arguments.of(MediaChannel.class, ChannelType.MEDIA)
        );
    }

    @ParameterizedTest
    @MethodSource("nonMessageParentTypes")
    void forumAndMediaParentsCannotReturnDirectMessagesInPlaceOfChildThreads(
            Class<? extends GuildChannel> channelClass, ChannelType channelType) {
        Fixture f = new Fixture("", PARENT);
        GuildChannel parent = mock(channelClass);
        when(parent.getId()).thenReturn(PARENT);
        when(parent.getGuild()).thenReturn(f.guild);
        when(parent.getName()).thenReturn("sample-container");
        when(parent.getType()).thenReturn(channelType);
        when(f.guild.getGuildChannelById(PARENT)).thenReturn(parent);
        f.allow(parent);
        f.response = ok(1, false, "[[" + message(PARENT, "invalid container message") + "]]");
        assertNoResultBody(f.search(), "invalid container message");
    }

}
