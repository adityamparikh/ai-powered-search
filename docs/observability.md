# Observability

What the running application emits, where it goes, and how to query it from a shell, which is
how an agent reads it. Routed from CLAUDE.md. Dashboard descriptions are in
[grafana/README.md](../grafana/README.md).

## What is emitted

- **Metrics and traces over OTLP** to `${OTEL_EXPORTER_OTLP_ENDPOINT:http://localhost:4318}`
  (`management.otlp.*` in `application.properties`), every 10 s for metrics, one request in ten
  traced by default (`TRACING_SAMPLING_PROBABILITY`, 0.1; the `local` profile traces every request).
  Logs go to the console only; see [Logging and Tracing](#logging-and-tracing).
- Micrometer observations for HTTP requests (`http_server_requests_seconds_*`), the Spring AI chat
  and embedding clients, and `SolrVectorStore` (it extends `AbstractObservationVectorStore`).
- `PromptCacheMetricsAdvisor` logs a `[Prompt Caching]` line per Claude call with cache reads and
  writes; the RAG post-processors log `WARN` when they degrade (rewrite failed, passage not judged,
  rerank fell back to RRF order).
- `GET http://localhost:8080/actuator/health` for liveness.

The service name, and so the Prometheus `job` label and the Loki `service_name` label, is
`spring.application.name` = `ai-powered-search`.

## Logging and Tracing

The default profile keeps questions, prompts, retrieved passages and answers out of the logs. Logs
go to the console only: `management.otlp.logging.endpoint` is set, but there is no OpenTelemetry
Logback appender, so no log records are exported over OTLP. Metrics and traces are exported.

- **Levels.** The root level is INFO. `org.springframework.ai.anthropic.AnthropicChatModel` is
  ERROR, because its WARNs quote the whole prompt (an empty response) or content blocks.
- **What INFO and above logs.** Counts, document IDs, collection names, which RAG post-processors
  are active, prompt-cache token counts, and failures. A failure that could quote content is logged
  by exception type: the reranker's parse error can quote the model's reply. A Solr failure is
  logged by exception type and Solr error code (`SolrErrors.describe`), because Solr's messages
  quote the query, the filters and document field values. The full exception is at DEBUG, and a
  failed keyword search throws an exception with neither the message nor the cause, because the
  servlet container logs an unhandled exception's whole cause chain at ERROR. The full inventory
  belongs in the data-flow note (#79).
- **Tracing.** `TRACING_SAMPLING_PROBABILITY` sets the fraction of requests traced (default 0.1).
  `spring.ai.chat.observations.log-prompt`/`log-completion` and
  `spring.ai.vectorstore.observations.log-query-response` are pinned to false. The `ChatClient`s are
  built without an `ObservationRegistry`, so they record no observations.
- **Vector store spans.** `VectorStoreConfig` and `VectorStoreFactory` build their stores with
  `ContentFreeVectorStoreObservationConvention`, which drops the query text and filter from spans.
  Today no request-path store records observations at all: the `VectorStoreFactory` stores that
  serve semantic search and indexing have no registry, and nothing on a request path uses the
  `VectorStore` bean.
- **Verbose logs: the `local` profile.** Run `./gradlew bootRun --args='--spring.profiles.active=local'`
  or set `SPRING_PROFILES_ACTIVE=local`. `application-local.properties` sets
  `org.springframework.ai.chat.client.advisor` and `dev.aparikh.aipoweredsearch` to DEBUG, so
  `SimpleLoggerAdvisor` logs every full prompt (history and passages included) and response, and
  the services log the raw query and question. It puts `AnthropicChatModel` back to WARN and traces
  every request. Use it only on a developer's machine, never on a shared or deployed environment.
- **Tests.** `ContentLoggingTest` drives a RAG turn and a search through the real advisor chain
  with a stub chat model, and fails if a question, passage or answer marker reaches the console
  under the default profile. It does not see framework loggers or Solr failures.
  `SolrErrorLoggingTest` covers the Solr failure paths in `SearchRepository` and `IndexService`.

## Where it goes: the `lgtm` service

`docker compose up -d` starts `grafana/otel-lgtm` with Grafana, Prometheus, Loki and Tempo. No
login is needed locally (the image enables anonymous admin access; the admin user is
`admin`/`admin`).

| Service | URL | Query from a shell |
|---|---|---|
| Grafana | http://localhost:3000 | `curl -s localhost:3000/api/search?type=dash-db` lists dashboards |
| Prometheus | http://localhost:9090 | `curl -s 'localhost:9090/api/v1/query' --data-urlencode 'query=sum(rate(http_server_requests_seconds_count{job="ai-powered-search"}[5m])) by (uri,status)'` |
| Loki | http://localhost:3100 | `curl -s -G localhost:3100/loki/api/v1/query_range --data-urlencode 'query={service_name="ai-powered-search"} \|= "WARN"' --data-urlencode 'limit=50'` |
| Tempo | http://localhost:3200 | `curl -s 'localhost:3200/api/search?tags=service.name%3Dai-powered-search&limit=20'`, then `curl -s localhost:3200/api/traces/<traceID>` |
| OTLP in | localhost:4317 (gRPC), localhost:4318 (HTTP) | where the app sends everything |

Useful Prometheus queries (the same ones the dashboards plot):

```promql
# p95 latency per endpoint
histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket{job="ai-powered-search",uri=~"/api/[^/]+/.*"}[5m])) by (le, uri))
# 5xx ratio
sum(rate(http_server_requests_seconds_count{job="ai-powered-search",status=~"5.."}[5m]))
  / sum(rate(http_server_requests_seconds_count{job="ai-powered-search"}[5m]))
```

The `uri` label is the request mapping pattern, whose version segment may be `{version}` rather
than `v1`, so the dashboards and the alert match it with `uri=~"/api/[^/]+/..."`. Latency quantiles need bucketed histograms:
`management.metrics.distribution.percentiles-histogram.http.server.requests=true` in
`application.properties`. Without it the OTLP histogram has no buckets.

List metric names when a query returns nothing (names differ between OTLP and the Prometheus
registry): `curl -s localhost:9090/api/v1/label/__name__/values | tr ',' '\n' | grep -i <word>`.

## Alerts

`grafana/provisioning/alerting/ai-powered-search.yaml` provisions two rules into the `lgtm`
service, folder `ai-powered-search`:

| Rule | Fires when |
|---|---|
| `ai-search-http-5xx-ratio` | more than 5% of requests return 5xx for 5 minutes |
| `ai-search-ask-p95-latency` | `POST /api/v1/search/ask` p95 latency is above 10 s for 10 minutes |

```bash
curl -s localhost:3000/api/v1/provisioning/alert-rules          # the rules as provisioned
curl -s localhost:3000/api/prometheus/grafana/api/v1/alerts      # what is firing now
```

No contact point is configured, so alerts show in Grafana and through the API but notify no one.
Add one under `grafana/provisioning/alerting/` when the app runs somewhere a person should be
paged. `GrafanaLgtmIntegrationTest` provisions the rules file into a real LGTM container and fails
if Grafana does not load both rules.
