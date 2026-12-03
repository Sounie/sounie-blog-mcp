package nz.sounie.blogmcp.catalog.application;

import java.time.Instant;
import java.util.Optional;
import nz.sounie.blogmcp.catalog.domain.site.Site;
import nz.sounie.blogmcp.catalog.domain.sync.ChangeOrder;
import nz.sounie.blogmcp.catalog.domain.sync.PageCursor;
import nz.sounie.blogmcp.catalog.domain.sync.SourcePage;
import nz.sounie.blogmcp.catalog.domain.sync.SourceUnavailable;

/**
 * Port: pages through the source entries of a site.
 *
 * <p>Contract: {@code changedSince} must be sent to the platform with an explicit UTC offset
 * ({@code Z} or {@code +00:00}), never as a zone-less local date-time.
 */
public interface BlogSource {

  ChangeOrder changeOrder();

  /**
   * Every request is bounded in time and size, and a transient failure is retried inside the
   * source; no attempt or pause starts once {@code stop} reports a stop (catalog.md 3.7).
   *
   * @param changedSince only entries changed since this instant, or every entry when empty
   * @param stop the sync's stop, consulted before every request attempt and every pause
   * @throws SourceUnavailable on transport or HTTP failure, once retrying is over or stopped
   */
  SourcePage fetch(Site site, Optional<Instant> changedSince, PageCursor cursor, SyncStop stop);
}
