# Entitlement System — As-Built Spec

_Canonical reference for the entitlement/quota system. Verified against code in `net.shamansoft.cookbook.entitlement`._

Per-user quota enforcement for the FREE tier. Backed by Firestore, enforced via AOP, with a credits fallback and fail-open on timeout.

> **Recipe saves changed (December 16, 2026).** `POST /v1/recipes`, `/v1/recipes/url` and `/v1/recipes/custom` no longer
> use the AOP check described below. They are billed per page by `PageSaveBilling` and `FirestoreRecipeSaveBilling`:
> FREE limits are 2 a day and 10 a month, purchased credits cover overflow, and FREE billing fails closed with 503.
> PRO and ENTERPRISE skip billing. The 429 response is unchanged. The design of record is
> [the payments plan](../plans/20261204-payments-entitlements-and-recipe-credits.md). No endpoint on `main` uses the AOP
> path below any more; it is kept for `YOUTUBE_EXTRACTION` on the unmerged `youtube-prompt` branch (see Annotation
> Placement).

**Related:**
- [RFC: Entitlement Service](../rfc/entitlement.md) — design rationale, alternatives, review history (background only; this spec is authoritative for current behavior).
- [Creating an Admin User](../create-admin-instructions.md) — how to grant `admin:true` and call `PUT /v1/admin/users/{userId}/tier` to change a user's tier.

---

## How It Works

```
HTTP Request
    → FirebaseAuthFilter         (extracts userId, userTier from JWT → request attributes)
    → EntitlementAspect          (intercepts @CheckEntitlement methods)
        → EntitlementService.check()
            → paid tier fast-path (no Firestore read)
            → FREE: checkAndIncrement() in Firestore
                → within quota → ALLOWED_FREE_QUOTA
                → exhausted + has credits → deductCredit() → ALLOWED_CREDIT
                → exhausted, no credits → DENIED_QUOTA
                → Firestore timeout → CIRCUIT_OPEN (fail-open)
    → EntitlementResponseAdvice  (appends X-Quota-* headers on success)
    → CookbookExceptionHandler   (EntitlementException → HTTP 429)
```

---

## Package

`net.shamansoft.cookbook.entitlement`

| Class | Role |
|---|---|
| `Operation` | enum: `RECIPE_EXTRACTION`, `YOUTUBE_EXTRACTION` |
| `UserTier` | enum: `FREE`, `PRO`, `ENTERPRISE` |
| `EntitlementOutcome` | enum: see outcomes below |
| `EntitlementResult` | record: `allowed`, `outcome`, `remainingQuota`, `remainingCredits` (null for paid), `resetsAt` (null for paid/circuit-open) |
| `QuotaWindow` | record: Firestore window snapshot |
| `EntitlementRepository` | interface |
| `FirestoreEntitlementRepository` | `@Repository @Primary` — Firestore implementation |
| `EntitlementPlanConfig` | `@ConfigurationProperties(prefix="entitlement")` — per-tier limits |
| `EntitlementService` | `@Service` — orchestrates quota check |
| `CheckEntitlement` | annotation: `@CheckEntitlement(Operation.X)` |
| `EntitlementAspect` | `@Aspect` — intercepts annotated controller methods |
| `EntitlementException` | thrown on `DENIED_QUOTA`; carries `EntitlementResult` |
| `EntitlementAuthException` | thrown when `userId` is absent/blank (→ HTTP 401) |
| `EntitlementResponseAdvice` | `@ControllerAdvice` — appends response headers |
| `dto/QuotaErrorResponse` | 429 response body |

---

## Annotation Placement

No endpoint on `main` carries `@CheckEntitlement` any more. The three recipe-creation POSTs (`POST /v1/recipes`,
`/v1/recipes/custom`, `/v1/recipes/url`) are billed per page by `PageSaveBilling` inside `RecipeService`. The aspect,
`EntitlementService.check` and the `quota_windows` daily check remain for an operation that annotates a controller
method; the only such use, `YOUTUBE_EXTRACTION`, is on the unmerged `youtube-prompt` branch.

When used, `@CheckEntitlement` goes on **controller** methods, not service methods, so the AOP proxy is always entered.

---

## Outcomes

| Outcome | Meaning | `allowed` |
|---|---|---|
| `ALLOWED_PAID` | PRO/ENTERPRISE tier — no quota check | `true` |
| `ALLOWED_FREE_QUOTA` | FREE tier within daily quota | `true` |
| `ALLOWED_CREDIT` | FREE tier quota exhausted, credit deducted | `true` |
| `DENIED_QUOTA` | FREE tier quota exhausted, no credits | `false` → HTTP 429 |
| `CIRCUIT_OPEN` | Firestore timed out — fail-open, request allowed (aspect path only) | `true` |
| `BILLING_UNAVAILABLE` | Recipe save refused with 503: billing reserve or the wait for another save of the page failed or timed out. Metric only (`entitlement.check{operation=RECIPE_EXTRACTION}`), never a header | `false` → HTTP 503 |

---

## Response Headers

Added to all successful `@CheckEntitlement`-gated responses:

| Header | Value | Notes |
|---|---|---|
| `X-Quota-Outcome` | `EntitlementOutcome` name | Always present |
| `X-Quota-Remaining` | daily quota remaining | Omitted for paid/circuit-open |
| `X-Credits-Remaining` | credits remaining after deduction | Only on `ALLOWED_CREDIT` |
| `X-Quota-Resets-At` | ISO-8601 UTC reset time | Omitted for paid/unlimited/circuit-open |

---

## Error Response (HTTP 429)

```
HTTP/1.1 429 Too Many Requests
Retry-After: 43200
Content-Type: application/json

{
  "error": "QUOTA_EXCEEDED",
  "remainingQuota": 0,
  "remainingCredits": 0,
  "resetsAt": "2026-03-09T00:00:00Z"
}
```

`Retry-After` is in seconds until `resetsAt`. Present only when `resetsAt` is non-null.

---

## Firestore Data Model

| Collection | Doc ID | Key fields |
|---|---|---|
| `quota_windows` | `{userId}::{operation}::{YYYYMMDD}` | `count`, `limit`, `resetAt`, `expireAt` |
| `users` | `{userId}` | `tier` (string), `credits` (int) |

**TTL invariant:** `expireAt = resetAt + 2 days`. Firestore auto-deletes expired windows. A TTL-deleted document is never mistaken for a fresh window within the same quota day.

**No-write on deny:** On the deny path, `tx.set()` is skipped. The document already exists and is at its limit — no write needed.

---

## Configuration

```yaml
entitlement:
  plans:
    FREE:
      RECIPE_EXTRACTION:
        daily: ${ENTITLEMENT_FREE_RECIPE_DAILY:2}
        monthly: ${ENTITLEMENT_FREE_RECIPE_MONTHLY:10}
      YOUTUBE_EXTRACTION:
        daily: ${ENTITLEMENT_FREE_YOUTUBE_DAILY:1}
    PRO:
      RECIPE_EXTRACTION:
        daily: -1   # unlimited
        monthly: -1   # unlimited
      YOUTUBE_EXTRACTION:
        daily: -1
    ENTERPRISE:
      RECIPE_EXTRACTION:
        daily: -1
        monthly: -1
      YOUTUBE_EXTRACTION:
        daily: -1
  timeouts:
    check-ms: 500      # profile load (read)
    increment-ms: 1000 # checkAndIncrement + deductCredit (write transactions)
    billing-ms: ${ENTITLEMENT_BILLING_TIMEOUT_MS:3000}  # recipe-save billing reserve + settle, GET /v1/user/quota read; timeout → 503
    join-wait-ms: ${ENTITLEMENT_BILLING_JOIN_WAIT_MS:60000}  # wait for another save of the same page; then 503
    join-poll-ms: 1000
```

**Startup validation:** `EntitlementPlanConfig` asserts every `UserTier × Operation` pair has an explicit entry. Missing config throws `IllegalStateException` at startup — silent zero-quota bugs are surfaced immediately. `RECIPE_EXTRACTION` also needs `monthly`, and the FREE recipe daily and monthly limits must be nonnegative: -1 = unlimited is for PRO/ENTERPRISE only.

---

## Timeout Behavior

| Operation | Timeout | On timeout |
|---|---|---|
| Profile load | `check-ms` (500ms) | Default to `FREE` tier |
| `checkAndIncrement` | `increment-ms` (1000ms) | `CIRCUIT_OPEN` — request **allowed** |
| `deductCredit` | `increment-ms` (1000ms) | `OptionalInt.empty()` → treated as no credits → `DENIED_QUOTA` |

**Fail-open:** Firestore quota DB unavailability does not degrade API availability.

---

## Tier Extraction

`FirebaseAuthFilter` reads the `tier` JWT claim → parses to `UserTier` → stores as `"userTier"` request attribute. Unknown claim values are logged as WARN and the attribute is not set (falls through to FREE).

Paid users (non-null `userTier` attribute) skip the Firestore profile read entirely in `EntitlementService`.

---

## GraalVM Native Config

`@JsonBindingHints` on `EntitlementService` registers `EntitlementResult`, `QuotaWindow`, `Operation`, `UserTier` and `EntitlementOutcome`; `CookbookExceptionHandler` registers `QuotaErrorResponse` (see AGENT_GUIDE.md, "Adding Reflection Metadata"). These were entries in `reflect-config.json` until the hints replaced it.

`proxy-config.json` is an empty array — `RecipeService` is a class (CGLIB proxy, not JDK proxy).
