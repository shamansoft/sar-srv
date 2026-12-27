# Payments, subscription expiry, and recipe credits

- [x] Review Firestore and a separate SQL database with two pilots on `oci-gw`.
- [x] Exchange the pilots' findings and rule on their objections.
- [ ] Harden the existing profile and billing boundaries.
  - [x] Patch profile updates field by field so they never rewrite tier, credits, storage or tokens.
  - [x] Remove the unused absolute tier-and-credit setter.
  - [x] Add the page reservation store with free daily and monthly windows and a purchased balance (not wired to saves yet).
  - [x] Inventory production tiers and balances: SAR is in closed alpha, and only a few test accounts have a tier or credits (confirmed December 8, 2026). No migration or opening ledger entries are needed.
  - [ ] Reset the test accounts' `tier` and `credits` and retire `deductCredit` at cutover.
  - [ ] Add explicit client-deny rules for `billing_accounts` and `billing_payments` in sar-infra (already denied by default).
- [x] Expose the billing summary to clients: `GET /v1/user/quota`.
- [ ] Build test-mode purchase processing and ledger reconciliation.
  - [x] Purchase records, the `PaymentProvider` interface and one transaction that adds the credits, the ledger entry and `lastPurchasedAt` (`feat/credit-purchases`).
  - [x] A fake provider and the purchase endpoints (`feat/fake-purchases`), for listed user IDs only.
  - [ ] Ledger reconciliation.
- [ ] Prove page-level credit saves across Google Drive and Dropbox.
  - [ ] Test read-after-write consistency of page lookups: a Drive `appProperties` query by source, and a Dropbox `list_folder` listing matched on the page-key suffix in the file name.
  - [x] Re-key the reservation store by user and page instead of a client save ID, and delete reservations once settled.
  - [x] Write `extracted_at` and `source_hash` to recipe files, and name new Dropbox files `<title>--<key10>[-n].yaml`.
  - [x] Charge the three recipe-creation POSTs per page through reservations, with the re-grab rule, in-place updates and fail-closed billing (`feat/billing-save-path`).
  - [x] Fingerprint the extraction cache by page content (see "Extraction cache fingerprinting").
- [ ] Add expiring subscriptions and validate renewals and reversals.
- [ ] Qualify additional checkout providers.
- [ ] Publish the first EULA before selling credits. It must include the credit and three-month re-grab rule below.

**Status** · In progress: foundation on `feat/payments-foundation` (December 8, 2026), save-path wiring on `feat/billing-save-path` (December 16, 2026). The backend baseline for the review was `c8fa165fae30f077014d5b8d6bd6325b2ec7009c`.

## Recommendation

Keep one Firestore database. Put verified purchases, subscription grants, credit balances, ledger entries, and save reservations in server-managed billing collections. Keep quota windows in the same database so the server can choose included quota or reserve a credit in one transaction. The payment provider remains authoritative for charges and refunds.

Start in test mode with a candidate pack of five page saves. A successful page save uses one unit whether it produces one recipe or several. Free quota and purchased credits use the same unit. The purchased balance belongs to the SAR account, and both Google Drive and Dropbox draw from it. Require recovery tests for both providers before offering packs. Add subscriptions on the same billing foundation. PRO and ENTERPRISE keep unlimited saves. Play checkout follows in a later phase.

| Option | Benefit | Cost for SAR |
|---|---|---|
| Dedicated billing collections in the current Firestore database | Atomic quota and credit updates, per-account isolation, and one operational database | Application code enforces ledger invariants and reports reconciliations |
| A second Firestore database | Independent restore and ownership if those become requirements | Quota selection and credit reservation span two databases |
| Separate PostgreSQL database | Unique and check constraints, relational reporting, and flexible ledger queries | With quota in Firestore, authorization spans two databases. Moving quota too expands migration, connection management, and recovery work. All options still require proof of writes to Drive or Dropbox. |

Revisit PostgreSQL when measured contention on individual accounts breaks the save latency or availability objective, or when finance needs relational workflows that tested exports cannot meet. A second payment provider alone leaves the transactional design intact. [Firestore isolation](https://firebase.google.com/docs/firestore/transaction-data-contention)

## Data ownership

Recipes belong to the user and live only in their Google Drive or Dropbox. SAR stores no per-user recipe index, copy, or history. Restore and version history are the storage provider's job. SAR's Firestore holds only billing state: credit accounts, ledger entries, purchases, grants, quota windows, and reservations that exist only while a save runs. The billing state that does persist (ledger and purchases) contains no recipe titles, contents, or source URLs. Facts about a saved recipe, such as its source and last extraction time, are kept in the recipe file. The shared `recipe_store` extraction cache stays as is: it holds public page content keyed by URL, not user recipes. The privacy policy should still mention it.

## E1. Verified facts and design decisions

- All three recipe creation POSTs use the same entitlement aspect. It charges before invoking the handler. Quota is per submission, and a submission can upload several recipes. A timeout can surface a denial while the Firestore deduction commits. [RecipeController](../../extractor/src/main/java/net/shamansoft/cookbook/controller/RecipeController.java#L187) · [EntitlementAspect](../../extractor/src/main/java/net/shamansoft/cookbook/entitlement/EntitlementAspect.java#L38) · [Legacy deduction](../../extractor/src/main/java/net/shamansoft/cookbook/entitlement/FirestoreEntitlementRepository.java#L114) · [Multi-output save](../../extractor/src/main/java/net/shamansoft/cookbook/service/RecipeService.java#L100)
- Profile updates rebuild the document and replace it. A stale profile or storage-related save can overwrite billing fields. The Firebase tier claim currently takes precedence over the profile. [Profile update](../../extractor/src/main/java/net/shamansoft/cookbook/service/UserProfileService.java#L206) · [Profile write](../../extractor/src/main/java/net/shamansoft/cookbook/repository/FirestoreUserProfileRepository.java#L70) · [Tier precedence](../../extractor/src/main/java/net/shamansoft/cookbook/entitlement/EntitlementService.java#L35)
- Current saves derive storage names from titles and can overwrite an existing file. Drive creates metadata and then uploads content. Dropbox uses overwrite by path. A matching title, a conflict response, or a Drive metadata-only file is insufficient evidence that this paid save succeeded. [RecipeService](../../extractor/src/main/java/net/shamansoft/cookbook/service/RecipeService.java#L159) · [Drive create](../../extractor/src/main/java/net/shamansoft/cookbook/client/GoogleDrive.java#L171) · [Dropbox upload](../../extractor/src/main/java/net/shamansoft/cookbook/client/DropboxClient.java#L57)
- The sar-infra remote main revision reviewed on December 4 denies direct client access to `users/{uid}`. Verify the deployed rules and history before trusting preexisting balances. [Rules at 3942651](https://github.com/shamansoft/sar-infra/blob/39426514a9df8dc6b7b3afb11b5786d2d1a1fca9/firestore.rules#L36)

## E2. Billing records and invariants

| Record | Key and purpose |
|---|---|
| Purchase and provider event | Key the purchase by provider and economic transaction ID. Record notification IDs for delivery retries, verified product and account binding, provider state, and reversal IDs. A refund whose purchase has yet to arrive leaves a record that prevents a later credit grant. |
| Entitlement grant | Key by user and source grant. Store tier, access-through time, provider state and any separately authorized grace. Resolve the highest valid grant using server time. Keep manual access grants explicit and auditable. |
| Credit account and ledger | One account per Firebase UID across storage providers. Purchased units have no time-based expiry. Record opening balances, grants, reserves, spends, releases, refunds, and adjustments as append-only entries with stable operation IDs. Update the balance and corresponding entries in the same transaction. |
| Save reservation | Key by user and a hash of the page identity: the normalized source URL, or a content hash for custom and YouTube input. Clients send no save ID. Bind to the funding source, any reserved quota windows, and the storage connection used for this attempt. Track each output's destination and result while the save runs. A second request for the same page while a reservation is open does not charge or write: it waits for the reservation to settle, then reserves again. Delete the reservation once it settles; the ledger keeps the spend or release under a server-generated operation ID. |

Only server code can write these records. Firestore transaction callbacks may retry, so verify providers and call storage outside the callback. A Firestore transaction with an ambiguous result is retried or inspected under the same operation ID. Never fall back to an unmetered credit save when billing state is unavailable. Expose only an authenticated billing summary and pending-save status to clients. [Firestore transactions](https://firebase.google.com/docs/firestore/manage-data/transactions) · [Stripe fulfillment](https://docs.stripe.com/checkout/fulfillment.md?ui=full-page)

## E3. Daily, monthly, and purchased credits

- A page uses one free credit only while both the daily and monthly allowances have room. Reserving it consumes one unit in each window. Purchased credits cover overflow when either allowance is exhausted and leave both free counters alone. If a save is denied for lack of credits, show the next daily reset when monthly quota remains, or the next monthly reset when it is exhausted. Offer the option to buy credits.
- Track usage in separate calendar windows. Compute the displayed daily availability as `min(daily_limit - daily_used, monthly_remaining)`, clamped at zero. At the start of each day this becomes `min(daily_limit, monthly_remaining)`. With a daily limit of 2 and one free page left this month, show one free page today. When the monthly balance is zero, show zero free pages until the monthly reset.
- **Agreed reset schedule.** Daily free quota resets at 00:00 UTC. Monthly free quota resets at 00:00 UTC on the first day of each calendar month. The app displays these times in the user's current time zone. Travel changes the displayed time while the reset instant stays fixed. New windows derive their allowance from the plan limits. Purchased credits carry across both resets, storage switches, and subscription changes. Subscription terms follow their own billing schedule.
- Example at limits of 2 daily and 10 monthly. Day 7 ends with 3 monthly units left. Two free saves on Day 9 leave 1. Day 12 starts with 1 usable free page and ends with none. The Day 14 and Day 20 saves use a newly purchased pack, leaving 3 purchased credits at the start of the next month. If a user buys 5, saves 3 pages on Drive using purchased credits, and switches to Dropbox, the same account has 2 purchased credits available on Dropbox.

## E4. Page save and recovery

1. Disclose that purchased credits cover overflow and use them automatically when free quota runs out. Clients need no new request fields. A retry after a lost response is recognized through the open reservation while the save runs, and through the saved file once it completes (see the re-grab rule). The billing summary exposes usable free today, remaining free this month, purchased balance, and the relevant reset time.
2. In one transaction, check authoritative tier and both quota windows. Record the page operation and reserve either one unit in each free window or one purchased credit. Record the original funding source and window IDs for settlement. Releasing a reservation from yesterday or last month restores only its original allowances. Report a temporary service error when authorization state cannot be established.
3. Validate and freeze the extracted set before uploading. For each output, record whether it creates a file or updates an existing one. Use stable provider identities and fixed payloads so retries resume unfinished outputs and reuse known successful results. Do not stage recipe content in SAR. Recovery rebuilds the payload from the extraction cache or extracts again.
4. For a new Drive file, persist a pre-generated ID and use a multipart create. Tag every Drive file with the source identity in `appProperties`. For a new Dropbox file, append the first 10 hex characters of the page key to the title-based name (`<title>--<key10>.yaml`, with `-<n>` for output n > 1) and create with overwrites and autorename disabled. The name stays readable, and the page's files are found by listing the folder with `list_folder` and matching the suffix. For an update, use the identified Drive file ID or Dropbox path and revision. Verify the exact target and its payload after an ambiguous upload. A storage switch changes the destination for the next page save. In-flight recovery stays tied to the connection and destinations on record. [Drive pre-generated IDs](https://developers.google.com/workspace/drive/api/guides/manage-uploads#use_a_pre-generated_id_to_upload_files) · [Dropbox upload API](https://docs.dropboxapi.com/dropbox-api/api-reference/user-endpoints/files/upload)
5. Once all outputs for the page are confirmed, settle or release the reservation according to the re-grab rule below. Release the reservation on definitive failure, including no usable recipes. For partial uploads, keep the page pending and retry the unfinished outputs. If recovery determines the page cannot be completed, report the partial save, leave existing files in place, and release its reservation. Keep ambiguous outcomes pending for reconciliation or an audited resolution. A timeout or permission error alone is insufficient evidence of failure.

### Re-grabbing a saved page

- Find the existing recipe by source identity within the current storage connection, using only exact matches: a Drive `appProperties` query, or a Dropbox `list_folder` listing matched on the page-key suffix in the file name. Do not rely on full-text search. If a lookup is not immediately consistent after a write, a short-lived save record in Firestore is the fallback; add it only if testing proves it necessary. Files saved before this change have no tag or page suffix. On Drive, a re-save of one finds it by name and adds the tag, and is billed as a new save. On Dropbox, a title-only file whose `source` is the same page is matched (D-c): if it is unchanged and recent, the save is free and the file keeps its name; otherwise it is rewritten under the suffixed name and the old file is deleted. For a page with several recipes, match each output separately. Update only an unambiguous match, even when its title changes. Keep the saved recipe's original `dateCreated`, user notes and tags. Use the current UTC date for `dateCreated` when creating a new file. A date can describe when SAR first captured the recipe. Multiple recipes can share that date.
- Revalidate the source on a deliberate re-grab. Keep a separate source check time if needed to report freshness. Use the checked page or a verified unchanged response to decide whether the source has changed. The current URL-only extraction cache can otherwise return the previous version without loading the page.
- Compare the recipe fields that came from the source, excluding SAR-generated dates and user fields. A successful re-grab releases its reservation only when all page outputs are unchanged and the previous successful extraction was less than three calendar months ago. This rule applies whether the current result came from cache or fresh extraction. Exactly three months or older, unknown extraction age, and changed or new outputs each use one credit for the page, with free quota first.
- Store the time of the last successful extraction in the recipe file as `extracted_at`, separate from `date_created`, together with `source_hash`, a hash of the source-derived fields. If the user deletes the file or removes `extracted_at`, the age is unknown and the save uses one credit. Editing `extracted_at` gains nothing, because a free re-grab also requires an unchanged result. Calculate age in UTC from the previous timestamp, before applying this grab's result. A cache hit carries the original extraction timestamp. Reading the cache or checking the source leaves that timestamp alone. If SAR actually extracts again and verifies the result, record the new extraction time. For an old or unknown age, refresh the extraction before settling. Return existing files when the result is unchanged.
- Write the new `extracted_at` with the updated file, then settle. Concurrent requests for the same page share one reservation, so an unchanged refresh is charged at most once.

### Extraction cache fingerprinting

**Today.** `recipe_store` is keyed by `ContentHashService.generateContentHash(url)`. Despite the name, that is a SHA-256 of the normalized URL with tracking parameters removed, not of the page. A cache hit returns the stored recipes without loading the page, even when the extension sent fresh HTML. Entries never expire, so a page that changes after its first extraction is never extracted again. [createOrGetCached](../../extractor/src/main/java/net/shamansoft/cookbook/service/RecipeService.java#L217) · [ContentHashService](../../extractor/src/main/java/net/shamansoft/cookbook/service/ContentHashService.java)

**Change (next PR).**
- Keep the URL hash as the cache key, and rename it to what it is. Add a page fingerprint and `extractedAt` to each entry. The fingerprint is a SHA-256 of the page content after the existing HTML cleanup, so scripts, ads and tracking markup do not change it.
- When page content is available (HTML from the extension, or a page SAR loads), compute its fingerprint. A matching fingerprint reuses a cached extraction less than three months old without calling Gemini; an older one is extracted again, so a charged re-save records a new `extracted_at`. A different fingerprint extracts again and replaces the entry.
- A request without page content uses the entry only while it is less than three months old. Older entries are refreshed.
- `extracted_at` in the recipe file comes from the entry. A cache hit carries the entry's `extractedAt`; a new extraction sets it to now.

**Two hashes, two jobs.** The page fingerprint only decides whether to call Gemini again. It saves cost and never affects billing. Billing compares `source_hash`, the hash of the source-derived recipe fields, with the value in the saved file. A page whose markup changes while the recipe stays the same costs one extraction but no credit. If cleanup leaves the fingerprint unstable on some sites (for example timestamps or comment counts), the result is extra Gemini calls, never extra charges. Measure the hit rate on the `samples/` pages before relying on it.

### EULA disclosure for re-grabs

No EULA exists yet. The first EULA version must include this clause.

> A successful save uses one recipe credit per page, even if the page contains several recipes. If you save a page again, we waive the credit when all its recipes are unchanged and the previous successful extraction for your saved page was less than three calendar months ago. At exactly three months or later, a successful refresh uses one credit even if the recipes are unchanged. We use your available free quota first, then purchased credits. Purchased credits do not expire.

## E5. Renewals, refunds, and recovery

- **Subscriptions.** A verified renewal extends the paid-through time. Turning off auto-renew keeps access through the paid term. Once the stored term ends, subsequent requests use the highest remaining valid grant or FREE. Confirmed immediate revocation ends that grant. Only an explicitly allowed provider grace period extends access. An already authorized save settles using its recorded decision. Apply provider snapshots with a guard against stale updates and reconcile missing notifications. [Stripe subscription webhooks](https://docs.stripe.com/billing/subscriptions/webhooks) · [Google Play subscription lifecycle](https://developer.android.com/google/play/billing/lifecycle/subscriptions)
- **Pack refunds.** Make each reversal idempotent. Assign reservations to the oldest eligible grant. In one transaction, a reversal removes that pack’s unreserved credits and cancels reservations for which upload has yet to be authorized. The uploader records authorization before contacting storage, so a refund can identify any reservation that needs reconciliation. Released units from a refunded pack return zero spendable credits. Preserve successful saves. Before accepting live payments, agree on the treatment of already-spent units and any partial refunds. The launch proposal sends those cases to manual review with a temporary hold on new credit spends.
- **Recovery.** Reconcile provider purchase states and recalculate balances from ledger movements. Monitor payments awaiting fulfillment, aged reservations, duplicate or unmatched reversals, mismatched balances, and billing transaction conflicts. Rehearse backup or PITR restore with purchases and new credit spends paused. Replay verified provider events and verify outstanding saves. Provider history can rebuild purchase grants, while SAR's spend and reservation history needs its own recovery evidence. [Firestore backups and restore](https://firebase.google.com/docs/firestore/backups)

## Implementation and validation

- [ ] **1. Protect billing data.** Profile patch writes, setter removal and the reservation store are done; see the TOC for what remains. Production holds no real tiers or balances (closed alpha, test accounts only), so there is no backfill. At cutover, reset the test accounts and retire the legacy deduction on the new path. Coordinate schema, rules, indexes and recovery configuration with sar-infra.
- [ ] **2. Add test-mode purchase fulfillment.** Verify authenticated checkout ownership, expected SKU and settled status, then grant in one transaction. Apply reversal and replay using the purchase identity, with webhook authentication and redacted logs. Exercise duplicate delivery, distinct events for the same purchase, out-of-order reversal, concurrent grants and restore replay in the Firestore emulator and provider sandbox.
- [ ] **3. Prove page saves on Drive and Dropbox.** Add page-keyed reservations, atomic authorization across both windows and purchased balance, and a reconciler for unknown operations. Replay the example in E3. Test daily and monthly exhaustion independently, releases across both boundaries, and concurrent last-credit spends. Verify that three purchased saves on Drive leave two on Dropbox, a multi-recipe page spends one unit, and partial writes and lost responses settle once. Re-grab a previously saved source with a changed title, then re-grab it unchanged. Verify the same file identity, original creation date, notes and tags, and one charge for the verified update. Verify that a retry after a lost response is free, that a deleted file or missing `extracted_at` charges one credit, and that exact lookups find a file written seconds earlier on both providers. Verify that a changed page fingerprint re-extracts, a matching one reuses the cache, and a markup-only change costs no credit. Verify that unchanged results from both cache hits and fresh extraction are free before three months and use one credit at or after the boundary. Cover unknown extraction age, files saved before tagging, cache eviction, and concurrent refreshes. Cover changed payload, timeout after commit, name collision, missing recipe, permission loss, and refund races. Preserve existing API compatibility.
- [ ] **4. Add expiring subscriptions.** Resolve paid access from authoritative grants and cover exact expiry, late renewal, cancellation, temporary grace, stale notifications and a remaining manual or provider grant. Confirm old Firebase tokens cannot extend an expired grant before enabling subscription checkout.
- [ ] **5. Expand after the pilot.** Add Play purchase verification and acknowledgement with a recoverable post-grant step. Keep recurring prices and finite paid-tier quotas outside the storage decision.

Use Java 25 for backend validation. Run `./gradlew :cookbook:test` and `./gradlew :cookbook:intTest` with the approved test environment, plus the emulator and sandbox scenarios above. Before live sales, confirm the pack price, reversal policy, checkout rollout, and approved merchant setup. Publish purchase eligibility clearly during the pilot.

## Review rulings

- Accepted both pilots’ recommendation to retain Firestore and require a stable save identity. On December 8, 2026 the stable identity changed from a client save ID to a server-side page key, so clients need no change. Billing is scoped to the account and the page. Recovery tracks the files produced by that page.
- Rejected title-based verification, automatic release by age, fixed per-document throughput assumptions, and deliberately tolerating lost or double credits. A conflict requests verification. A timeout keeps the operation recoverable. Measured contention can reopen the DB decision.
- The product requirement supersedes the initial Drive-only, single-output pilot proposal. Both providers must pass recovery tests, and one page save can produce multiple files for one credit.
- December 8, 2026: SAR stores no per-user recipe index, copy, or history. A Cloud Storage copy and a Firestore index were rejected because the user owns the recipes and their storage. A 24-hour save record was dropped unless lookup testing shows it is needed.

## Implementation decisions

Choices made on December 8, 2026 that the sections above leave open.

- Page keys are domain-separated: SHA-256 of `url\n` plus the normalized URL, or `content\n` plus the submitted text. A page key never equals a `recipe_store` document ID.
- `POST /v1/recipes/custom` keys the page by the submitted text, even when the request includes a URL.
- Taking over an expired reservation issues a new operation ID, so a settle from the stale holder fails. The reservation keeps its original `authorizedAt` and quota windows.
- A ledger entry holds `type`, `funding`, `amount` (1 for free or purchased funding), the day and month window keys, `authorizedAt` and `settledAt`. It holds no page key. The store can still record `UNLIMITED` funding with amount 0, but the save path no longer writes such entries, because PRO and ENTERPRISE skip billing.
- `source_hash` also leaves out `schema_version`, `recipe_version` and `metadata.source`, which SAR sets. It ignores null and empty values, so the hash survives a YAML round trip.
- `extracted_at` is written in whole UTC seconds.
- New Dropbox files are named `<title>--<key10>[-n].yaml` to keep file names readable (lead's decision). The path needs the title, so it cannot be derived from the page key alone. A page's files are found with `list_folder`, following the cursor, plus a name match, not with `get_metadata`. That costs one call per 2,000 files in the folder.
- Every Drive recipe file gets `sarOutput`, starting at 1, including single-recipe pages. Drive file names are unchanged.
- A save now carries over the overwritten file's `date_created`. Before this change it carried over only user tags and notes.

Decisions made on December 15–16, 2026 while wiring billing into the save path (`feat/billing-save-path`):

- D-a (user, December 16): FREE recipe quota is 2 a day and 10 a month in UTC windows (`ENTITLEMENT_FREE_RECIPE_DAILY` default 2, new `ENTITLEMENT_FREE_RECIPE_MONTHLY` default 10). PRO and ENTERPRISE stay unlimited; other operations keep their limits.
- D-b (user, December 16): Dropbox keeps the `--<key10>[-n]` page-key suffix on new files.
- D-c (user, December 16): a title-only Dropbox file (`<title>.yaml`) is claimed only when the `source` URL inside it normalizes to the same page key. It is rewritten as `<title>--<key10>[-n].yaml`, keeping its `date_created`, notes and tags, and the old file is then deleted. Otherwise it is left untouched and a new suffixed file is written. This replaces the December 8 rule that kept title-only names.
- A request that finds the page's reservation open (JOIN) writes nothing (lead's ruling). It polls the reservation (`join-poll-ms`, 1 s) until it is settled or expired, for up to `join-wait-ms` (60 s), then starts over from `reserve` like a client retry: free when the holder's files are unchanged and recent, charged otherwise. Still open after the wait: 503, nothing written.
- PRO and ENTERPRISE bypass billing (lead's decision): no reservation, no ledger entry, no settle, as they skipped the quota check before. A billing outage never refuses their saves.
- Recipe-save billing has its own timeout, `entitlement.timeouts.billing-ms` (3000 ms, lead's decision), instead of the 1000 ms `increment-ms`. A reserve timeout returns 503; a settle timeout is logged and leaves the reservation to expire.
- Every FREE reserve also reads the purchased balance, so each disposition reports the quota left for the `X-Quota-*` headers. After a release the headers show the returned unit.
- A failure is definitive only before any write, or when the first write is rejected with an HTTP 4xx other than 408 or 429. That releases the unit. Timeouts, 5xx and partial writes keep the reservation until it expires.
- No recipe, an extraction error and a missing storage folder cost nothing. The old aspect charged every request.
- Two tagged files for one output are ambiguous, so that output is treated as new and written by title.
- A matched Drive file is updated in place with a media upload, keeping its name and tags even when the title changed. A matched Dropbox file is updated at its current path.
- A genuinely new output on Drive still overwrites a same-named file in the folder, as before page tags, and tags it.
- A URL that `java.net.URI` cannot parse still answers 500, the status it had before this branch (generic handler). It now fails while deriving the page key, before any billing call; the old aspect had charged quota first.
- The three-month rule compares with the previous file's `extracted_at`. Refreshing the extraction before settling an old page waits for cache fingerprinting.
- A matched file counts as a previous save only if its storage modification time (Drive `modifiedTime`, Dropbox `server_modified`) is more than 5 seconds before the reservation's `authorizedAt` (lead's ruling; the margin covers Dropbox's whole-second `server_modified` and clock skew). A file modified later was written under this reservation, for example an ambiguous write that landed before a takeover, so the page is charged. `extracted_at` is not used for this, because a cache hit carries an older extraction time.

Decisions made on December 26, 2026 for the purchase core (`feat/credit-purchases`):

- Each purchase has a server-made ID and stores the pack's size when it starts, so changing a pack later does not change a purchase in progress.
- The payment, not the purchase, is what can be used once. Its record is keyed by a hash of the provider and the provider's transaction ID and is shared by all accounts, so a token sent for a second purchase or by a second user is refused.
- `PAID` is final and wins over `DECLINED` and `CANCELED`, because a late payment means the user's money was taken. Refunds will be separate records.
- A purchase's ledger entry is keyed by the purchase ID and holds `type` (`PURCHASE`), `funding`, `amount` (the number of credits) and `settledAt`.
- The provider is called outside the transaction, and a repeated confirmation is safe. If the provider fails to start a checkout, the purchase stays pending and is never paid.
- Left for the real provider: refunds that arrive before their purchase, a second payment for one purchase, and acknowledging Google Play purchases after the credits are added.

Decisions for the fake provider and the endpoints (`feat/fake-purchases`, December 26, 2026):

- Credits are bought only in the app; the extension shows the balance (owner).
- Fake payments work only for listed user IDs and the list is empty by default (owner). The app's development and production builds use one server, so an open fake would give everyone free credits.
- A provider decides who may buy through it. Someone it does not serve gets an empty pack list and cannot start a purchase. A user taken off the fake's list cannot finish a purchase started earlier.
- The app never says that a purchase is paid: it sends the payment screen's result as `proof` and shows the state the server returns. The fake accepts the user's choice as the proof, which is why it must stay closed.
- One pack: `credits_5`. The API returns no price until there is a real provider.
