package dev.aparikh.aipoweredsearch.search;

import dev.aparikh.aipoweredsearch.limits.InputLimits;
import dev.aparikh.aipoweredsearch.search.model.AskRequest;
import dev.aparikh.aipoweredsearch.search.model.AskResponse;
import dev.aparikh.aipoweredsearch.search.model.FieldInfo;
import dev.aparikh.aipoweredsearch.search.model.QueryGenerationResponse;
import dev.aparikh.aipoweredsearch.search.model.SearchRequest;
import dev.aparikh.aipoweredsearch.search.model.SearchResponse;
import dev.aparikh.aipoweredsearch.solr.vectorstore.VectorStoreFactory;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

/**
 * Service layer for AI-enhanced search operations.
 *
 * <p>This service orchestrates various search strategies including:
 *
 * <ul>
 *   <li>Traditional keyword search with AI-powered query generation
 *   <li>Semantic vector search using embeddings and similarity matching
 *   <li>Hybrid search combining lexical and semantic search using RRF (Reciprocal Rank Fusion)
 *   <li>RAG-based conversational question answering
 * </ul>
 *
 * <p>The service integrates multiple AI models and search backends:
 *
 * <ul>
 *   <li>Claude AI (Anthropic) for natural language understanding and response generation
 *   <li>OpenAI embeddings for vector similarity search
 *   <li>Apache Solr for both traditional and vector-based search with RRF support
 *   <li>PostgreSQL for conversation history persistence
 * </ul>
 *
 * @author Aditya Parikh
 * @since 1.0.0
 * @see SearchRepository
 * @see SearchController
 */
@Service
public class SearchService {

  /** The form of a server-issued conversation ID: what {@link UUID#toString()} produces. */
  private static final Pattern ISSUED_ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private static final Logger log = LoggerFactory.getLogger(SearchService.class);

  private final Resource systemResource;
  private final SearchRepository searchRepository;
  private final ChatClient chatClient;
  private final ChatClient ragChatClient;
  private final VectorStoreFactory vectorStoreFactory;
  private final ChatMemory chatMemory;

  /**
   * Constructs a new SearchService with required dependencies.
   *
   * @param systemResource the system prompt template for traditional search query generation
   * @param searchRepository the repository for low-level Solr operations
   * @param chatClient the ChatClient configured for search query generation
   * @param ragChatClient the ChatClient configured with RetrievalAugmentationAdvisor for RAG
   * @param vectorStoreFactory the factory to obtain per-collection VectorStore instances
   * @param chatMemory the chat memory {@code /ask} conversations are kept in
   */
  public SearchService(
      @Value("classpath:/prompts/system-message.st") Resource systemResource,
      SearchRepository searchRepository,
      @Qualifier("searchChatClient") ChatClient chatClient,
      @Qualifier("ragChatClient") ChatClient ragChatClient,
      VectorStoreFactory vectorStoreFactory,
      ChatMemory chatMemory) {
    this.systemResource = systemResource;
    this.searchRepository = searchRepository;
    this.chatClient = chatClient;
    this.ragChatClient = ragChatClient;
    this.vectorStoreFactory = vectorStoreFactory;
    this.chatMemory = chatMemory;
  }

  /**
   * Performs AI-enhanced traditional search on a Solr collection.
   *
   * <p>This method uses Claude AI to intelligently parse natural language queries and generate
   * optimized Solr search parameters including:
   *
   * <ul>
   *   <li>Query terms (q parameter)
   *   <li>Filter queries (fq parameter) for refinement
   *   <li>Sorting criteria
   *   <li>Field list for response
   *   <li>Faceting parameters for aggregation
   * </ul>
   *
   * <p>Example queries that Claude can understand:
   *
   * <ul>
   *   <li>"find all Java books published after 2020, sorted by date"
   *   <li>"search for spring framework tutorials with code examples"
   *   <li>"show me electronics under $500, group by brand"
   * </ul>
   *
   * @param collection the name of the Solr collection to search
   * @param freeTextQuery the natural language search query
   * @return a {@link SearchResponse} containing matched documents and facets
   * @throws IllegalArgumentException if collection or query is null or empty
   */
  public SearchResponse search(String collection, String freeTextQuery) {
    validateSearchInputs(collection, freeTextQuery);
    log.debug("Searching for collection: {}, query: {}", collection, freeTextQuery);

    String userMessage = buildQueryUserMessage(freeTextQuery, collection);
    QueryGenerationResponse queryGenerationResponse =
        SolrParamGuard.screen(generateQueryWithAI(systemResource, userMessage));

    SearchRequest searchRequest =
        new SearchRequest(
            queryGenerationResponse.q(),
            queryGenerationResponse.fq(),
            queryGenerationResponse.sort(),
            queryGenerationResponse.fl(),
            new SearchRequest.Facet(
                queryGenerationResponse.facetFields(), queryGenerationResponse.facetQuery()));
    log.debug("Search request: {}", searchRequest);
    return searchRepository.search(collection, searchRequest);
  }

  /**
   * Performs semantic search using vector similarity with optional tuning parameters and field
   * selection.
   *
   * <p>This method leverages {@link SolrVectorStore#doSimilaritySearch} to avoid code duplication
   * and benefit from the observability features of {@link
   * org.springframework.ai.vectorstore.observation.AbstractObservationVectorStore}.
   *
   * @param collection the Solr collection to search
   * @param freeTextQuery the natural language search query
   * @param k optional topK results to return
   * @param minScore optional minimum similarity score threshold [0..1]
   * @param fieldsCsv optional comma-separated list of fields to include in the response (metadata
   *     keys or 'content')
   * @return search response with semantically similar documents
   */
  public SearchResponse semanticSearch(
      String collection,
      String freeTextQuery,
      @Nullable Integer k,
      @Nullable Double minScore,
      @Nullable String fieldsCsv) {
    validateSearchInputs(collection, freeTextQuery);
    log.debug(
        "Semantic search for collection: {}, query: {}, k: {}, minScore: {}, fields: {}",
        collection,
        freeTextQuery,
        k,
        minScore,
        fieldsCsv);

    // Use a higher default topK to improve recall for short/natural queries
    int topK = (k != null && k > 0) ? k : InputLimits.DEFAULT_SEMANTIC_K;
    double similarityThreshold = (minScore != null) ? minScore : 0.0;

    // Build Spring AI SearchRequest - leverages VectorStore's built-in search capabilities
    // Note: We don't apply AI-generated filters here to maximize recall for semantic search
    org.springframework.ai.vectorstore.SearchRequest searchRequest =
        org.springframework.ai.vectorstore.SearchRequest.builder()
            .query(freeTextQuery)
            .topK(topK)
            .similarityThreshold(similarityThreshold)
            .build();

    // Get VectorStore for the collection and execute similarity search
    // This delegates to SolrVectorStore.doSimilaritySearch() which has:
    // - Observability/metrics support via AbstractObservationVectorStore
    // - Proper embedding generation
    // - KNN query execution
    VectorStore vectorStore = vectorStoreFactory.forCollection(collection);
    List<Document> documents = vectorStore.similaritySearch(searchRequest);

    log.debug("Semantic search returned {} documents", documents.size());

    // Convert Spring AI Documents to SearchResponse format
    return toSearchResponse(documents, SolrParamGuard.fieldList(fieldsCsv));
  }

  /**
   * Performs hybrid search combining traditional keyword search with semantic vector search using
   * RRF.
   *
   * <p>This method leverages Reciprocal Rank Fusion (RRF) to combine results from two search
   * strategies:
   *
   * <ul>
   *   <li>Lexical search: Traditional keyword-based search using Solr's edismax query parser
   *   <li>Semantic search: Vector similarity search using KNN with embeddings
   * </ul>
   *
   * <p>RRF improves search quality by:
   *
   * <ol>
   *   <li>Running both searches independently
   *   <li>Ranking results from each search
   *   <li>Combining rankings using the formula: score = sum(1 / (k + rank))
   *   <li>Re-ranking final results by the combined score
   * </ol>
   *
   * @param collection the Solr collection to search
   * @param freeTextQuery the natural language search query
   * @param k optional topK results for vector search (defaults to 100)
   * @param minScore optional minimum cosine similarity [0..1], applied to the vector leg before
   *     fusion; it does not threshold keyword hits or the fused RRF score
   * @param fieldsCsv optional comma-separated list of fields to include in the response
   * @return search response with hybrid-ranked documents
   */
  public SearchResponse hybridSearch(
      String collection,
      String freeTextQuery,
      @Nullable Integer k,
      @Nullable Double minScore,
      @Nullable String fieldsCsv) {
    validateSearchInputs(collection, freeTextQuery);
    log.debug(
        "Hybrid search for collection: {}, query: {}, k: {}, minScore: {}, fields: {}",
        collection,
        freeTextQuery,
        k,
        minScore,
        fieldsCsv);

    // Step 1 & 2: Generate query with AI
    String userMessage = buildQueryUserMessage(freeTextQuery, collection);
    QueryGenerationResponse queryGenerationResponse =
        generateQueryWithAI(systemResource, userMessage);

    // Step 3: Build filter expression from the generated filters that are safe to send
    String filterExpression =
        buildFilterExpression(SolrParamGuard.filterQueries(queryGenerationResponse.fq()));
    String fields = SolrParamGuard.fieldList(fieldsCsv);

    // Step 4: Execute hybrid search using RRF in Solr
    // Repository will handle embedding generation internally
    int topK = (k != null && k > 0) ? k : InputLimits.DEFAULT_HYBRID_K;

    return searchRepository.executeHybridRerankSearch(
        collection, queryGenerationResponse.q(), topK, filterExpression, fields, minScore);
  }

  /**
   * Performs conversational question-answering with RAG (Retrieval-Augmented Generation).
   *
   * <p>This method:
   *
   * <ol>
   *   <li>Uses RetrievalAugmentationAdvisor to retrieve relevant context with hybrid search
   *   <li>Passes the question and retrieved context to Claude AI
   *   <li>Returns a natural language answer based on the indexed documents
   *   <li>Maintains conversation history for follow-up questions
   * </ol>
   *
   * <p>A request without a conversation ID starts a new conversation, whose server-issued ID is
   * returned in the response. Follow-ups pass that ID back.
   *
   * <p>Unlike semantic search which returns document matches, this method returns a conversational
   * answer synthesized from the retrieved documents.
   *
   * @param askRequest the question and conversation context
   * @return conversational answer with source document IDs
   * @throws ConversationNotFoundException if the request names a conversation the server did not
   *     issue
   */
  public AskResponse ask(AskRequest askRequest) {
    log.debug("RAG question answering for: {}", askRequest.question());

    String conversationId = resolveConversationId(askRequest.conversationId());

    // The RetrievalAugmentationAdvisor automatically:
    // 1. Retrieves relevant documents via HybridDocumentRetriever (keyword + vector, RRF-fused)
    // 2. Adds them as context to the prompt
    // 3. Claude generates an answer based on that context
    //
    // We ask for the full ChatClientResponse rather than just content() because the advisor
    // publishes the documents it retrieved into the response context, which lets us report
    // them as sources.
    ChatClientResponse chatClientResponse =
        ragChatClient
            .prompt()
            .user(askRequest.question())
            .advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId))
            .call()
            .chatClientResponse();

    String answer = extractAnswer(chatClientResponse);
    List<String> sources = extractSources(chatClientResponse);

    log.debug("RAG answer generated from {} retrieved document(s)", sources.size());

    return new AskResponse(answer, conversationId, sources);
  }

  /**
   * Returns the conversation this request continues, or a new one when it names none.
   *
   * <p>The server issues conversation IDs as random UUIDs, so they cannot be guessed. An ID it
   * never handed out is rejected rather than adopted: otherwise clients would choose their own,
   * often guessable, IDs, and two callers who picked the same one would share a history. Two checks
   * decide whether the server issued an ID:
   *
   * <ol>
   *   <li>It has the canonical form {@link UUID#toString()} produces. This runs before any memory
   *       read, so it rejects rows written before the server issued IDs (the old shared {@code
   *       "default"} conversation, client-chosen IDs such as {@code user-123}) and input the
   *       database cannot store, such as a NUL byte.
   *   <li>It has history in chat memory. This costs one memory read per follow-up, the same read
   *       the memory advisor makes straight after.
   * </ol>
   *
   * <p>A client that chose its own UUID-shaped IDs before this check existed passes both, and can
   * still continue those conversations. Neither check binds a conversation to its caller: anyone
   * holding an issued ID can continue it.
   *
   * <p>The memory advisor stores the user message before the model is called, so a conversation
   * exists from its first turn onwards even if that turn then fails. Its ID is only returned with a
   * successful answer, though: a client whose first turn failed has no ID and starts again.
   *
   * @throws ConversationNotFoundException if the ID is not a canonical UUID or has no history in
   *     chat memory
   */
  private String resolveConversationId(@Nullable String requested) {
    if (requested == null || requested.isBlank()) {
      return UUID.randomUUID().toString();
    }
    if (!ISSUED_ID.matcher(requested).matches() || chatMemory.get(requested).isEmpty()) {
      throw new ConversationNotFoundException();
    }
    return requested;
  }

  /**
   * Extracts the generated text from a chat client response.
   *
   * @return the answer, or an empty string if the model produced no result
   */
  private String extractAnswer(ChatClientResponse chatClientResponse) {
    ChatResponse chatResponse = chatClientResponse.chatResponse();
    if (chatResponse == null || chatResponse.getResult() == null) {
      log.warn("RAG chat response contained no result");
      return "";
    }
    String text = chatResponse.getResult().getOutput().getText();
    return text != null ? text : "";
  }

  /**
   * Extracts the IDs of the documents the retrieval advisor placed in the prompt context.
   *
   * <p>{@link RetrievalAugmentationAdvisor} publishes the retrieved documents under {@link
   * RetrievalAugmentationAdvisor#DOCUMENT_CONTEXT}. The list is absent when no retrieval ran, and
   * empty when retrieval found nothing.
   *
   * @return the source document IDs in retrieval order; never null
   */
  private List<String> extractSources(ChatClientResponse chatClientResponse) {
    Object retrieved =
        chatClientResponse.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);
    if (!(retrieved instanceof List<?> documents)) {
      return List.of();
    }
    return documents.stream()
        .filter(Document.class::isInstance)
        .map(document -> ((Document) document).getId())
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  // ============== Helper Methods ==============

  /**
   * Validates search input parameters.
   *
   * @param collection the collection name
   * @param freeTextQuery the search query
   * @throws IllegalArgumentException if validation fails
   */
  private void validateSearchInputs(String collection, String freeTextQuery) {
    if (collection == null || collection.trim().isEmpty()) {
      throw new IllegalArgumentException("Collection name cannot be null or blank");
    }
    if (freeTextQuery == null || freeTextQuery.trim().isEmpty()) {
      throw new IllegalArgumentException("Query cannot be null or blank");
    }
  }

  /**
   * Builds a user message for Claude AI by combining the query with field schema information.
   *
   * @param freeTextQuery the user's search query
   * @param collection the collection name to fetch field information from
   * @return formatted user message string
   */
  private String buildQueryUserMessage(String freeTextQuery, String collection) {
    List<FieldInfo> fields = searchRepository.getFieldsWithSchema(collection);
    return String.format(
        """
                The free text query is: %s
                The available fields with their types are: %s
                """,
        freeTextQuery, fields);
  }

  /**
   * Generates a structured query using Claude AI.
   *
   * @param systemPrompt the system prompt resource to use
   * @param userMessage the user message containing query and field information
   * @return the AI-generated query response
   */
  private QueryGenerationResponse generateQueryWithAI(Resource systemPrompt, String userMessage) {
    QueryGenerationResponse response =
        chatClient
            .prompt()
            .system(systemPrompt)
            .user(userMessage)
            // Constrain the reply to the response schema. Without this the model sometimes
            // answers, then "corrects" itself in the same text ("Wait, I must produce only
            // valid JSON..."), and parsing that prose-laden text fails with a 500.
            .advisors(AdvisorParams.ENABLE_NATIVE_STRUCTURED_OUTPUT)
            .call()
            .entity(QueryGenerationResponse.class);

    Objects.requireNonNull(response, "AI did not return a query generation response");
    log.debug("Query generation response: {}", response);
    return response;
  }

  /**
   * Builds a filter expression from a list of filter queries.
   *
   * @param filterQueries list of filter query strings
   * @return combined filter expression or null if no filters
   */
  private @Nullable String buildFilterExpression(@Nullable List<String> filterQueries) {
    if (filterQueries != null && !filterQueries.isEmpty()) {
      return String.join(" AND ", filterQueries);
    }
    return null;
  }

  /**
   * Converts Spring AI Documents to SearchResponse format.
   *
   * <p>This method transforms the VectorStore search results into the API response format, handling
   * metadata extraction and optional field filtering.
   *
   * @param documents the Spring AI Documents from VectorStore search
   * @param fieldsCsv optional comma-separated list of fields to include (null = all fields)
   * @return SearchResponse with converted documents
   */
  private SearchResponse toSearchResponse(List<Document> documents, @Nullable String fieldsCsv) {
    // Parse requested fields if provided
    @Nullable List<String> requestedFields = null;
    if (fieldsCsv != null && !fieldsCsv.isBlank()) {
      // Trim like the hybrid path does, so "content, year" also selects "year".
      requestedFields =
          Arrays.stream(fieldsCsv.split(",")).map(String::trim).filter(f -> !f.isEmpty()).toList();
    }
    final List<String> fieldsToInclude = requestedFields;

    List<Map<String, Object>> documentMaps =
        documents.stream()
            .map(
                doc -> {
                  Map<String, Object> docMap = new HashMap<>();

                  // Always include id
                  if (doc.getId() != null) {
                    docMap.put("id", doc.getId());
                  }

                  // Include content if requested or no filter specified
                  if (fieldsToInclude == null || fieldsToInclude.contains("content")) {
                    if (doc.getText() != null) {
                      docMap.put("content", doc.getText());
                    }
                  }

                  // Include metadata fields
                  if (doc.getMetadata() != null) {
                    doc.getMetadata()
                        .forEach(
                            (key, value) -> {
                              // Skip the embedding field - it's internal
                              if ("embedding".equals(key)) {
                                return;
                              }

                              // Strip metadata_ prefix if present (for consistency with previous
                              // API)
                              String outputKey =
                                  key.startsWith("metadata_")
                                      ? key.substring("metadata_".length())
                                      : key;

                              // Include if no filter or field is in filter list
                              if (fieldsToInclude == null
                                  || fieldsToInclude.contains(outputKey)
                                  || fieldsToInclude.contains(key)) {
                                // Handle type conversions (e.g., Long to Integer for year)
                                if ("year".equals(outputKey) && value instanceof Long year) {
                                  docMap.put(outputKey, year.intValue());
                                } else {
                                  docMap.put(outputKey, value);
                                }
                              }
                            });
                  }

                  return docMap;
                })
            .toList();

    return new SearchResponse(documentMaps, Map.of());
  }
}
