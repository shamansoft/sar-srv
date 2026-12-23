# Monitoring & Alerts

This document describes monitoring, logging, and alerting for the cookbook service deployed on Google Cloud Run.

## Health Checks

### Deployment Health Check

**Built into CI/CD workflow**:
```yaml
- name: Test deployment
  run: |
    echo "Testing health endpoint..."
    for i in {1..30}; do
      if curl -f ${{ steps.deploy.outputs.URL }}/actuator/health; then
        echo "Health check passed!"
        exit 0
      fi
      echo "Attempt $i/30 failed, retrying in 10s..."
      sleep 10
    done
    echo "Health check failed after 30 attempts"
    exit 1
```

**Why 30 retries**: Native GraalVM images can take 30-60 seconds to start up.

### Cloud Run Health Checks

Configured in sar-infra `cloudrun.tf`: a **startup probe** on `/actuator/health` (first check after 2 s, then every
second, up to 60 times). There is no liveness probe.

### Manual Health Check

Test the deployed service:

```bash
# Get service URL
CLOUD_RUN_URL=$(gcloud run services describe cookbook \
  --region=us-west1 \
  --project=kukbuk-tf \
  --format='value(status.url)')

# Test health endpoint
curl -f "$CLOUD_RUN_URL/actuator/health"

# Expected response:
# {"status":"UP"}
```

### Health Check Endpoints

Spring Boot Actuator provides several health endpoints:

| Endpoint | Purpose | Authentication |
|----------|---------|----------------|
| `/actuator/health` | Overall service health | Public |
| `/actuator/health/liveness` | Liveness check | Public |
| `/actuator/health/readiness` | Readiness check | Public |
| `/actuator/info` | Application info | Public |

No other endpoint is exposed in production: `/actuator` needs no login.

## Logging

### View Logs from GitHub Actions

During deployment, GitHub Actions shows real-time logs:

1. Go to **Actions** tab in GitHub
2. Click on the latest workflow run
3. Expand steps to see detailed logs

### View Cloud Run Service Logs

**Using gcloud CLI**:

```bash
# View recent logs (last 100 entries)
gcloud run services logs read cookbook \
  --region=us-west1 \
  --project=kukbuk-tf \
  --limit=100

# View logs from last hour
gcloud run services logs read cookbook \
  --region=us-west1 \
  --project=kukbuk-tf \
  --limit=200 \
  --format="table(timestamp,severity,textPayload)"

# Follow logs in real-time
gcloud run services logs tail cookbook \
  --region=us-west1 \
  --project=kukbuk-tf

# Filter for errors only
gcloud logging read "resource.type=cloud_run_revision AND severity>=ERROR" \
  --project=kukbuk-tf \
  --limit=50 \
  --format=json
```

**Using Cloud Console**:

1. Go to [Cloud Run Console](https://console.cloud.google.com/run)
2. Select the `cookbook` service
3. Click **LOGS** tab
4. Use filters to narrow down:
   - Severity: Error, Warning, Info
   - Time range
   - Text search

### Log Levels

The application uses standard log levels:

| Level | Purpose | Example |
|-------|---------|---------|
| ERROR | Application errors | Failed to extract recipe |
| WARN | Warnings, recoverable issues | Retry attempt 3 of 5 |
| INFO | Normal operations | Recipe extracted successfully |
| DEBUG | Detailed debugging info | Request payload: {...} |

### Log Format

Application logs are plain text from slf4j-simple, at INFO in production. Cloud Logging gives them **no severity**, so
`severity>=ERROR` matches only failed requests and usage events. To find application errors, search the text:

```bash
gcloud logging read 'resource.type="cloud_run_revision" AND textPayload:"] ERROR "' --project=kukbuk-tf --freshness=1d
```

An ERROR line is not always a fault of ours: a caller with a bad token logs one too.

Usage events are JSON lines with a severity and a trace: see [metrics.md](../metrics.md).

### Useful Log Queries

**Find all errors in last 24 hours**:
```bash
gcloud logging read "resource.type=cloud_run_revision \
  AND severity>=ERROR \
  AND timestamp>=\"$(date -u -d '24 hours ago' '+%Y-%m-%dT%H:%M:%SZ')\"" \
  --project=kukbuk-tf \
  --format=json
```

**Find slow requests (>5 seconds)**:
```bash
gcloud logging read "resource.type=cloud_run_revision \
  AND httpRequest.latency>\"5.0s\"" \
  --project=kukbuk-tf \
  --limit=20
```

### Infrastructure Deployment Logs

Infrastructure runs in [shamansoft/sar-infra](https://github.com/shamansoft/sar-infra). View logs there:

```bash
# View deployment output from CI/CD
# Go to shamansoft/sar-infra → GitHub Actions → deploy run → tofu apply step
```

## Metrics

### Built-in Cloud Run Metrics

View in [Cloud Console → Cloud Run → cookbook → Metrics](https://console.cloud.google.com/run/detail/us-west1/cookbook/metrics):

**Request Metrics**:
- Request count
- Request latency (p50, p95, p99)
- Error rate (4xx, 5xx)

**Resource Metrics**:
- CPU utilization
- Memory utilization
- Container instance count
- Billable container time

**Startup Metrics**:
- Cold start count
- Cold start latency

### Usage Metrics

Cache hits, model use, cleaning strategies and save results: see [metrics.md](../metrics.md).

### View Metrics with gcloud

```bash
# CPU utilization
gcloud monitoring time-series list \
  --filter='metric.type="run.googleapis.com/container/cpu/utilizations"' \
  --project=kukbuk-tf

# Request count
gcloud monitoring time-series list \
  --filter='metric.type="run.googleapis.com/request_count"' \
  --project=kukbuk-tf
```

## Alerts

Defined in sar-infra `monitoring/` and applied by hand (see its README). At most one email per hour, for:

- a usage event with severity `ERROR`: a storage write failed, the model key or quota is broken, or a recipe page gave no
  recipe;
- a save that timed out (504), or any 5xx from another `/v1/` endpoint. A save that ends in another 5xx without an event,
  such as a crash of the instance, sends no email.

Billing budgets of $1 and $5 a month exist on the billing account. There is no uptime check: it would keep the instance awake, and the health
endpoint tests neither Gemini nor Drive.

## Dashboards

### Cloud Run Dashboard

View built-in dashboard:
1. Go to [Cloud Run Console](https://console.cloud.google.com/run)
2. Select `cookbook` service
3. View **METRICS** tab

Shows:
- Request count over time
- Latency distribution
- Instance count
- Error rates

### Save-A-Recipe Dashboard

[Cloud Monitoring → Dashboards](https://console.cloud.google.com/monitoring/dashboards?project=kukbuk-tf) →
"Save-A-Recipe": cache outcomes, cleaning strategies, model calls and tokens, save results, failed events.

### GitHub Actions Dashboard

Monitor CI/CD pipeline:
1. Go to repository **Actions** tab
2. View workflow runs
3. Filter by status (success, failure)
4. Track deployment frequency

## Observability Best Practices

### 1. Metrics Cardinality

Keep metric labels low-cardinality:
- ✅ Good: `language=en`, `status=success`
- ❌ Bad: `user_id=12345`, `url=/api/recipes/abc123`

### 2. Log Retention

Configure log retention policies:

```bash
# Set retention to 30 days
gcloud logging sinks update _Default \
  --log-filter='resource.type="cloud_run_revision"' \
  --retention-days=30 \
  --project=kukbuk-tf
```

## Troubleshooting Workflows

### Deployment Failed

1. Check GitHub Actions logs
2. Look for failed step (test, build, deploy)
3. Review error message
4. Check relevant service (GCP, Docker Registry)

### Service Returning 500 Errors

1. Check Cloud Run logs for errors
2. Look for stack traces
3. Check external dependencies (Gemini API, Firestore)
4. Verify secrets are accessible

### High Latency

1. Check Cloud Run metrics for CPU/memory bottlenecks
2. Review slow query logs
3. Check external API latency (Gemini)
4. Consider scaling up resources

### Out of Memory

1. Check memory usage metrics
2. Review logs for OOM errors
3. Increase Cloud Run memory limit:
   ```bash
   # Edit cloudrun.tf in shamansoft/sar-infra to increase memory
   # resources { limits { memory = "1Gi" } }
   # Then trigger a deploy: gh workflow run deploy.yml -R shamansoft/sar-infra
   ```

## Notifications (Optional - Not Yet Implemented)

### Recommended Notification Channels

1. **Slack** - For team notifications
2. **Email** - For less urgent alerts
3. **PagerDuty** - For critical production issues
4. **GitHub** - For deployment events

### Example: Slack Notification on Deployment

Add to GitHub Actions workflow:

```yaml
- name: Notify Slack on Success
  if: success()
  uses: slackapi/slack-github-action@v1
  with:
    webhook-url: ${{ secrets.SLACK_WEBHOOK }}
    payload: |
      {
        "text": "✅ Deployment v${{ steps.version.outputs.VERSION }} succeeded",
        "blocks": [
          {
            "type": "section",
            "text": {
              "type": "mrkdwn",
              "text": "*Deployment Successful*\n\nVersion: `${{ steps.version.outputs.VERSION }}`\nService: cookbook\nURL: ${{ steps.deploy.outputs.URL }}"
            }
          }
        ]
      }

- name: Notify Slack on Failure
  if: failure()
  uses: slackapi/slack-github-action@v1
  with:
    webhook-url: ${{ secrets.SLACK_WEBHOOK }}
    payload: |
      {
        "text": "❌ Deployment failed",
        "blocks": [
          {
            "type": "section",
            "text": {
              "type": "mrkdwn",
              "text": "*Deployment Failed*\n\nWorkflow: ${{ github.workflow }}\nRun: ${{ github.run_id }}"
            }
          }
        ]
      }
```

## Cost Monitoring

### Track Cloud Run Costs

```bash
# View billing for Cloud Run
gcloud billing accounts list

# View current month costs
gcloud alpha billing budgets list --billing-account=BILLING_ACCOUNT_ID

# Set up cost alert (recommended)
gcloud alpha billing budgets create \
  --billing-account=BILLING_ACCOUNT_ID \
  --display-name="Cloud Run Monthly Budget" \
  --budget-amount=100USD \
  --threshold-rule=percent=50 \
  --threshold-rule=percent=90 \
  --threshold-rule=percent=100
```

### Cost Optimization Tips

1. **Right-size resources** - Don't over-provision CPU/memory
2. **Enable concurrency** - Handle multiple requests per instance
3. **Use minimum instances wisely** - Avoid keeping instances always running
4. **Monitor cold starts** - Balance cost vs. cold start frequency

## Related Documents

- [Deployment Strategy](./strategy.md)
- [Rollback Procedures](./rollback.md)
- [Production Readiness](./production-readiness.md)
