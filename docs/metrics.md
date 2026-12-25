# Metrics Guide

sar-srv reports usage as **events**: one JSON line on stdout per recipe save and per model call. Cloud Logging parses
the lines, and [sar-infra `monitoring/`](https://github.com/shamansoft/sar-infra/tree/main/monitoring) turns them into
metrics, the "Save-A-Recipe" dashboard and alert emails.

Why events and not a Micrometer export: the service scales to zero and its CPU is throttled between requests, so
counters pushed on a timer lose their last interval and restart with every instance.

Code: package `net.shamansoft.cookbook.usage` (`SaveEvent`, `ModelCall`, `UsageLog`).

## `save`: one per save request, failed ones included

Printed for `POST /v1/recipes`, `/url` and `/custom` once the request reaches the controller. A 401 or an invalid body
has no event. After a Cloud Run timeout (300 s) the event may come late or never; the request log shows the 504.

| Field | Values |
|---|---|
| `endpoint` | `page` (HTML from the extension), `url`, `custom` |
| `outcome` | `saved`, `unchanged` (re-grab, nothing written), `not_recipe`; the user's or page's problem: `quota_denied`, `storage_not_connected`, `storage_rejected` (403, 404 or 409: disk full, folder deleted), `fetch_failed`, `extraction_failed`, `invalid_request`, `save_in_progress` (another save of the page still runs); ours: `empty_result` (the model saw a recipe, but none was usable), `model_error`, `storage_error`, `database_unavailable`, `error` |
| `cache` | `hit_fresh` (younger than three months, page not loaded), `hit_unchanged` (page loaded, same fingerprint), `refreshed` (stale, extracted again), `stale_served` (the refresh failed, or gave no reliable not-a-recipe verdict), `miss`, `lookup_failed` (Firestore error or timeout), `disabled`, `none` |
| `cache_write_failed` | writing the entry failed |
| `page_source` | `provided`, `direct`, `direct_unchecked` (no blocked-page check), `markdown_new`, `description`, `none` |
| `screen` | Jev's verdict: `use`, `not_recipe`, `undecided`, `error`, `disabled` (or a blank page), `none` |
| `strategy_first`, `strategy_final` | cleaning sent to Gemini first and last: `STRUCTURED_DATA`, `SECTION_BASED`, `CONTENT_FILTER`, `FALLBACK`, `DISABLED`, `MARKDOWN`, `none` (no page cleaned, `custom` included) |
| `strategy_by` | who chose the first one: `jev`, `cascade`, `none` |
| `adaptive_retries` | extra cleanings tried because Gemini suspected a recipe |
| `validation` | `first_pass`, `after_feedback`, `partial`, `failed`, `flipped` (no longer a recipe after feedback), `empty` (called a recipe, but the answer held none), `skipped`, `none` |
| `recipes`, `recipes_dropped` | recipes in the result, and recipes lost to validation |
| `model_calls`, `tokens_in`, `tokens_out` | totals over the save's Gemini and Jev calls |
| `connect_ms`, `reserve_ms`, `cache_ms`, `page_ms`, `model_ms`, `storage_find_ms`, `storage_write_ms`, `settle_ms` | where the time went: reading the storage connection and refreshing its token; reserving quota; reading and writing the recipe cache; loading the page (with Jev's URL check, which `model_ms` counts too); all Gemini and Jev calls; looking for the page's existing files and reading them; writing the files; spending or returning the quota. 0 when the step did not run. The rest of `duration_ms` is SAR's own work |
| `duration_ms`, `error_class` | `error_class` only when the save threw |

A **cache hit** is `hit_fresh` or `hit_unchanged`: the entry was still good, so nothing was extracted. On `stale_served` the
source, strategy and validation fields describe the discarded attempt.

## `model_call`: one per HTTP call, retries included

| Field | Values |
|---|---|
| `provider`, `model` | `gemini` or `jev`, and the model id |
| `purpose` | Gemini: `extract`, `feedback` (validation errors sent back), `description`; `extract_retry` and `description_retry` after an empty or cut-off answer. Jev: `screen`, `url_check` |
| `outcome` | Gemini: `SUCCESS`, `BLOCKED`, `NO_CONTENT`, `TRUNCATED`, `PARSE_ERROR`, `OTHER` (HTTP or network error), `ERROR` (unexpected). Jev: `SUCCESS`, `FAILED` |
| `prompt_tokens`, `cached_tokens`, `output_tokens`, `thinking_tokens` | as billed; `cached_tokens` is part of `prompt_tokens`. Jev reports only prompt tokens |
| `latency_ms`, `finish_reason`, `http_status` | `http_status` only on an HTTP error |

## Severity and alerts

`ERROR` means a person has to act, and **every `ERROR` event sends an email** (at most one per hour): the outcomes listed
as ours above, and model calls answered with 401, 403, 404 or 429. `WARNING` is a failure that is not ours or that a retry
may fix. Keep it that way when adding a value.

## Rules for changing events

- No personal data: no user id, email, URL, host or exception message. The trace leads to the request log; to find the page,
  read the application's text lines around the event's timestamp.
- Build the line from Jackson nodes, as `UsageLog` does. A record would need native-image reflection hints.
- `SaveEvent.current()` works only on the request's thread. Work on another thread hands its result back first
  (see `RecipeStoreService`).
- A new field shows up in SQL at once. To chart it, add it as a label in sar-infra `monitoring/main.tf`.

## Queries

Console: **Logging → Log Analytics**, bucket `usage-events` (400 days).

```sql
-- Cache hit rate and model use per month. Saves that never looked in the cache (a spent quota, a text recipe) are
-- not misses, so they stay out of the rate.
SELECT TIMESTAMP_TRUNC(timestamp, MONTH) AS month,
       COUNT(*) AS saves,
       COUNTIF(JSON_VALUE(json_payload.cache) NOT IN ('none', 'disabled')) AS cache_lookups,
       COUNTIF(JSON_VALUE(json_payload.cache) IN ('hit_fresh', 'hit_unchanged')) AS cache_hits,
       ROUND(100 * SAFE_DIVIDE(
           COUNTIF(JSON_VALUE(json_payload.cache) IN ('hit_fresh', 'hit_unchanged')),
           COUNTIF(JSON_VALUE(json_payload.cache) NOT IN ('none', 'disabled'))), 1) AS cache_hit_percent,
       SUM(INT64(json_payload.model_calls)) AS model_calls,
       SUM(INT64(json_payload.tokens_in)) AS tokens_in
FROM `kukbuk-tf.global.usage-events._AllLogs`
WHERE JSON_VALUE(json_payload.event) = 'save'
GROUP BY month ORDER BY month DESC
```

```sql
-- Where a save spends its time (median per step, last 30 days)
SELECT JSON_VALUE(json_payload.cache) AS cache, COUNT(*) AS saves,
       APPROX_QUANTILES(INT64(json_payload.duration_ms), 100)[OFFSET(50)] AS total,
       APPROX_QUANTILES(INT64(json_payload.page_ms), 100)[OFFSET(50)] AS page,
       APPROX_QUANTILES(INT64(json_payload.model_ms), 100)[OFFSET(50)] AS model,
       APPROX_QUANTILES(INT64(json_payload.storage_find_ms), 100)[OFFSET(50)] AS storage_find,
       APPROX_QUANTILES(INT64(json_payload.storage_write_ms), 100)[OFFSET(50)] AS storage_write
FROM `kukbuk-tf.global.usage-events._AllLogs`
WHERE JSON_VALUE(json_payload.event) = 'save' AND JSON_VALUE(json_payload.outcome) = 'saved'
  AND timestamp > TIMESTAMP_SUB(CURRENT_TIMESTAMP(), INTERVAL 30 DAY)
GROUP BY cache ORDER BY saves DESC
```

```sh
# The last failed saves
gcloud logging read 'jsonPayload.event="save" AND severity>=WARNING' --project=kukbuk-tf --freshness=30d \
  --format='table(timestamp, jsonPayload.outcome, jsonPayload.error_class, trace)'
```

## Local Micrometer metrics

These counters are **not exported**: they are readable only on a local run with the `local` profile, at
`/actuator/metrics`. In production `/actuator` exposes only `health` and `info`.

### List All Metrics

View all available metrics:

```bash
curl http://localhost:8080/actuator/metrics | jq
```

### HTML Preprocessing Metrics

#### 1. Strategy Usage Counter

Shows which preprocessing strategy was used (STRUCTURED_DATA, SECTION_BASED, CONTENT_FILTER, FALLBACK, DISABLED).

```bash
curl http://localhost:8080/actuator/metrics/html.preprocessing.strategy | jq
```

**Example output:**
```json
{
  "name": "html.preprocessing.strategy",
  "description": null,
  "baseUnit": null,
  "measurements": [
    {
      "statistic": "COUNT",
      "value": 5.0
    }
  ],
  "availableTags": [
    {
      "tag": "type",
      "values": ["STRUCTURED_DATA", "SECTION_BASED", "CONTENT_FILTER", "FALLBACK"]
    }
  ]
}
```

**View specific strategy count:**
```bash
curl "http://localhost:8080/actuator/metrics/html.preprocessing.strategy?tag=type:STRUCTURED_DATA" | jq
```

#### 2. Reduction Ratio Gauge

Current reduction ratio (0.0-1.0, where 0.92 = 92% reduction).

```bash
curl http://localhost:8080/actuator/metrics/html.preprocessing.reduction_ratio | jq
```

#### 3. Original HTML Size Distribution

Distribution of original HTML sizes before preprocessing.

```bash
curl http://localhost:8080/actuator/metrics/html.preprocessing.original_size | jq
```

**Example output:**
```json
{
  "name": "html.preprocessing.original_size",
  "description": null,
  "baseUnit": null,
  "measurements": [
    {
      "statistic": "COUNT",
      "value": 10.0
    },
    {
      "statistic": "TOTAL",
      "value": 1500000.0
    },
    {
      "statistic": "MAX",
      "value": 250000.0
    }
  ],
  "availableTags": []
}
```

#### 4. Cleaned HTML Size Distribution

Distribution of cleaned HTML sizes after preprocessing.

```bash
curl http://localhost:8080/actuator/metrics/html.preprocessing.cleaned_size | jq
```

#### 5. Error Counter

Count of preprocessing errors by error type.

```bash
curl http://localhost:8080/actuator/metrics/html.preprocessing.errors | jq
```

**View errors by type:**
```bash
curl "http://localhost:8080/actuator/metrics/html.preprocessing.errors?tag=error_type:IOException" | jq
```

#### 6. Ingredient Card Counter

On the `STRUCTURED_DATA` path, whether the recipe card's ingredient block (with its section headers) was found and
sent after the JSON-LD. Tag `found`: `true` or `false`. Not emitted when
`cookbook.html-cleanup.structured-data.include-ingredient-card` is off.

```bash
curl "http://localhost:8080/actuator/metrics/html.preprocessing.ingredient_card?tag=found:false" | jq
```

#### 7. Card Sections Counter

`recipe.jsonld.sections`: on the `STRUCTURED_DATA` path, for each single-recipe answer, whether the ingredients'
`component` was taken from the card's group headings (`CardSectionAssigner`). Tag `outcome`:
- `applied`: the card has one line per JSON-LD ingredient line and at least one group heading
- `no_card`: no card block was sent
- `lines_differ`: the card's line count differs from the JSON-LD's (the model's components stay)
- `no_groups`: the card has no group heading (the model's components stay)

Each save also logs one `Card sections - URL: …, outcome: …` line, so the share can be read from Cloud Logging.
On the 50 samples (2026-10-18): applied 11, no_groups 25, no_card 7,
lines_differ 4. Flag: `recipe.jsonld-sections.enabled` (`RECIPE_JSONLD_SECTIONS_ENABLED`, default true).

```bash
curl "http://localhost:8080/actuator/metrics/recipe.jsonld.sections?tag=outcome:applied" | jq
```

## Interpreting Metrics

### Strategy Distribution

A healthy distribution should show:
- **STRUCTURED_DATA**: 30-40% (sites with proper JSON-LD markup)
- **SECTION_BASED**: 40-50% (sites with good HTML structure)
- **CONTENT_FILTER**: 10-20% (fallback for poorly structured sites)
- **FALLBACK**: <5% (only for very small or problematic pages)
- **DISABLED**: 0% (unless preprocessing is disabled in config)

### Reduction Ratios

Expected reduction ratios by strategy:
- **STRUCTURED_DATA**: 90-95% reduction (JSON-LD is very compact)
- **SECTION_BASED**: 60-80% reduction (extracts recipe sections only)
- **CONTENT_FILTER**: 30-50% reduction (removes scripts, styles, nav, etc.)
- **FALLBACK**: 0% reduction (uses raw HTML)

### Performance Impact

Monitor these metrics to assess preprocessing effectiveness:

1. **Average reduction ratio** - Should be >60% across all requests
2. **Error rate** - Should be <1% of total requests
3. **Fallback rate** - Should be <5% of total requests

## See also

- [Monitoring & Alerts](deployment/monitoring.md): health checks, logs, alerts
- [Entitlement spec](specs/entitlement.md): `entitlement.check` counters
