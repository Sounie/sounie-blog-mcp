package nz.sounie.blogmcp.search.domain.image;

/**
 * Image limits that an {@link ImageRejection} explains to the person searching, so the rule and its
 * explanation read the same value. The file size limit is {@link ImageQuery#MAX_FILE_BYTES} and the
 * pixel limit is {@link nz.sounie.blogmcp.search.domain.embedding.ImagePixels#MAX_PIXELS}.
 */
public final class ImageLimits {

  /** The most redirects followed for one image (search.md 3.7). */
  public static final int MAX_REDIRECTS = 3;

  /**
   * The shortest decoded side, in pixels, that an image may have: a smaller one is a tracking pixel
   * or an icon, not content.
   */
  public static final int MIN_SIDE = 64;

  private ImageLimits() {}
}
