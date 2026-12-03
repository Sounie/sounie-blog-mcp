package nz.sounie.blogmcp.app;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import nz.sounie.blogmcp.app.mcp.BlogMcpServer;
import nz.sounie.blogmcp.app.mcp.BlogMcpTools;
import nz.sounie.blogmcp.app.mcp.SiteChoices;
import nz.sounie.blogmcp.catalog.adapter.out.JsonFileSiteDirectory;
import nz.sounie.blogmcp.catalog.domain.site.InvalidSitesConfiguration;
import nz.sounie.blogmcp.catalog.domain.site.SitesConfiguration;
import nz.sounie.blogmcp.catalog.domain.site.SitesConfigurationMissing;
import nz.sounie.blogmcp.search.application.embedding.spi.EmbeddingProvider;

/** Starts the stdio MCP server {@code blog-mcp} (app.md 3.4, 3.10). */
public final class Main {

  private Main() {}

  public static void main(String[] args) throws InterruptedException {
    PrintStream protocol = StdoutGuard.install();
    try {
      serveUntilSessionEnd(protocol).leave(System::exit);
    } catch (StartupFailure e) {
      System.err.println("blog-mcp cannot start: " + e.getMessage());
      System.exit(1);
    }
  }

  /** Serves until the session can no longer serve, runs the shutdown sequence; the trigger. */
  private static ExitTrigger serveUntilSessionEnd(PrintStream protocol)
      throws InterruptedException {
    AppPaths paths = AppPaths.resolve(System.getenv(), Path.of(System.getProperty("user.home")));
    JsonFileSiteDirectory sites = new JsonFileSiteDirectory(paths.configFile());
    SitesConfiguration configuration = load(sites);
    createDataDirectory(paths.dataDirectory());

    EmbeddingProvider provider =
        EmbeddingProviderDiscovery.discover(Thread.currentThread().getContextClassLoader());
    SessionEnd session = new SessionEnd();
    // Written by the reporting thread, so a signal is announced before the hook's sequence runs.
    session.whenEnded(trigger -> System.err.println(trigger.description()));
    StopRequest stop = new StopRequest();
    // A fatal error in the job or a tool call ends the session with FATAL_ERROR (app.md 3.11).
    Consumer<Throwable> escalation = ErrorSeverity.escalationTo(session);
    Wiring wiring =
        Wiring.assemble(
            paths.dataDirectory(),
            sites,
            Adapters.production(provider),
            System.err,
            stop,
            escalation);
    ExecutorJobTimer timer = new ExecutorJobTimer();
    // Each search asks for a coalesced, timeboxed refresh on the job thread (app.md 3.12).
    RefreshRequests refreshes = wiring.refreshesOn(timer);
    BlogMcpTools textTools =
        new BlogMcpTools(
            wiring.searchPosts(),
            wiring.getPost(),
            siteChoices(configuration),
            System.err,
            escalation,
            refreshes::request);
    // find_posts_like_image only for a provider that can embed images (app.md 3.9).
    BlogMcpTools tools =
        wiring.findPostsLikeImage().map(textTools::withImageSearch).orElse(textTools);
    // The server is started after the hook is registered, so a signal can never miss the hook;
    // until the server has started there is nothing to close.
    AtomicReference<Runnable> closeServer = new AtomicReference<>(() -> {});
    ShutdownSequence sequence =
        new ShutdownSequence(
            stop,
            timer,
            () -> closeServer.get().run(),
            new ShutdownDrain(provider, System.err),
            System.err);
    // SIGTERM and SIGINT; on our own System.exit the sequence is already done (app.md 3.10).
    Runtime.getRuntime()
        .addShutdownHook(new Thread(new ShutdownHook(session, sequence), "shutdown"));
    BlogMcpServer server =
        BlogMcpServer.start(
            EndOfInputWatch.wrap(System.in, session).stream(),
            protocol,
            version(),
            tools,
            () -> session.report(ExitTrigger.READER_STOPPED));
    closeServer.set(server::close);
    ProcessHandle.current()
        .parent()
        .ifPresentOrElse(
            parent -> ParentWatch.start(parent, session),
            () ->
                System.err.println("blog-mcp: no parent process; running without a parent watch"));
    refreshes.schedule(configuration.syncInterval());

    ExitTrigger trigger = session.await();
    sequence.run();
    return trigger;
  }

  private static SitesConfiguration load(JsonFileSiteDirectory sites) {
    try {
      return sites.load();
    } catch (SitesConfigurationMissing | InvalidSitesConfiguration | IllegalStateException e) {
      // IllegalStateException: the file is not valid JSON.
      throw new StartupFailure(e.getMessage());
    }
  }

  private static void createDataDirectory(Path dataDirectory) {
    try {
      Files.createDirectories(dataDirectory);
    } catch (IOException e) {
      throw new StartupFailure("Cannot create the data directory " + dataDirectory + ": " + e);
    }
  }

  private static SiteChoices siteChoices(SitesConfiguration configuration) {
    return SiteChoices.of(configuration.sites().stream().map(site -> site.id().value()).toList());
  }

  /** {@code Implementation-Version} from the jar manifest; {@code dev} when run from classes. */
  private static String version() {
    return Optional.ofNullable(Main.class.getPackage().getImplementationVersion()).orElse("dev");
  }
}
