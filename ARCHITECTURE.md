# RouteCraft — System Architecture

RouteCraft is a **constraint-based trip planning engine** that separates **place discovery** (AI + OpenStreetMap grounding) from **itinerary optimization** (spatial clustering, real road routing, and time-window/budget scheduling).

---

## 1. High-Level Architecture

```mermaid
flowchart LR
    subgraph Client["Frontend (React + TypeScript · Netlify)"]
        Form["Trip Preferences Form"]
        Stepper["Live Progress (SSE + Polling)"]
        UI["Day Timeline + MapLibre GL Map"]
    end

    subgraph API["Backend (Java 21 + Spring Boot · Render)"]
        Ctrl["TripController (REST + SSE)"]
        Orch["TripGenerationOrchestrator"]
        Cache["SpatialTileService (0.08° Grid)"]
        Score["PoiScoringService"]
        Cluster["BalancedKMeansClusterer"]
        Opt["TimeWindowBudgetOptimizer + 2-Opt"]
        OSRM["OsrmRoutingClient (Circuit Breaker)"]
    end

    subgraph DB["Database (PostgreSQL + PostGIS · Neon)"]
        Pooled["Pooled Connection (-pooler)"]
        Direct["Direct Connection (Flyway DDL)"]
    end

    subgraph Ext["External Services"]
        Gemini["Gemini API (Curated POIs)"]
        OSM["Photon & Nominatim (Geo-Grounding)"]
        Road["OSRM (/table & /route)"]
    end

    Form -->|"POST /api/v1/trips/generate"| Ctrl
    Stepper <-->|"SSE /jobs/{id}/stream"| Ctrl
    Ctrl --> Orch
    Orch --> Cache --> Pooled
    Cache -->|"Cache Miss"| Gemini
    Cache -->|"Verify Coords"| OSM
    Orch --> Score --> Cluster --> OSRM --> Road
    Cluster --> Opt --> Pooled
    API -.->|"Startup Migrations"| Direct
    Stepper --> UI
```

---

## 2. End-to-End Request Flow

1. **Submit Request (Async):**
   The frontend sends destination, dates, travelers, budget, pace, and interests to `POST /api/v1/trips/generate`. The backend immediately returns `202 Accepted` with a `jobId`.
2. **Stream Live Progress:**
   The frontend opens an **SSE** connection (`GET /api/v1/trips/jobs/{jobId}/stream`) to show real-time pipeline stages, with automatic fallback to `GET /api/v1/trips/jobs/{jobId}` polling if a proxy drops the stream.
3. **Fetch Places (Spatial Tile Cache):**
   The city coordinates are mapped to a `0.08° × 0.08°` (~8.8 km) geographic tile in PostGIS:
   - **Cache Hit (~15 ms):** Loads cached POIs using PostGIS `ST_DWithin` on a `GIST` spatial index — zero external POI calls.
   - **Cache Miss:** Fetches curated venues across all 4 price tiers from Gemini, verifies coordinates concurrently against OpenStreetMap (**Photon + Nominatim**) using **Java 21 Virtual Threads**, removes out-of-bounds/duplicate stops (`< 100 m`), and batch-inserts them into PostGIS.
4. **Score & Cluster by Day:**
   - **Budget-Tier Affinity:** Maps `totalBudget / (days × travelers)` to a target price tier (`1–4`) so the same cached city serves both budget and luxury trips.
   - **Balanced K-Means++:** Groups attractions into compact daily zones and pairs nearby restaurants/cafes to each day's centroid with no cross-day repeats.
5. **Route & Optimize:**
   - Fetches real driving-time matrices via **OSRM `/table`**.
   - Runs a **Time-Window & Budget Heuristic** (pace hours, lunch/dinner slots, opening hours, hard budget caps) refined by **2-Opt local search** to minimize travel time.
6. **Persist & Render:**
   The final itinerary is saved to PostgreSQL and streamed back to the frontend, rendering the interactive timeline, budget breakdown, and **MapLibre GL** route map.

---

## 3. Interactive Editing (Lock & Re-Optimize)

Users can refine any generated day without regenerating the entire trip:

- **Lock / Unlock Stop:** `PATCH /api/v1/trips/{tripId}/stops/{stopId}`
- **Delete Stop:** `DELETE /api/v1/trips/{tripId}/stops/{stopId}`
- **Re-Optimize Day (`< 500 ms`):** `POST /api/v1/trips/{tripId}/days/{dayNumber}/reoptimize` — keeps locked stops fixed, excludes deleted places, and re-runs the optimizer on cached POIs for that day.

---

## 4. Database Design (PostgreSQL + PostGIS on Neon)

| Aspect | Design Choice | Why |
| :--- | :--- | :--- |
| **Geospatial Queries** | PostGIS `GEOGRAPHY(Point, 4326)` + `GIST` index | Fast radius lookups (`ST_DWithin`) in ~15 ms |
| **Relational + Flexible Data** | Normalized tables (`trips`, `day_plans`, `itinerary_stops`, `pois`, `spatial_tiles`) + `JSONB` tags | ACID consistency for trips/locks plus flexible POI metadata |
| **Connection Routing** | Pooled (`-pooler`, `prepareThreshold=0`) for runtime; Direct for Flyway | PgBouncer transaction-mode compatibility without breaking DDL migrations |
| **Write Throughput** | Hibernate JDBC batching (`batch_size=50`) + `reWriteBatchedInserts=true` | Avoids row-by-row cross-region insert latency |

---

## 5. Resilience & Performance Safeguards

- **Cache Stampede Protection:** Per-tile `ReentrantLock` with double-checked locking prevents duplicate cold-city fetches under concurrent traffic; upstream failures are never cached.
- **Routing Fallback:** **Resilience4j Circuit Breaker** wraps OSRM calls and automatically falls back to Haversine travel-time estimates if OSRM is unavailable.
- **Reliable Progress Delivery:** `SseJobRegistry` sends 5-second keep-alive heartbeats and retains job snapshots for 10 minutes so mobile/proxy disconnects seamlessly fall back to polling.

---

## 6. Deployment Topology

| Layer | Platform | Details |
| :--- | :--- | :--- |
| **Frontend** | **Netlify** | React 19 + TypeScript + Vite + Tailwind CSS v4 + MapLibre GL |
| **Backend** | **Render (Docker)** | Java 21 + Spring Boot 3.4 + Actuator/Prometheus + Swagger UI |
| **Database** | **Neon** | Serverless PostgreSQL + PostGIS with pooled & direct endpoints |
