package dev.aparikh.aipoweredsearch.solr.vectorstore;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.solr.client.solrj.SolrClient;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Component;

/**
 * Factory for creating and caching VectorStore instances per Solr collection.
 *
 * <p>This factory maintains a simple cache using {@link ConcurrentHashMap} for high-performance
 * concurrent access. While this implementation doesn't provide LRU eviction, it offers excellent
 * concurrency characteristics and is suitable for most use cases where the number of collections is
 * reasonably bounded.
 *
 * <p>For production systems with many collections (>100), consider implementing LRU eviction using
 * a library like Caffeine or Guava Cache, or manually tracking access patterns if strict memory
 * bounds are required.
 *
 * <p>Benefits of using ConcurrentHashMap:
 *
 * <ul>
 *   <li>Lock-free reads and fine-grained locking for writes
 *   <li>Better performance under high concurrency
 *   <li>No global locks that could become bottlenecks
 *   <li>Simpler implementation with fewer moving parts
 * </ul>
 *
 * <p>This factory is the only type in {@code solr.vectorstore} that other modules may use: it is
 * exposed as the Spring Modulith named interface {@code solr :: vectorstore} and hands out Spring
 * AI's {@link VectorStore} interface, so {@link SolrVectorStore} and its options stay internal to
 * the {@code solr} module.
 */
@Component
@NamedInterface("vectorstore")
public class VectorStoreFactory {

  private final SolrClient solrClient;
  private final EmbeddingModel embeddingModel;

  /**
   * High-performance concurrent cache for VectorStore instances. Uses ConcurrentHashMap for
   * excellent concurrency characteristics.
   */
  private final Map<String, VectorStore> cache;

  public VectorStoreFactory(SolrClient solrClient, EmbeddingModel embeddingModel) {
    this.solrClient = solrClient;
    this.embeddingModel = embeddingModel;
    this.cache = new ConcurrentHashMap<>();
  }

  /**
   * Returns a VectorStore instance bound to the given collection. Instances are cached for reuse.
   *
   * <p>This method uses {@link ConcurrentHashMap#computeIfAbsent} which provides atomic creation of
   * VectorStore instances, ensuring that only one instance is created per collection even under
   * concurrent access.
   *
   * @param collection the name of the Solr collection
   * @return a VectorStore instance for the specified collection
   * @throws IllegalArgumentException if collection is null or blank
   */
  public VectorStore forCollection(String collection) {
    if (collection == null || collection.trim().isEmpty()) {
      throw new IllegalArgumentException("Collection name cannot be null or blank");
    }

    // ConcurrentHashMap.computeIfAbsent is atomic and efficient
    // It guarantees that the mapping function is called at most once
    return cache.computeIfAbsent(
        collection,
        c ->
            SolrVectorStore.builder(solrClient, c, embeddingModel)
                // No observation registry, so these stores record nothing today. If one is ever
                // added, their spans must not carry the search text or filter either.
                .customObservationConvention(new ContentFreeVectorStoreObservationConvention())
                .build());
  }

  /**
   * Returns the current size of the cache. Useful for monitoring and testing.
   *
   * @return the number of cached VectorStore instances
   */
  public int getCacheSize() {
    return cache.size();
  }

  /**
   * Clears the cache, removing all cached VectorStore instances. Useful for testing or when you
   * need to force recreation of instances.
   */
  public void clearCache() {
    cache.clear();
  }

  /**
   * Removes a specific collection from the cache. Useful when a collection is deleted or needs to
   * be refreshed.
   *
   * @param collection the name of the collection to remove
   * @return the removed VectorStore instance, or null if not cached
   */
  public @Nullable VectorStore evict(String collection) {
    return cache.remove(collection);
  }

  /**
   * Returns the embedding model used by this factory. Useful when you need to generate embeddings
   * directly.
   *
   * @return the embedding model
   */
  public EmbeddingModel getEmbeddingModel() {
    return embeddingModel;
  }
}
