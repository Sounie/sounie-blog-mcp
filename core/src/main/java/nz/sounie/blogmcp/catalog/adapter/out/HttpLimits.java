package nz.sounie.blogmcp.catalog.adapter.out;

import java.time.Duration;

/**
 * How long one request attempt may take (the whole response, body included) and how large its body
 * may be (catalog.md 3.7).
 */
record HttpLimits(Duration attemptTimeout, int maxBodyBytes) {

  /** 10 s per attempt, 16 MiB of body. */
  static final HttpLimits SYNC = new HttpLimits(Duration.ofSeconds(10), 16 * 1024 * 1024);
}
