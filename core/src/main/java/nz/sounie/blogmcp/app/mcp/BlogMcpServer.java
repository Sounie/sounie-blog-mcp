package nz.sounie.blogmcp.app.mcp;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Duration;

/**
 * The stdio MCP server {@code blog-mcp}. Built here, so the composition root never imports the SDK.
 */
public final class BlogMcpServer implements AutoCloseable {

  static final String NAME = "blog-mcp";

  /** The longest {@link #close()} waits for a graceful close before closing at once. */
  static final Duration CLOSE_WAIT = Duration.ofSeconds(2);

  private final McpSyncServer server;
  private final PrintStream errors;

  private BlogMcpServer(McpSyncServer server, PrintStream errors) {
    this.server = server;
    this.errors = errors;
  }

  /**
   * Builds and starts the server on the given streams: server info {@code blog-mcp} and the
   * version, the instructions, the tools capability, every tool the provider supports, and the
   * SDK's input validation switched off. Calls {@code onSessionClosed} when the SDK's stdio session
   * closes, whatever the cause (app.md 3.10).
   */
  public static BlogMcpServer start(
      InputStream in,
      OutputStream out,
      String version,
      BlogMcpTools tools,
      Runnable onSessionClosed) {
    McpJsonMapper mapper = McpJsonDefaults.getMapper();
    return new BlogMcpServer(
        McpServer.sync(
                new SessionCloseWatch(
                    new StdioServerTransportProvider(mapper, in, out), onSessionClosed))
            .serverInfo(NAME, version)
            .instructions(ToolDefinitions.instructions())
            .capabilities(ServerCapabilities.builder().tools(true).build())
            .tools(tools.specifications())
            .validateToolInputs(false)
            .build(),
        tools.errors());
  }

  /**
   * Closes the server gracefully, waiting at most {@link #CLOSE_WAIT}; after that, or if the
   * graceful close fails, writes one stderr line and closes it at once.
   */
  @Override
  public void close() {
    try {
      server.getAsyncServer().closeGracefully().block(CLOSE_WAIT);
    } catch (RuntimeException e) {
      errors.println(
          "blog-mcp: the MCP server did not close within "
              + CLOSE_WAIT.toSeconds()
              + " s ("
              + e
              + "); closing it now");
      server.close();
    }
  }
}
