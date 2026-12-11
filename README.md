# AI Task Ticket Classifier

A Spring Boot 4 (Kotlin) service. `POST /api/classify` sends a support ticket to a **local** Ollama model and returns one topic:
`billing`, `account_access`, `technical_issue`, or `needs_review` (no clear primary topic).

```
curl -X POST http://127.0.0.1:8080/api/classify \
  -H 'Content-Type: application/json' -d '{"text":"I was billed twice"}'
{"topic":"billing"}
```

| Status | Meaning |
|--------|---------|
| 200 | `{"topic": "..."}` |
| 400 / 405 / 411 / 413 / 415 | Missing or blank `text`, invalid JSON, wrong method, no Content-Length, body over 16 KB, or wrong Content-Type |
| 502 | Model returned an HTTP error, invalid JSON, or an unknown label |
| 503 | Ollama not reachable |
| 504 | Model timed out |

Error bodies are `{"error":"..."}` and never include ticket text.

## Layout

- `src/main/kotlin/org/laa/classify`: Spring Boot entry point
- `src/main/kotlin/org/laa/classify`: the endpoint, error mapping, and body-size filter
- `src/main/kotlin/org/laa/classify`: the model client bean (`/api/chat`, temperature 0, JSON-schema-constrained output)
- `src/main/resources/application.properties`: server and `ollama.*` settings
- `src/main/resources/classify-prompt.txt`: the system prompt and few-shot examples
- `src/test/resources/eval/tickets.jsonl`: 20 labelled synthetic tickets for evaluation (not used as prompt examples)

## Run locally

Requirements: JDK 17+, Maven 3.9+, and [Ollama](https://ollama.com).

```
ollama serve                    # in its own terminal
ollama pull qwen2.5:1.5b        # first time only
mvn spring-boot:run             # serves http://127.0.0.1:8080
```

Configure with environment variables (mapped in `application.properties`):

| Variable | Default |
|----------|---------|
| `OLLAMA_URL` | `http://127.0.0.1:11434` (must resolve to loopback, or startup fails) |
| `OLLAMA_MODEL` | `qwen2.5:1.5b` |
| `OLLAMA_TIMEOUT_SECONDS` | `60` |

`mvn package` builds an executable jar: `java -jar target/Kotlin-1.0-SNAPSHOT.jar`.

## Privacy

- Ticket text is held in memory only for the request. It is not stored, logged, or echoed in errors, and responses send `Cache-Control: no-store`.
- Request-parsing errors are handled in `ClassifyErrorHandler`, so Spring's default resolver never logs parser messages that could quote the body.
- The server binds to `127.0.0.1` by default (`server.address`).
- The client accepts only a loopback Ollama URL and bypasses system proxies.
- Ollama does not log prompts unless you run it with `OLLAMA_DEBUG=1`, so leave that unset.

## Tests and evaluation

```
mvn test                        # @SpringBootTest against a stub Ollama (no model needed)
mvn -q test-compile exec:java   # prompt evaluation, needs a running Ollama
```

The evaluation sends all 20 tickets through `OllamaClient`, the same client the service uses. It fails if any eval ticket appears in the prompt, then prints per-topic precision, recall, and F1, followed by a confusion matrix.

Result with `qwen2.5:1.5b` (prompt v1):

```
topic            precision  recall     f1  support
billing               0.67    0.80   0.73        5
account_access        0.71    1.00   0.83        5
technical_issue       1.00    1.00   1.00        5
needs_review          1.00    0.40   0.57        5
accuracy: 16/20, model errors: 0
```

Misses: `b2` (changing the card on file was labelled account_access), and `n2`, `n3`, and `n4`. Those three should be `needs_review`: a vague account complaint, a GDPR deletion request, and a billing plus login question. The model forced each into a single topic.

The small model under-uses `needs_review`. A larger local model (`OLLAMA_MODEL=qwen2.5:7b`) is likely to help. Twenty tickets give only a rough estimate. If you change the prompt to fix these misses, write new held-out tickets before re-measuring, because these 20 would no longer be unseen.
