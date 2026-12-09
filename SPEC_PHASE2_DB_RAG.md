# VectorGlow — Phase 2 Spec: FastAPI + PostgreSQL 16 (pgvector) + Watch Mode Selector

> Watch Mode Selector UI & interaction spec: see [`SPEC_MOOD_SELECTOR_UI.md`](./SPEC_MOOD_SELECTOR_UI.md)

## 1. Locked Phase 1 Baseline (Do Not Break)
- `:wear` (Galaxy Watch 7, Wear OS 5, Kotlin + Jetpack Compose M3) controls 3 bonded Philips Hue bulbs directly via BLE.
- COUCH-only profile, locked 12 / 4 / 8 (120°) color-ring markers, 0 starter moods on watch.
- Hardware calibration (`activeAnchor`, `forearmAxis`, `profiles`) stays local on the watch in `ProfileRepository.kt`; `savedScenes` becomes a synced offline cache.
- Keep existing two-stage `gemini-4-hydrogen` (`thinkingLevel = "LOW"`) mood schema. Exact wire keys and casing MUST match `wear/src/main/java/com/vectorglow/data/model/Models.kt` 1:1 (verified as the first step of Milestone 2A):
```json
{
  "transcript": "warm cozy sunset reading",
  "title": "Sunset Reading",
  "scene_description": "Soft amber and coral tones for evening reading.",
  "palette_hex": ["#FF8C42", "#FFB563", "#3D2B56"],
  "assignments": [
    { "area": "Left", "hex": "#FF8C42", "paletteIndex": 0, "brightness": 75 }
  ]
}
```

## 2. Backend Stack & Local Ops (`backend/` — Python 3.14)
- **Framework:** FastAPI + Uvicorn (REST + Swagger `/docs`), bound to `0.0.0.0:8000` (not `127.0.0.1`) so the watch can reach it over LAN Wi-Fi.
- **Database & ORM:** PostgreSQL 16 (`pgvector/pgvector:0.8.7-pg16-trixie` via root `docker-compose.yml`), SQLAlchemy 2.0 async, `asyncpg` (fallback: `psycopg[binary]`), `pgvector` Python package, and Alembic for schema migrations.
- **AI & Embeddings:** `google-genai` SDK using `gemini-embedding-001` with `output_dimensionality=768`.
  - Document save: `task_type="RETRIEVAL_DOCUMENT"` on `"{title}. {transcript}. {scene_description}"`.
  - Voice search: `task_type="RETRIEVAL_QUERY"` on `"{transcript}"`.
  - **Normalization:** MUST L2-normalize all 768-d vectors (`v / ||v||_2`) before database insert and before query execution.
- **Seed Data:** `backend/data/seed_moods.csv` + idempotent seed script (`python -m app.seed`) using deterministic UUIDv5 IDs derived from a stable slug/title namespace so repeated runs are safe (`ON CONFLICT (id) DO NOTHING`).
- **Docker Compose & Persistence:**
  - Persist Postgres data in a named Docker volume (`vectorglow_pgdata:/var/lib/postgresql/data`).
  - Configure a `pg_isready` healthcheck on the Postgres service before starting the backend.
  - Ensure host firewall permits inbound TCP `8000` on the private home Wi-Fi profile.
- **Configuration & Access Model:**
  - Environment variables (documented in `.env.example`; real `.env` gitignored): `DATABASE_URL`, `TEST_DATABASE_URL`, `GEMINI_API_KEY`, `EMBEDDING_THRESHOLD` (initial default `0.85`), `API_HOST` (`0.0.0.0`), `API_PORT` (`8000`), and optional `API_KEY`.
  - **Trust & Privacy:** Single-user trusted LAN service (no user accounts or RBAC). Endpoints are open on LAN by default, with optional static `X-API-Key` header enforcement if `API_KEY` is set. The backend's `GEMINI_API_KEY` (used for `gemini-embedding-001`) lives in `backend/.env` and is never committed; `:wear` keeps its existing Phase 1 key solely for on-watch `gemini-4-hydrogen` generation. Voice transcripts persist in Postgres until deleted via `DELETE /api/v1/moods/{id}`; backups are handled via manual `pg_dump`.

## 3. PostgreSQL Schema & Migrations (`moods`)
Schema is managed exclusively via Alembic migrations (`alembic upgrade head`).

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE moods (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    title TEXT NOT NULL,
    transcript TEXT NOT NULL,
    scene_description TEXT NOT NULL,
    palette_hex JSONB NOT NULL,
    assignments JSONB NOT NULL,
    embedding VECTOR(768) NOT NULL,
    embedding_model TEXT NOT NULL DEFAULT 'gemini-embedding-001',
    use_count INT NOT NULL DEFAULT 1,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ NULL DEFAULT now()
);

CREATE INDEX idx_moods_embedding_hnsw
    ON moods USING hnsw (embedding vector_cosine_ops);

CREATE INDEX idx_moods_last_used_at
    ON moods (last_used_at DESC NULLS LAST, created_at DESC);
```

- **`use_count` & `last_used_at` Semantics:**
  - **Live watch-generated moods:** Applied to BLE bulbs immediately before persisting, so `POST /api/v1/moods` defaults to `use_count = 1` and `last_used_at = now()`.
  - **Seeded moods (`seed_moods.csv`):** Inserted with `use_count = 0` and `last_used_at = NULL` so unplayed seed entries sort below actively used moods (`ORDER BY last_used_at DESC NULLS LAST, created_at DESC`).
- **Model / Dimension Upgrades:** `embedding_model` records vector provenance. Switching models or dimensions requires an Alembic migration (if dimension changes), running a batch `python -m app.reembed` script, and dropping/recreating `idx_moods_embedding_hnsw`.

## 4. FastAPI Contracts & Validation (`/api/v1`)

### Wire Format & Validation Rules
- **Field naming parity:** Before writing Pydantic models in Milestone 2A, inspect `wear/src/main/java/com/vectorglow/data/model/Models.kt` to confirm exact serialized field names (`paletteIndex` vs. `palette_index`), `area` casing (`"Left"` vs. `"LEFT"`), and `brightness` type/range, and lock Pydantic schemas to match 1:1 to avoid watch-side remapping bugs.
- **No vectors over the wire:** `embedding` MUST be excluded from all API responses.
- **Pydantic validation bounds** (returns `422 Unprocessable Entity` on failure):
  - `title`, `transcript`, `scene_description`: non-empty stripped strings (`title` max 120 chars; `transcript` and `scene_description` max 1,000 chars).
  - `palette_hex`: 3 to 6 strings, each matching `^#[0-9A-Fa-f]{6}$`.
  - `assignments`: 1 to 3 items (matching the 3 bonded Hue bulbs). Each item validates:
    - `area`: non-empty known bulb/zone identifier matching Phase 1 `Models.kt`.
    - `hex`: matches `^#[0-9A-Fa-f]{6}$`.
    - `paletteIndex`: integer from `0` to `len(palette_hex) - 1`.
    - `brightness`: numeric value constrained to the exact locked Phase 1 scale.

### Endpoints

| Method & Path | Request Body / Query | Response & Status Codes | Behavior |
| :--- | :--- | :--- | :--- |
| `GET /api/v1/health` | — | `200 OK` `{ "status": "ok", "db": "ok", "pgvector": "ok" }` or `503` | Verifies Postgres connectivity and `vector` extension availability. |
| `GET /api/v1/moods` | `?limit=100` (default `100`, max `200`) | `200 OK` `{ "items": [MoodOut, ...] }` | Lists persisted moods ordered by `last_used_at DESC NULLS LAST, created_at DESC`. Omits `embedding`. |
| `POST /api/v1/moods` | `MoodCreate` (optional client `id: UUID`, plus mood fields) | `201 Created` (new) or `200 OK` (idempotent duplicate); `422`, `503` | If `id` already exists, returns existing row without calling Gemini (`ON CONFLICT (id) DO NOTHING`). Otherwise computes L2-normalized `RETRIEVAL_DOCUMENT` embedding, inserts row, and returns `MoodOut`. |
| `POST /api/v1/moods/search` | `{ "transcript": str, "top_k": 5, "threshold": float \| null }` (`top_k` 1–20, `threshold` 0.0–1.0; omitted/`null` uses server `EMBEDDING_THRESHOLD`) | `200 OK` `{ "query": str, "threshold": float, "matches": [SearchMatch, ...] }`; `422`, `503` | Computes L2-normalized `RETRIEVAL_QUERY` embedding and returns up to `top_k` nearest moods with full mood payload (minus `embedding`), `similarity` (`1 - cosine_distance`), and `is_strong_match` (`similarity >= threshold`). |
| `POST /api/v1/moods/{id}/use` | — | `200 OK` (`MoodOut`); `404 Not Found` | Atomically increments `use_count = use_count + 1` and sets `last_used_at = now()`. |
| `DELETE /api/v1/moods/{id}` | — | `204 No Content`; `404 Not Found` | Hard-deletes the mood row. |
| `GET /canvas` *(Stretch)* | — | `200 OK` (HTML/JS) | Static 2D room visualizer reading/searching `/api/v1/moods` from a laptop browser. |

### Search & Failure Semantics
- **Strong-match scope:** "Strong matches" strictly means rows within the returned `top_k` results where `is_strong_match` is `true`. Weak matches within `top_k` remain in `matches` with `is_strong_match: false` (useful for `/canvas` debugging), while the watch filters on `is_strong_match == true`.
- **Threshold calibration:** Treat `0.85` as an initial configurable default (`EMBEDDING_THRESHOLD`). Empirically validate and tune against `seed_moods.csv` in Milestone 2B, as asymmetric `RETRIEVAL_QUERY` vs. `RETRIEVAL_DOCUMENT` cosine scores often separate cleanly lower than `0.85`.
- **Error mapping:** Return `503 Service Unavailable` with a structured error code (`EMBEDDING_UNAVAILABLE` or `DB_UNAVAILABLE`) whenever Gemini embedding calls time out/fail or Postgres is unreachable.

## 5. Wear OS Networking, Sync & Mode Selector (`:wear`)
- **UI & Interaction Spec:** See [`SPEC_MOOD_SELECTOR_UI.md`](./SPEC_MOOD_SELECTOR_UI.md) as the single source of truth for `MoodBrowserScreen.kt` layout, color-bar fade scrim, 3 o'clock speech button, `MoodBrowserSearchState` state machine, and tap-to-confirm overlays.

### LAN Networking & Wear OS 5 Constraints
- **Permissions & Cleartext Policy:**
  - Add `INTERNET`, `ACCESS_NETWORK_STATE`, and `CHANGE_NETWORK_STATE` to `wear/src/main/AndroidManifest.xml`.
  - Place `<base-config cleartextTrafficPermitted="true">` strictly in `wear/src/debug/res/xml/network_security_config.xml` (referenced in the debug manifest) so LAN `http://` works during development without weakening release builds.
- **`TRANSPORT_WIFI` Lifecycle:**
  - Request a Wi-Fi `Network` via `ConnectivityManager.requestNetwork()` (`NetworkCapabilities.TRANSPORT_WIFI`) and bind OkHttp's `socketFactory` to that network so LAN traffic does not route over the phone's Bluetooth proxy.
  - Always unregister the `NetworkCallback` when leaving `MoodBrowserScreen` / after background flush completes so Wi-Fi does not stay pinned and drain battery.
- **Timeout Budgets:**
  - Wi-Fi network acquisition: `4 s`
  - OkHttp connect / read: `3 s` / `5 s`
  - Total voice-search ceiling: `8 s` before transitioning to `NoStrongMatch(transcript, isOffline = true)`.
- **Backend Discovery / Config:** Default LAN `IP:port` injected via `BuildConfig` (from `local.properties`), with an optional in-app override setting (mDNS/NSD `_vectorglow._tcp` optional stretch).

### Offline Sync, Outbox & Reconciliation
- **Client-generated UUIDs & `pendingSync` flag:** Every new mood generated on the watch—whether from `PaletteScreen`'s mic button or from `MoodBrowserScreen`'s `NoStrongMatch` / `+ Generate new` flow—gets a client-generated UUIDv4, saves immediately to `PersistedSettings.savedScenes` with `pendingSync = true`, and flushes asynchronously via idempotent `POST /api/v1/moods` (sending the client `id`) until the backend returns `200` or `201`.
- **Pull & Delete Propagation (`GET /api/v1/moods`):**
  - On sync, replace all local `savedScenes` entries where `pendingSync == false` with the server list. Server-side deletions automatically disappear from the watch cache on the next sync.
  - Preserve all local entries where `pendingSync == true` and flush them whenever LAN connectivity is available.
  - Deletion is performed via Swagger `/docs` or `/canvas` in Phase 2 (no watch-side delete UI).

### Voice Search & Application Flow
1. Voice transcript triggers `POST /api/v1/moods/search` (`top_k = 5`, `threshold` omitted to use server default `EMBEDDING_THRESHOLD`).
2. **One or more `is_strong_match == true` results:** Replace the 3 o'clock speech button with the scrollable strong-match picker (`ShowingMatches`). Never auto-apply a search match without explicit user tap.
3. **User confirms a saved mood:** Apply immediately to BLE bulbs, update `PaletteScreen` with `ringRotation = 0f` (preserving locked `12 / 4 / 8` markers and `COUCH` calibration), fire `POST /api/v1/moods/{id}/use` asynchronously, and collapse the picker back to `Idle` (speech button returns).
4. **No strong matches, backend `503`, or LAN/Wi-Fi timeout:** Transition to `NoStrongMatch(transcript, isOffline)` and show the tap-to-confirm overlay (`+ Generate "<transcript>"` / `Cancel`) so a misheard word never burns Gemini tokens. Only when the user confirms generation (or taps `+ Generate new` from `ShowingMatches`) does the watch run the existing two-stage `gemini-4-hydrogen` generator, apply immediately to BLE bulbs, save locally to `savedScenes` with `pendingSync = true`, persist asynchronously via `POST /api/v1/moods` when online, and collapse back to `Idle`.

## 6. Testing Strategy & Incremental Milestones

### Backend Test Isolation
- Run `pytest` + `httpx` (`AsyncClient`) against a dedicated `TEST_DATABASE_URL` (clean tables/transactions per test) using a deterministic fake embedder by default so local runs are fast, offline, and free.
- Keep live `gemini-embedding-001` recall and threshold calibration tests behind `@pytest.mark.integration` (run on demand with `pytest -m integration`).

### Milestones & Behavioral Acceptance Criteria
1. **2A — Postgres + FastAPI CRUD**
   - *Deliverables:* Verify `Models.kt` wire schema 1:1; root `docker-compose.yml` (`pgvector:0.8.7-pg16-trixie`, named volume, `pg_isready`), `backend/` scaffold, Alembic migration for `moods`, health + CRUD + `/use` endpoints, Swagger `/docs`.
   - *Acceptance Criteria:*
     - `GET /api/v1/health` returns `200` with DB and `pgvector` confirmed.
     - Posting the same client `id` twice returns `201` then `200` with only 1 row stored.
     - Invalid hex color, fewer than 3 palette entries, or `paletteIndex` out of range returns `422`.
     - `GET /api/v1/moods` omits `embedding`, respects `limit`, and orders `last_used_at DESC NULLS LAST`.
     - `POST /api/v1/moods/{id}/use` increments `use_count` and updates `last_used_at`; `DELETE` returns `204` and subsequent `/use` returns `404`.
2. **2B — Embeddings, Seed CSV & RAG Search**
   - *Deliverables:* `gemini-embedding-001` 768-d L2-normalized embedding service, `POST /api/v1/moods/search`, `backend/data/seed_moods.csv`, `python -m app.seed`.
   - *Acceptance Criteria:*
     - Stored and queried vectors have L2 norm equal to `1.0` (within `1e-5`).
     - Running `python -m app.seed` twice produces identical row counts, with seeded rows stored at `use_count = 0` and `last_used_at = NULL`.
     - Simulated Gemini embedding failure returns `503` with `EMBEDDING_UNAVAILABLE`.
     - Integration suite (`@pytest.mark.integration`) verifies expected top-1 matches on paraphrased seed queries, distinguishes strong matches from unrelated queries, and records the calibrated `EMBEDDING_THRESHOLD`.
3. **2C — Watch Mode Selector + LAN Sync**
   - *Deliverables:* `:wear` LAN client (`TRANSPORT_WIFI`, debug cleartext config, timeout budgets), `PersistedSettings.savedScenes` cache + `pendingSync` outbox (covering both `PaletteScreen` and `MoodBrowserScreen`), `MoodBrowserScreen.kt` per `SPEC_MOOD_SELECTOR_UI.md`.
   - *Acceptance Criteria:*
     - Cold-start renders cached `savedScenes` immediately with Wi-Fi off; deleting a mood on the backend removes it from the watch on the next sync.
     - A mood generated while offline (from either screen) applies to BLE bulbs, persists locally with `pendingSync = true`, survives a refresh, and uploads once LAN returns without creating duplicates on retry.
     - A strong voice-search match opens the tap-to-confirm picker and never auto-applies; tapping confirms BLE apply, resets `ringRotation = 0f`, keeps `12 / 4 / 8` + `COUCH` calibration intact, increments `use_count` asynchronously, and restores the 3 o'clock speech button.
     - Unreachable backend, `503`, or zero strong matches transitions to the `NoStrongMatch` tap-to-confirm overlay within the timeout budget without auto-generating.
4. **2D — Browser Canvas (Stretch)**
   - *Deliverables:* FastAPI `GET /canvas` 2D visualizer wired to `/api/v1/moods` and `/api/v1/moods/search`.
   - *Acceptance Criteria:* Selecting a mood or running a search query in the browser displays bulb colors, brightness, and raw similarity scores against live Postgres data.