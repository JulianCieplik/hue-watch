# Tailored Self-Evaluation Answers — Hue Watch

Use these concise answers when reviewing the 5 sections in [initial.txt](initial.txt) in the context of **Hue Watch**:

## Section 1: RAG Architecture
- **Core Workflow in Hue Watch:** User speaks a mood prompt (or selects a semantic query) -> FastAPI retrieves relevant saved/curated mood records (`title`, `prompt_transcript`, `palette_hex_json`, `light_assignments_json`) and the user's active `COUCH`/`BED` room map from PostgreSQL + `pgvector` -> passes retrieved context + prompt to `gemini-2.5-flash` -> returns structured JSON applied to Hue bulbs and saved back to Postgres.
- **Why RAG Instead of Pre-Trained LLM Alone:** A pre-trained model doesn't know *your* physical bulb IDs, bulb types (Color Gamut vs. White Ambiance vs. dimming-only), room coordinates `(u_x, w_y)`, or your personal saved favorites (e.g., matching `"cozy autumn"` to your preferred warm palette).
- **Naive vs. Advanced/Modular RAG:** Naive RAG embeds text and injects top-$k$ rows directly; Hue Watch uses **hybrid/modular retrieval** (filtering first by `user_id` and `anchor_profile` `COUCH`/`BED` in SQL, then ranking by `pgvector` cosine similarity) and validates outputs deterministically (gamut clamping, `min_dim_level`).
- **Evaluation & Debugging:** Log retrieval precision/recall against curated seed queries, track JSON schema pass rate, check color-gamut fallback rates, and inspect retrieved mood rows when generated palettes drift off-theme.

## Section 2: Vector Databases (`PostgreSQL + pgvector`)
- **Relational vs. Vector:** Standard relational columns handle exact lookups (`WHERE user_id = ... AND profile_name = 'BED'`); `pgvector` stores dense embeddings (`vector(768)`) to find semantically similar moods even when wording differs (e.g., *"nordic summer party"* matching *"Midsummer in Sweden"*).
- **Embedding Generation:** `gemini-embedding-001` converts `"title + prompt_transcript + mood tags"` into a `768`-dimensional vector using Matryoshka truncation (`output_dimensionality=768`, down from its native 3072 dimensions).
- **Indexing (`HNSW` vs. `IVF` vs. `Flat`):** `Flat` (exact scan) is fine for <1,000 personal moods; **HNSW** gives fast sub-millisecond Approximate Nearest Neighbor (ANN) recall as the shared/curated catalog grows, at slightly higher RAM usage than `IVFFlat` (and requires no separate training step).
- **Why `pgvector` for Hue Watch:** Keeps relational bulb topology, user profiles, event logs, and vector search inside **one ACID PostgreSQL database** rather than running a separate Pinecone/Qdrant service.
- **Embedding Drift & Hybrid Search:** Store `embedding_model` + `embedding_dim` metadata so switching models triggers an offline re-embed job over `moods`; combine SQL `WHERE` filters (profile, favorites, bulb capability) with `<=>` cosine distance ordering.

## Section 3: Model Configuration & Parameters (`gemini-2.5-flash`)
- **Temperature:** Moderate-low (`0.4–0.6`) balances creative palette variety (flowers, birch greens, warm golden sunlight for *"Midsummer in Sweden"*) without erratic light colors; near `0.0` is used if reproducible deterministic fixtures are needed in tests.
- **Structured Output (`response_schema`) & `max_output_tokens`:** Bounding output tokens and enforcing a strict Pydantic JSON schema guarantees the watch always gets `{ transcript, title, palette_hex, assignments }` rather than prose.
- **Thinking Budget (`thinking_budget`):** `gemini-2.5-flash` defaults to dynamic internal reasoning. Making `GEMINI_THINKING_BUDGET` configurable (`0` for fastest response or a small cap) prevents unnecessary reasoning latency while still letting complex multi-area prompts produce coherent lighting harmonies. Because generated scenes are persisted in PostgreSQL and reselected directly later, generation doesn't need to be re-invoked on every light adjustment.
- **Top-P / Top-K / Penalties & Hallucination Control:** Rely primarily on `temperature` + strict JSON schema enums (valid `hue_light_id` / `area_tag` values injected from Postgres) rather than tweaking both Top-P and frequency penalties simultaneously, and clamp any invalid hex/brightness deterministically on the server.

## Section 4: Context Management
- **Context Window & Prompt Budget:** Keep prompts lean and structured: only send the active `anchor_profile` (`COUCH` or `BED`), compact `(display_name, area_tag, u_x, w_y, capability_type)` bulb summaries, and top 3–5 retrieved example moods—not the entire database history.
- **Cost, Latency & "Lost in the Middle":** Short, schema-constrained contexts keep inference fast and inexpensive and ensure bulb IDs/area constraints at the top/bottom of the prompt aren't ignored.
- **Long-Term Memory:** Persisted `moods` and `mood_events` in PostgreSQL act as durable cross-session memory beyond a single LLM call.

## Section 5: Model Differentiation
- **Why `gemini-2.5-flash` + `gemini-embedding-001`:** Native multimodal audio-to-structured-JSON support lets a single fast API call transcribe Watch 7 voice recordings and generate the lighting scene JSON without chaining separate Whisper + chat endpoints, while `gemini-embedding-001` provides compatible Matryoshka embeddings in the same SDK (`google-genai`).
- **Proprietary vs. Open-Source Trade-offs:** Proprietary Gemini Flash avoids local GPU VRAM demands and delivers strong structured audio parsing out of the box; open-weights models (e.g., Llama 3 / Mistral, optionally quantized `INT4`/`GGUF`) could run locally on a home server for 100% offline privacy at the expense of separate STT tooling (e.g., Whisper) and local hardware requirements.
- **Benchmarking Criteria:** End-to-end audio-to-JSON latency, strict JSON schema adherence, aesthetic coherence of multi-bulb palettes, and API cost per scene generation.
