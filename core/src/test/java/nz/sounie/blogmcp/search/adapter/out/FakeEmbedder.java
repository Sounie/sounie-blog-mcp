package nz.sounie.blogmcp.search.adapter.out;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import nz.sounie.blogmcp.search.application.QueryEmbedder;
import nz.sounie.blogmcp.search.domain.embedding.EmbedderUnavailable;
import nz.sounie.blogmcp.search.domain.embedding.Embedding;
import nz.sounie.blogmcp.search.domain.embedding.ImageEmbedder;
import nz.sounie.blogmcp.search.domain.embedding.ImagePixels;
import nz.sounie.blogmcp.search.domain.embedding.PassageEmbedder;
import nz.sounie.blogmcp.search.domain.query.QueryPassage;
import nz.sounie.blogmcp.search.domain.text.Passage;

/**
 * Deterministic fake of our {@link PassageEmbedder}, {@link QueryEmbedder} and {@link
 * ImageEmbedder} ports. By default each text becomes a bag-of-words vector: every lower-cased word
 * is hashed into one of 384 dimensions, and the result is normalised; an image becomes the vector
 * of its dimensions and content hash. Tests can assign exact vectors to passage texts, queries or
 * images, make it fail, and inspect every call.
 */
public final class FakeEmbedder implements PassageEmbedder, QueryEmbedder, ImageEmbedder {

  private final String modelId;
  private final int dimensions;
  private final List<List<Passage>> passageCalls = new CopyOnWriteArrayList<>();
  private final List<QueryPassage> queries = new CopyOnWriteArrayList<>();
  private final Map<String, Embedding> assignedPassages = new ConcurrentHashMap<>();
  private volatile Embedding assignedQuery;
  private volatile Predicate<List<Passage>> failWhen = passages -> false;
  private volatile int countAdjustment;
  private volatile boolean queriesFail;
  private final List<ImagePixels> imageCalls = new CopyOnWriteArrayList<>();
  private final Map<ImagePixels, Embedding> assignedImages = new ConcurrentHashMap<>();
  private volatile Predicate<ImagePixels> imagesFailWhen = pixels -> false;
  private volatile Consumer<List<Passage>> beforePassages = passages -> {};

  public FakeEmbedder() {
    this("fake-model", 384);
  }

  public FakeEmbedder(String modelId, int dimensions) {
    this.modelId = modelId;
    this.dimensions = dimensions;
  }

  @Override
  public String modelId() {
    return modelId;
  }

  @Override
  public List<Embedding> embedPassages(List<Passage> passages) {
    beforePassages.accept(passages);
    passageCalls.add(List.copyOf(passages));
    if (failWhen.test(passages)) {
      throw new EmbedderUnavailable("fake embedder failure");
    }
    List<Embedding> embeddings =
        passages.stream()
            .map(p -> assignedPassages.getOrDefault(p.text(), bagOfWords(dimensions, p.text())))
            .toList();
    return withAdjustedCount(embeddings);
  }

  @Override
  public Embedding embedQuery(QueryPassage query) {
    queries.add(query);
    if (queriesFail) {
      throw new EmbedderUnavailable("fake embedder failure");
    }
    if (assignedQuery != null) {
      return assignedQuery;
    }
    return bagOfWords(dimensions, query.text());
  }

  @Override
  public Embedding embedImage(ImagePixels pixels) {
    imageCalls.add(pixels);
    if (imagesFailWhen.test(pixels)) {
      throw new EmbedderUnavailable("fake image embedder failure");
    }
    return assignedImages.getOrDefault(
        pixels,
        bagOfWords(
            dimensions,
            "image " + pixels.width() + "x" + pixels.height() + " " + pixels.hashCode()));
  }

  /** Returns this vector for an image with exactly these pixels. */
  public FakeEmbedder assignImage(ImagePixels pixels, Embedding embedding) {
    assignedImages.put(pixels, embedding);
    return this;
  }

  /** Fails {@code embedImage} for exactly these pixels, until {@link #imagesWorking()}. */
  public FakeEmbedder failingForImage(ImagePixels pixels) {
    this.imagesFailWhen = pixels::equals;
    return this;
  }

  /** Embeds every image normally again. */
  public FakeEmbedder imagesWorking() {
    this.imagesFailWhen = pixels -> false;
    return this;
  }

  public List<ImagePixels> imageCalls() {
    return List.copyOf(imageCalls);
  }

  /** Returns this vector for a passage with exactly this text. */
  public FakeEmbedder assign(String passageText, Embedding embedding) {
    assignedPassages.put(passageText, embedding);
    return this;
  }

  /**
   * Breaks the port's contract: returns this many embeddings more (positive) or fewer (negative)
   * than passages.
   */
  public FakeEmbedder returningWrongCount(int adjustment) {
    this.countAdjustment = adjustment;
    return this;
  }

  private List<Embedding> withAdjustedCount(List<Embedding> embeddings) {
    int adjustment = countAdjustment;
    if (adjustment < 0) {
      return embeddings.subList(0, Math.max(0, embeddings.size() + adjustment));
    }
    List<Embedding> padded = new java.util.ArrayList<>(embeddings);
    for (int i = 0; i < adjustment; i++) {
      padded.add(bagOfWords(dimensions, "extra " + i));
    }
    return List.copyOf(padded);
  }

  /** Returns this vector for every query. */
  public FakeEmbedder answerQueriesWith(Embedding embedding) {
    this.assignedQuery = embedding;
    return this;
  }

  /**
   * Runs the action at the start of every {@code embedPassages} call, on the calling thread, e.g.
   * to request a stop or to block while a post is being embedded.
   */
  public FakeEmbedder beforeEachPassageCall(Consumer<List<Passage>> action) {
    this.beforePassages = action;
    return this;
  }

  /** Fails every {@code embedPassages} call. */
  public FakeEmbedder failing() {
    return failWhen(passages -> true);
  }

  /** Fails {@code embedPassages} calls with any passage containing this text. */
  public FakeEmbedder failingForPassagesContaining(String marker) {
    return failWhen(passages -> passages.stream().anyMatch(p -> p.text().contains(marker)));
  }

  /** Fails every {@code embedQuery} call, until {@link #working()}. */
  public FakeEmbedder failingQueries() {
    this.queriesFail = true;
    return this;
  }

  /** Embeds passages and queries normally again. */
  public FakeEmbedder working() {
    this.queriesFail = false;
    return failWhen(passages -> false);
  }

  private FakeEmbedder failWhen(Predicate<List<Passage>> condition) {
    this.failWhen = condition;
    return this;
  }

  public List<List<Passage>> passageCalls() {
    return List.copyOf(passageCalls);
  }

  public List<Passage> allPassages() {
    return passageCalls.stream().flatMap(List::stream).toList();
  }

  public List<QueryPassage> queries() {
    return List.copyOf(queries);
  }

  public int passageCallCount() {
    return passageCalls.size();
  }

  public void clearCalls() {
    passageCalls.clear();
    queries.clear();
    imageCalls.clear();
  }

  /** A deterministic, unit-length vector from the words of the text. */
  public static Embedding bagOfWords(int dimensions, String text) {
    float[] v = new float[dimensions];
    for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
      if (!word.isEmpty()) {
        v[Math.floorMod(word.hashCode(), dimensions)] += 1f;
      }
    }
    v[dimensions - 1] += 0.01f; // never the zero vector
    return new Embedding(dimensions, normalised(v));
  }

  static float[] normalised(float[] v) {
    double sum = 0;
    for (float x : v) {
      sum += (double) x * x;
    }
    float norm = (float) Math.sqrt(sum);
    float[] out = new float[v.length];
    for (int i = 0; i < v.length; i++) {
      out[i] = v[i] / norm;
    }
    return out;
  }
}
