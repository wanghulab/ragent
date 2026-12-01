# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Test Commands

```bash
# Build entire project (skip tests for speed)
./mvnw clean install -DskipTests

# Build a specific module
./mvnw clean install -pl bootstrap -DskipTests

# Run all tests
./mvnw test

# Run tests in a specific module
./mvnw test -pl bootstrap

# Run a single test class
./mvnw test -pl bootstrap -Dtest=RagentCoreApplicationTests

# Run a single test method
./mvnw test -pl bootstrap -Dtest=ChunkPackerTest#testMethodName

# Code format check (Spotless)
./mvnw spotless:check

# Apply code formatting
./mvnw spotless:apply

# Frontend dev server
cd frontend && npm run dev

# Frontend build
cd frontend && npm run build
```

## Project Architecture

Ragent AI is an enterprise-grade Agentic RAG platform. Multi-module Maven project (Java 17, Spring Boot 3.5.7).

### Maven Modules (dependency order)

```
framework  ←  infra-ai  ←  bootstrap
                              ↑
                          mcp-server (independent)
```

- **framework** — Cross-cutting infrastructure: exception hierarchy, distributed ID (Snowflake), trace context (`RagTraceContext`, `UserContext` with TTL thread-local), SSE emitter (`SseEmitterSender`), idempotency annotations, unified response envelope, RocketMQ producer wrapper, MyBatis-Plus auto-fill
- **infra-ai** — AI model abstraction: `ChatClient` interface with providers (BaiLian, AIHubMix, SiliconFlow, Ollama), `EmbeddingClient`, `RerankClient`, `RoutingLLMService` (priority-tier routing), `ModelHealthStore` (3-state circuit breaker CLOSED/OPEN/HALF_OPEN), `LlmFirstPacketProbe` (first-packet probe for seamless failover), `ProbeStreamBridge`, `TokenCounterService`
- **bootstrap** — Business logic, all controllers/services/DAOs. Core RAG pipeline, knowledge base management, ingestion pipeline, intent tree, admin APIs, user auth
- **mcp-server** — Standalone MCP tool server (port 9099). Executors for weather, ticket, sales, YouCom search

### RAG Chat Pipeline (`StreamChatPipeline`)

The streaming chat flow in `bootstrap/src/main/java/com/nageoffer/ai/ragent/rag/service/pipeline/`:

```
Memory load → Query rewrite → Intent resolution → Ambiguity guidance
    → System response (greeting/MCP) or Retrieval → Prompt assembly → Streaming LLM output
```

Key orchestrator: `RAGChatServiceImpl` → `StreamChatPipeline`.
Streaming handled via SSE with `StreamChatEventHandler` and `StreamCallbackFactory`.

### Retrieval System

Multi-channel parallel retrieval with post-processing pipeline:

- **Channels** (SPI: `SearchChannel`): Vector (`VectorSearchChannel`), Keyword (`KeywordSearchChannel`), Graph (`GraphSearchChannel`), Web (`WebSearchChannel`)
- **Post-processors** (SPI: `SearchResultPostProcessor`): `DeduplicationPostProcessor` → `FusionPostProcessor` (RRF fusion) → `RerankPostProcessor` → `MetadataEnrichmentPostProcessor`
- **Vector stores**: Milvus or PostgreSQL+pgvector, with `VectorRetrieverService` implementations per backend
- **Decorator pattern**: `GraphSyncingVectorStoreService` / `KeywordSyncingVectorStoreService` wrap writes for cross-store sync

### Model Routing & Failover

- `RoutingLLMService` selects model by priority tier (`Tier` enum)
- `ModelHealthStore` maintains per-model circuit breaker state
- `LlmFirstPacketProbe` wraps streaming calls; on timeout/failure, `ProbeStreamBridge` switches to next candidate transparently
- `ModelSelector` picks the best healthy model from candidate list

### Ingestion Pipeline

Document processing DAG with pluggable nodes (SPI: `IngestionNode`):

```
FetcherNode → ParserNode → ChunkerNode → EnhancerNode → EnricherNode → IndexerNode
```

- Each node is configurable, conditionally executable, logs independently
- `IngestionEngine` orchestrates node execution per pipeline definition
- Supported fetchers: HTTP URL, Feishu document
- Parsers: Tika (PDF/DOCX/PPT/HTML), Markdown (CommonMark AST), CSV, Excel, Image (MinerU for complex PDFs)
- Chunking: Block-aware (heading/code/table/list/image), Fixed-size, Structure-aware

### Intent Recognition

- Tree-structured multi-level intent classification (`IntentResolver` → `IntentClassifier`)
- `DefaultIntentClassifier` uses LLM; confidence scoring via `NodeScoreFilters`
- `IntentGuidanceService` handles ambiguity by asking clarifying questions
- `IntentTreeFactory` builds intent tree from DB config; `IntentNodeRegistry` for node caching

### Extension Points (SPI)

Implement these interfaces in bootstrap; auto-discovered as Spring beans:

| Interface | Purpose | Location |
|---|---|---|
| `SearchChannel` | New retrieval channel | `rag/core/retrieval/channel/` |
| `SearchResultPostProcessor` | New post-processing step | `rag/core/retrieval/postprocessor/` |
| `McpToolExecutor` | Register MCP tool | `rag/core/mcp/` |
| `IngestionNode` | New ingestion pipeline node | `ingestion/node/` |
| `ChatClient` | New model provider | `infra-ai` module |

### Distributed Rate Limiting

`FairDistributedRateLimiter` — Redisson `RScoredSortedSet` queue + Lua atomic dequeue + `RPermitExpirableSemaphore` (auto-expiring leases prevent deadlock) + `RTopic` cross-instance Pub/Sub + local `PollNotifier` coalescing. SSE-pushes queue position to client.

### Threading

10 specialized thread pools (`ThreadPoolExecutorConfig`) all wrapped with `TtlExecutors` for context propagation: MCP batch, RAG context assembly, multi-channel retrieval, internal retrieval, intent classification, memory summary, model streaming, SSE entry, chunking, memory loading.

### Database

PostgreSQL with pgvector. 20+ tables across domains: user, conversation/message/summary, knowledge_base/document/chunk, intent_node, rag_trace_run/node, ingestion_pipeline/task/node, message_feedback, sample_question, query_term_mapping, etc. Schema: `resources/database/schema_pg.sql`.

### Frontend (React 18 + TypeScript + Vite)

```
frontend/src/
├── pages/          # LoginPage, ChatPage, DocPreviewPage, admin/*
├── components/     # chat/, admin/, layout/, session/, document/, ui/ (shadcn)
├── services/       # api.ts (axios instance), domain-specific services
├── stores/         # authStore, chatStore, themeStore (Zustand)
├── hooks/          # useAuth, useChat, useStreamResponse
├── types/          # TypeScript type definitions
├── router.tsx      # React Router v6 (auth guards, admin routes)
└── styles/         # Tailwind CSS
```

Admin pages: Dashboard, Knowledge Base (list/documents/chunks), Knowledge Graph, Intent Tree, Ingestion Pipeline, Traces, Settings, Sample Questions, Query Term Mapping, Users, Change Logs.

### Infrastructure (Docker Compose)

- `resources/docker/milvus-stack-2.6.6.compose.yaml`
- `resources/docker/rocketmq-stack-5.2.0.compose.yaml`
- `resources/docker/graphrag/` — LightRAG stack
- `resources/docker/lightweight/` — lightweight setup

### Key Configuration

Backend config: `bootstrap/src/main/resources/application.yaml`
- Server port: 9090, context-path: `/api/ragent`
- PostgreSQL, Redis, RocketMQ, Milvus endpoints
- `rag.*` namespace for all RAG settings (search channels, rate limits, memory, MCP, etc.)
- Vector store type: pg (default) or milvus
- Storage type: s3 (minio/rustfs) or oss
- Keywords search: none or es
- Graph: none or lightrag

<!-- gitnexus:start -->
# GitNexus — Code Intelligence

This project is indexed by GitNexus as **ragent** (8267 symbols, 19226 relationships, 300 execution flows). Use the GitNexus MCP tools to understand code, assess impact, and navigate safely.

> Index stale? Run `node .gitnexus/run.cjs analyze` from the project root — it auto-selects an available runner. No `.gitnexus/run.cjs` yet? `npx gitnexus analyze` (npm 11 crash → `npm i -g gitnexus`; #1939).

## Always Do

- **MUST run impact analysis before editing any symbol.** Before modifying a function, class, or method, run `impact({target: "symbolName", direction: "upstream"})` and report the blast radius (direct callers, affected processes, risk level) to the user.
- **MUST run `detect_changes()` before committing** to verify your changes only affect expected symbols and execution flows. For regression review, compare against the default branch: `detect_changes({scope: "compare", base_ref: "main"})`.
- **MUST warn the user** if impact analysis returns HIGH or CRITICAL risk before proceeding with edits.
- When exploring unfamiliar code, use `query({query: "concept"})` to find execution flows instead of grepping. It returns process-grouped results ranked by relevance.
- When you need full context on a specific symbol — callers, callees, which execution flows it participates in — use `context({name: "symbolName"})`.

## Never Do

- NEVER edit a function, class, or method without first running `impact` on it.
- NEVER ignore HIGH or CRITICAL risk warnings from impact analysis.
- NEVER rename symbols with find-and-replace — use `rename` which understands the call graph.
- NEVER commit changes without running `detect_changes()` to check affected scope.

## Resources

| Resource | Use for |
|----------|---------|
| `gitnexus://repo/ragent/context` | Codebase overview, check index freshness |
| `gitnexus://repo/ragent/clusters` | All functional areas |
| `gitnexus://repo/ragent/processes` | All execution flows |
| `gitnexus://repo/ragent/process/{name}` | Step-by-step execution trace |

## CLI

| Task | Read this skill file |
|------|---------------------|
| Understand architecture / "How does X work?" | `.claude/skills/gitnexus/gitnexus-exploring/SKILL.md` |
| Blast radius / "What breaks if I change X?" | `.claude/skills/gitnexus/gitnexus-impact-analysis/SKILL.md` |
| Trace bugs / "Why is X failing?" | `.claude/skills/gitnexus/gitnexus-debugging/SKILL.md` |
| Rename / extract / split / refactor | `.claude/skills/gitnexus/gitnexus-refactoring/SKILL.md` |
| Tools, resources, schema reference | `.claude/skills/gitnexus/gitnexus-guide/SKILL.md` |
| Index, status, clean, wiki CLI commands | `.claude/skills/gitnexus/gitnexus-cli/SKILL.md` |

<!-- gitnexus:end -->
