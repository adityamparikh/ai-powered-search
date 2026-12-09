/**
 * Solr-backed VectorStore implementation for Spring AI semantic search.
 *
 * <p>A sub-package is internal to its module ({@code solr}) unless it is exposed on purpose. This
 * one is: {@code search} and {@code indexing} both obtain their vector stores from {@code
 * VectorStoreFactory}. The annotation documents that decision; {@code ArchitectureTest} fails on
 * any other cross-module use of a sub-package.
 */
@NamedInterface("vectorstore")
@NullMarked
package dev.aparikh.aipoweredsearch.solr.vectorstore;

import org.jspecify.annotations.NullMarked;
import org.springframework.modulith.NamedInterface;
