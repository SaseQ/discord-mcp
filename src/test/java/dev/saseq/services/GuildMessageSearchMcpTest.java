package dev.saseq.services;

import dev.saseq.configs.DiscordMcpConfig;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfMember;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.unions.IThreadContainerUnion;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.ToolCallbackProvider;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real JSON-RPC over in-memory pipes; never starts the application or a JDA login. */
@Timeout(15)
class GuildMessageSearchMcpTest {
    private static final String GUILD = "111111111111111111";
    private static final String PARENT = "222222222222222222";
    private static final String THREAD = "333333333333333333";
    private static final String MESSAGE = "444444444444444444";

    private static final class Fixture {
        final JDA jda = mock(JDA.class);
        final Guild guild = mock(Guild.class);
        final SelfMember self = mock(SelfMember.class);
        final List<GuildMessageSearchService.SearchRequest> searches = new ArrayList<>();
        final ThreadChannel child = mock(ThreadChannel.class);
        final IThreadContainerUnion parentReference = mock(IThreadContainerUnion.class);
        GuildMessageSearchService.SearchResponse response = new GuildMessageSearchService.SearchResponse(
                200, DataObject.fromJson("""
                        {"total_results":1,"doing_deep_historical_index":false,"messages":[[
                          {"id":"444444444444444444","guild_id":"111111111111111111",
                           "channel_id":"333333333333333333","content":"local sample message",
                           "timestamp":"2026-01-01T00:00:00Z",
                           "author":{"id":"555555555555555555","username":"sample"},
                           "attachments":[]}
                        ]]}
                        """), 0);

        Fixture() {
            when(jda.getUnavailableGuilds()).thenReturn(Set.of());
            when(jda.getGuildById(GUILD)).thenReturn(guild);
            when(guild.getId()).thenReturn(GUILD);
            when(guild.getSelfMember()).thenReturn(self);
            TextChannel parent = mock(TextChannel.class);
            when(parent.getId()).thenReturn(PARENT);
            when(parent.getIdLong()).thenReturn(Long.parseLong(PARENT));
            when(parent.getGuild()).thenReturn(guild);
            when(parent.getType()).thenReturn(ChannelType.TEXT);
            when(guild.getGuildChannelById(PARENT)).thenReturn(parent);
            when(self.hasPermission(parent, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)).thenReturn(true);
            when(parentReference.getId()).thenReturn(PARENT);
            when(parentReference.getIdLong()).thenReturn(Long.parseLong(PARENT));
            when(parentReference.getGuild()).thenReturn(guild);
            when(child.getId()).thenReturn(THREAD);
            when(child.getIdLong()).thenReturn(Long.parseLong(THREAD));
            when(child.getGuild()).thenReturn(guild);
            when(child.getType()).thenReturn(ChannelType.GUILD_PUBLIC_THREAD);
            when(child.getParentChannel()).thenReturn(parentReference);
            when(child.isJoined()).thenReturn(true);
            when(guild.getGuildChannelById(THREAD)).thenReturn(child);
            when(guild.getThreadChannelById(THREAD)).thenReturn(child);
            when(self.hasPermission(child, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)).thenReturn(true);
        }

        GuildMessageSearchService service(String scope, boolean includeChildThreads) {
            return new GuildMessageSearchService(jda, request -> {
                searches.add(request);
                return response;
            }, GUILD, includeChildThreads ? "" : THREAD, includeChildThreads ? scope : "");
        }
    }

    private static ToolCallbackProvider productionTools(Fixture fixture, GuildMessageSearchService service)
            throws Exception {
        Method factory = Arrays.stream(DiscordMcpConfig.class.getMethods())
                .filter(method -> method.getName().equals("discordTools"))
                .findFirst().orElseThrow();
        Object[] arguments = new Object[factory.getParameterCount()];
        Class<?>[] types = factory.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            // Existing service constructors only store JDA; no bean startup or network.
            arguments[i] = types[i] == GuildMessageSearchService.class
                    ? service : types[i].getConstructor(JDA.class).newInstance(fixture.jda);
        }
        return (ToolCallbackProvider) factory.invoke(new DiscordMcpConfig(), arguments);
    }

    private static final class McpWire implements AutoCloseable {
        final PipedInputStream serverInput = new PipedInputStream(1 << 20);
        final PipedOutputStream clientOutput = new PipedOutputStream();
        final PipedInputStream clientInput = new PipedInputStream(1 << 20);
        final PipedOutputStream serverOutput = new PipedOutputStream();
        final BufferedWriter writer;
        final BufferedReader reader;
        final McpSyncServer server;
        int nextId;

        McpWire(ToolCallbackProvider callbacks) throws Exception {
            clientOutput.connect(serverInput);
            serverOutput.connect(clientInput);
            writer = new BufferedWriter(new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8));
            reader = new BufferedReader(new InputStreamReader(clientInput, StandardCharsets.UTF_8));
            var mapper = new JacksonMcpJsonMapper(JsonMapper.builder().build());
            var transport = new StdioServerTransportProvider(mapper, serverInput, serverOutput);
            server = McpServer.sync(transport)
                    .jsonMapper(mapper)
                    .serverInfo("offline-production-tools-test", "1")
                    .requestTimeout(Duration.ofSeconds(5))
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                    .tools(McpToolUtils.toSyncToolSpecifications(callbacks.getToolCallbacks()))
                    .build();
            DataObject initialized = rpc("initialize", DataObject.empty()
                    .put("protocolVersion", transport.protocolVersions().get(0))
                    .put("capabilities", DataObject.empty())
                    .put("clientInfo", DataObject.empty().put("name", "offline-test").put("version", "1")));
            assertTrue(initialized.hasKey("result"), "MCP initialization must succeed");
            send(DataObject.empty().put("jsonrpc", "2.0").put("method", "notifications/initialized"));
        }

        void send(DataObject message) throws Exception {
            writer.write(message.toString());
            writer.newLine();
            writer.flush();
        }

        DataObject rpc(String method, DataObject params) throws Exception {
            int id = ++nextId;
            send(DataObject.empty().put("jsonrpc", "2.0").put("id", id)
                    .put("method", method).put("params", params));
            while (true) {
                String line = reader.readLine();
                assertNotNull(line, "MCP transport unexpectedly closed");
                DataObject response = DataObject.fromJson(line);
                if (response.hasKey("id") && response.getLong("id") == id) {
                    return response;
                }
            }
        }

        DataObject call() throws Exception {
            return rpc("tools/call", DataObject.empty().put("name", "search_guild_messages")
                    .put("arguments", DataObject.empty().put("guildId", GUILD)
                            .put("channelId", PARENT).put("content", "local")));
        }

        @Override
        public void close() throws Exception {
            writer.close();
            server.close();
            reader.close();
            serverInput.close();
            serverOutput.close();
        }
    }

    @Test
    void productionProviderListsAndCallsOptedInParentAndChildSearchOverMcp() throws Exception {
        Fixture fixture = new Fixture();
        try (McpWire mcp = new McpWire(productionTools(fixture, fixture.service(PARENT, true)))) {
            DataArray tools = mcp.rpc("tools/list", DataObject.empty()).getObject("result").getArray("tools");
            long matches = 0;
            for (int i = 0; i < tools.length(); i++) {
                if ("search_guild_messages".equals(tools.getObject(i).getString("name"))) {
                    matches++;
                    assertTrue(tools.getObject(i).getObject("inputSchema").getObject("properties")
                            .hasKey("channelId"));
                }
            }
            assertEquals(1, matches, "the actual production provider must register the new tool once");
            assertTrue(tools.length() > 1, "use the production multi-service provider");

            DataObject response = mcp.call();
            assertTrue(response.hasKey("result"));
            assertFalse(response.getObject("result").getBoolean("isError", false));
            String result = response.toString();
            assertTrue(result.contains("local sample message"));
            assertTrue(result.contains("https://discord.com/channels/" + GUILD + "/" + THREAD + "/" + MESSAGE));
            assertEquals(1, fixture.searches.size());
            assertEquals(List.of(PARENT), fixture.searches.get(0).channelIds());
        }
    }

    @Test
    void parentSearchIsDeniedByDefaultThroughMcpBeforeTransport() throws Exception {
        Fixture fixture = new Fixture();
        try (McpWire mcp = new McpWire(productionTools(fixture, fixture.service(PARENT, false)))) {
            DataObject response = mcp.call();
            assertFalse(response.toString().contains("local sample message"));
            assertTrue(response.hasKey("error") || response.getObject("result").getBoolean("isError", false)
                    || response.toString().contains("Error:"));
            assertTrue(fixture.searches.isEmpty());
        }
    }

    @Test
    void emptyScopeStaysDisabledThroughMcpEvenWithParentOptIn() throws Exception {
        Fixture fixture = new Fixture();
        try (McpWire mcp = new McpWire(productionTools(fixture, fixture.service("", true)))) {
            DataObject response = mcp.call();
            assertFalse(response.toString().contains("local sample message"));
            assertTrue(fixture.searches.isEmpty());
        }
    }

    @Test
    void childOfAnotherParentCannotLeakThroughMcpResult() throws Exception {
        Fixture fixture = new Fixture();
        when(fixture.parentReference.getId()).thenReturn("999999999999999999");
        when(fixture.parentReference.getIdLong()).thenReturn(999999999999999999L);
        try (McpWire mcp = new McpWire(productionTools(fixture, fixture.service(PARENT, true)))) {
            DataObject response = mcp.call();
            assertEquals(1, fixture.searches.size());
            assertFalse(response.toString().contains("local sample message"));
            assertTrue(response.toString().contains("Error:"));
        }
    }
}
