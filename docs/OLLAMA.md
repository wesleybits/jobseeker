# Ollama Integration Design of Record

Status: **Design complete, not yet implemented**
Last updated: **2026-12-26**
Owner: wesle

The Ollama REST API is documented at `docs/apis/ollama/openapi.yaml`; it is the
reference for every request and response shape in this document. This document
is the design of record for the `ollama` module, which lives at `ollama/src`
and is a dependency-light library (`upickle` is its only dependency) that other
projects may consume. Jobseeker itself will depend on this module rather than
reimplementing any of it.

---

## 1. Scope

Cover the native Ollama API surface (`/api/*`) and the OpenAI-compatible
`/v1/*` endpoints as documented in the spec. Coverage policy:

| Endpoint group | Policy | Rationale |
|---|---|---|
| Generation (`/api/generate`, `/api/chat`, `/v1/chat/completions`, `/v1/completions`, `/v1/responses`) | Full client methods, streaming included | The pipeline's core need |
| Decisions (`/v1/systemone`) | Full client method | `tev1` scoring, `docs/MVP.md` section 7 |
| Embeddings (`/api/embed`, `/v1/embeddings`) | Full client methods | Future vector work; cheap to provide |
| Model management (`/api/tags`, `/api/ps`, `/api/show`, `/api/create`, `/api/copy`, `/api/pull`, `/api/push`, `/api/delete`, `/v1/models*`) | Full client methods, streaming progress exposed | Operational tooling |
| Anthropic-compatible (`/v1/messages`) | Full client method, streaming included | The module is standalone; other projects may want it |
| Audio (`/v1/audio/speech`, `/v1/audio/transcriptions`, `/v1/audio/translations`) | Speech and transcription covered; the multipart upload codec is deferred to an explicit ask | Jobseeker does not need audio; included because the module is publishable |
| Cloud web tools (`/api/web_search`, `/api/web_fetch`) and billing (`/api/usage`, `/api/balance`) | Schema-only, for now (section 6) | Cloud-only, requires auth; no local consumer today. The models exist so codecs and tests are authored up front, but no client methods ship until asked |

Everything in the spec gets a schema in `ollama/src/schemas/`; endpoint
coverage beyond the schema-only row is governed by section 6.

Out of scope: Ollama Cloud is reachable through the same client methods by
configuring `baseUrl` (section 4) and `apiKey` (section 5). The client does not
grow cloud-specific behavior.

## 2. Module layout

`build.mill` already declares the module; it needs one addition — `mvnDeps`
gains `com.lihaoyi::upickle:4.4.3` (done on 2026-12-26). HTTP is JDK
`java.net.http`, so no HTTP dependency is introduced.

| File | Contents |
|---|---|
| `ollama/src/Config.scala` | `Config` and `Auth` (section 5) |
| `ollama/src/Ollama.scala` | The client (section 6), `OllamaError`, NDJSON helpers |
| `ollama/src/schemas/` | One file per schema family, packages `ollama.schemas.native`, `ollama.schemas.openai`, `ollama.schemas.anthropic`, `ollama.schemas.cloud` |

Source layout note: the module uses `src/` as its source root (matching the
`jobseeker` module's existing convention), with schema families as sub-packages
of `schemas`. The file names mirror the schema groupings below so the mapping
is one-to-one with the spec's `components/schemas`.

## 3. Schemas (`ollama/src/schemas/`)

All wire-facing types are uPickle codecs (`Reads`/`Writes`) on case classes.
Codec conventions:

- **Wire naming is snake_case**; model field names are camelCase, renamed via
  `@field` annotations. Codec naming style is set once per family, not per
  field where possible.
- **Required fields are plain members; optional fields are `Option[...] = None`.**
  Required means the spec marks the field required on the wire. `Option[...]`
  only handles fields that can come through as `null`, and the default value
  `= None` specifies that we want `None` if the field isn't defined.
- **Ollama's wire shape asymmetries are encoded in the types, not tolerated at
  the edges:**
  - `ModelOptions.stop` and the OpenAI request `stop` fields are
    `oneOf(string | string[])`. Model as `Vector[String]` with a
    codec that accepts both forms on read and writes the canonical form. `null`
    and undefined must result as a empty vector.
  - `GenerateRequest.format` / `ChatRequest.format` are `oneOf("json" | object)`.
    Model as `Option[Format]` where `Format` is a sealed ADT (`Format.Json` |
    `Format.Schema(ujson.Value)`), writing `"json"` for the former.
  - `ThinkValue` is `oneOf(boolean | string | null)`; model as
    `Option[ThinkValue]` where `ThinkValue` is a sealed ADT (`ThinkValue.On`,
    `ThinkValue.Off`, `ThinkValue.Level(String)`, `ThinkValue.ModelDefault`).
    `null` and absence both map to `None`-ish semantics; the codec round-trips.
  - `EmbedRequest.input` is `oneOf(string | string[])`; same
    `Vector` treatment as `stop`.
- **Untyped passthrough.** Where the spec says `type: object` with arbitrary
  properties (e.g. `ShowResponse.model_info`, `ToolCall.function.arguments`
  payloads, `SystemOneProbabilities`), the field is `ujson.Value`. The module
  does not invent schema the spec does not document.
  - We may be able to derive schemas through use and experience with the
    API. Exceptions will be documented upon discovery.

Schema families and their members (names taken from the spec's
`components/schemas`):

### 3.1 `ollama.schemas.native`

- Generation: `GenerateRequest`, `GenerateResponse`, `GenerateStreamEvent`
- Chat: `ChatRequest`, `ChatResponse`, `ChatStreamEvent`, `ChatMessage`,
  `ToolCall`, `ToolDefinition`
- Shared: `ModelOptions`, `ThinkValue`, `Thinking`
- Embeddings: `EmbedRequest`, `EmbedResponse`
- Model management: `ShowRequest`, `ShowResponse`, `ModelSummary`,
  `ListResponse`, `Ps`, `PsResponse`, `CreateRequest`, `CopyRequest`,
  `DeleteRequest`, `PullRequest`, `PushRequest`, `StatusEvent`,
  `StatusResponse`, `VersionResponse`, `Logprob`, `TokenLogprob`
- Decisions: `SystemOneRequest`, `SystemOneResponse`,
  `SystemOneContent`, `SystemOneChoiceQuestion`, `SystemOneNoulQuestion`,
  `SystemOneScoreQuestion`, `SystemOneChoiceAnswer`, `SystemOneNoulAnswer`,
  `SystemOneScoreAnswer`, `SystemOneProbabilities`, `SystemOneConfidence`
- Errors: `ErrorResponse` (`error` is a plain string)

### 3.2 `ollama.schemas.openai`

- Chat completions: `OpenAIChatCompletionRequest`,
  `OpenAIChatCompletionResponse`, `OpenAIChatContentPart`,
  `OpenAIChatToolCall`, `OpenAIGenerationFunction`
- Text completions: `OpenAITextCompletionRequest`,
  `OpenAITextCompletionResponse`
- Responses API: `OpenAIResponsesRequest`, `OpenAIResponsesResponse`,
  `OpenAIResponsesInputMessage`, `OpenAIResponsesFunctionCall`,
  `OpenAIResponsesFunctionCallOutput`
- Shared options: `OpenAIGenerationOptions`
- Models: `OpenAIModel`, `OpenAIModelList`, `OpenAIModelEndpointError`
- Embeddings: `OpenAIEmbeddingRequest`, `OpenAIEmbeddingList`
- Usage: `OpenAIGenerationUsage`
- Errors: `OpenAIGenerationError`, `OpenAIGenerationHTTPError` (the `oneOf`
  of the two error shapes — read leniently, see section 6)

### 3.3 `ollama.schemas.anthropic`

`AnthropicMessagesRequest`, `AnthropicMessagesResponse`,
`AnthropicMessagesError`, `AnthropicMessageInputBlock`

### 3.4 `ollama.schemas.cloud`

`WebSearchRequest`, `WebSearchResult`, `WebSearchResponse`,
`WebFetchRequest`, `WebFetchResponse`, `UsageResponse`, `UsageSummary`,
`UsageMetrics`, `UsageGroup`, `UsageBucket`, `BalanceResponse`,
`IncludedBalance`, `LegacyBalanceLimit`, `LegacyIncludedBalance`

Cloud schemas ship now (they are needed by the codec round-trip tests and by
any downstream project that targets Ollama Cloud), but no client methods call
the cloud endpoints until asked — section 6.

## 4. HTTP layer

The client is a single class in `ollama/src/Ollama.scala`:

```scala
final class Ollama(config: Config)(using client: HttpClient):
```

- **Transport is injected.** `java.net.http.HttpClient` is a constructor-provided
  dependency, so tests run in a fully isolated environment: a test builds a
  local `com.sun.net.httpserver.HttpServer`, points a client at it, and asserts
  against documented behavior. No network fixtures are required to run the
  suite.
- **URL construction**: request paths are appended to `config.baseUrl`
  verbatim; no re-parsing, no normalization beyond rejecting a trailing slash
  twice.
- **Auth**: when `config.auth` is defined, every request carries
  `Authorization: Bearer <key>`. The Anthropic endpoint additionally sends
  `x-api-key` when `config.anthropicApiKey` is defined and `baseUrl` is
  `https://ollama.com`. The local server requires no auth and sends no header
  when none is configured.
- **Requests are JSON bodies** except the audio multipart endpoints
  (`/v1/audio/transcriptions`, `/v1/audio/translations`), which use
  `multipart/form-data` bodies built by hand in the client.
- **Responses**: `application/json` bodies are decoded with the family codecs;
  `application/x-ndjson` and SSE bodies are surfaced as streams (section 6).

## 5. Configuration (`ollama/src/Config.scala`)

Typed case classes, per the project's configuration convention (`docs/MVP.md`
section 4 — typed Scala over HOCON; the CLI/loader question is unchanged by
this module).

```scala
case class Config(
  baseUrl: String = "http://localhost:11434",
  apiKey: Option[String] = None,          // bearer token; cloud / direct requests
  anthropicApiKey: Option[String] = None, // x-api-key; cloud Anthropic endpoint
  requestTimeout: Option[FiniteDuration] = None
)
```

Defaults match the spec's default server. `Config` is pure data; no validation
beyond rejecting a blank `baseUrl` at construction time.

## 6. Client behavior contract (`ollama/src/Ollama.scala`)

The behaviors below are the documented expectations the tests in section 8
assert against.

### 6.1 Non-streaming calls

Each endpoint gets one method, named after the spec's `operationId` where one
exists (`generate`, `chat`, `embed`, `systemone`, `list`, `ps`, `show`,
`create`, `copy`, `delete`, `pull`, `push`, `version`, `webSearch`,
`webFetch`, `usage`, `balance`, `openaiCreateChatCompletion`,
`openaiCreateCompletion`, `openaiCreateResponse`, `openaiCreateEmbedding`,
`openaiRetrieveModel`, `openaiListModels`, `anthropicCreateMessage`). The
method returns the response schema type directly.

### 6.2 Streaming

Streaming endpoints (`/api/generate`, `/api/chat` when `stream: true`; the
OpenAI and Anthropic SSE endpoints) return
`Iterator[<schema type>]` backed by the HTTP response body:

- **NDJSON** (`application/x-ndjson`): one value per line, blank lines
  skipped. Iteration decodes lazily.
- **SSE** (`text/event-stream`): `data:` lines are parsed per event;
  `data: [DONE]` (OpenAI) terminates the iterator; Anthropic events are
  discriminated on their JSON `type` member.
- Iteration reads the body as it arrives; the request is issued eagerly so a
  non-200 raises before iteration begins.

### 6.3 Errors

- A non-2xx response raises `OllamaError(statusCode: Int, body: String)`, a
  case class extending `RuntimeException`. The client does not parse error
  bodies into typed errors: the spec documents several mutually incompatible
  error shapes (`ErrorResponse` with a string `error`, the OpenAI
  `{message, type, param, code}` object, the Anthropic error envelope, and
  plain-text bodies on some cloud errors), and the caller has the raw body and
  status code to make sense of them. This keeps the client honest about
  error-shape drift without inventing a normalization layer.
- `OllamaError` lives in `Ollama.scala`, not in a schema family.

### 6.4 Cloud endpoints

No client methods for `/api/web_search`, `/api/web_fetch`, `/api/usage`,
`/api/balance` ship in the first implementation (section 1). Their schemas
ship, and the endpoint methods are additive.

### 6.5 Purity contract

Impurity is confined to `Ollama` itself: schemas are pure codecs, `Config` is
pure data. The client may throw `OllamaError` on non-2xx and on transport
failure; that is the caller's problem, consistent with `SourceAdapter.fetch`
being allowed to throw (`docs/MVP.md` section 2).

## 7. Open design questions

Deliberately left open, to be settled during implementation, not before:

1. The `score` SystemOne question's response shape — `docs/MVP.md` section 7
   marks it unverified. Confirm against a live `tev1` model when the scorer is
   built; the schema in section 3.1 encodes the request side only.
2. Whether Jobseeker's scorer consumes the native `/v1/systemone` through this
   client or via a Jobseeker-side wrapper. That is a `jobseeker` module
   concern; this module provides the transport.

## 8. Test strategy

Per `AGENTS.md`: tests run in completely isolated environments and are based
solely on documented behaviors.

- **Codec round-trip fixtures**: for every schema family, serialize and
  deserialize documented examples. The spec's inline `example:` blocks are the
  fixture source — notably the `criteria` shape asymmetry (object for `choice`,
  array for `score`) called out in `docs/MVP.md` section 7, and the
  `oneOf` unions (`stop`, `format`, `think`, `input`).
- **Client behavior**: an in-process `HttpServer` fixture serves canned
  responses per endpoint; the suite asserts request paths, methods, bodies,
  auth headers, NDJSON iteration order, SSE termination (`[DONE]`,
  `message_stop`), and `OllamaError` on non-2xx.
- Since these are tests against a required component of the current
  development toolchain, live testing against an running Ollama service
  is permitted.

## 9. Changelog

| Date | Change |
|---|---|
| 2026-12-26 | Initial design: module scope, source layout, schema families, config, client behavior contract, test strategy. `ollama` module gains `upickle` in `build.mill` |
