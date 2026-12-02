package nz.sounie.blogmcp.app.mcp;

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.util.List;
import java.util.Objects;
import reactor.core.publisher.Mono;

/**
 * Decorates the SDK's transport provider so that closing a session's transport, for whatever
 * reason, calls {@code onSessionClosed} (app.md 3.10, ADR 0012). The SDK closes the stdio session
 * on every exit from its reader loop, but offers no callback for it. Everything else is delegated
 * unchanged.
 */
final class SessionCloseWatch implements McpServerTransportProvider {

  private final McpServerTransportProvider provider;
  private final Runnable onSessionClosed;

  SessionCloseWatch(McpServerTransportProvider provider, Runnable onSessionClosed) {
    this.provider = Objects.requireNonNull(provider, "provider");
    this.onSessionClosed = Objects.requireNonNull(onSessionClosed, "onSessionClosed");
  }

  @Override
  public void setSessionFactory(McpServerSession.Factory sessionFactory) {
    provider.setSessionFactory(
        transport -> sessionFactory.create(new WatchedTransport(transport, onSessionClosed)));
  }

  @Override
  public Mono<Void> notifyClients(String method, Object params) {
    return provider.notifyClients(method, params);
  }

  @Override
  public Mono<Void> notifyClient(String sessionId, String method, Object params) {
    return provider.notifyClient(sessionId, method, params);
  }

  @Override
  public void close() {
    provider.close();
  }

  @Override
  public Mono<Void> closeGracefully() {
    return provider.closeGracefully();
  }

  @Override
  public List<String> protocolVersions() {
    return provider.protocolVersions();
  }

  /** A session transport that reports its own close, graceful or not. */
  private record WatchedTransport(McpServerTransport transport, Runnable onClosed)
      implements McpServerTransport {

    @Override
    public void close() {
      try {
        transport.close();
      } finally {
        // Reported even if the SDK's close throws, so the process can never stay alive but deaf.
        onClosed.run();
      }
    }

    @Override
    public Mono<Void> closeGracefully() {
      return transport.closeGracefully().doFinally(signal -> onClosed.run());
    }

    @Override
    public Mono<Void> sendMessage(JSONRPCMessage message) {
      return transport.sendMessage(message);
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
      return transport.unmarshalFrom(data, typeRef);
    }

    @Override
    public List<String> protocolVersions() {
      return transport.protocolVersions();
    }
  }
}
