#!/usr/bin/env bash
# Deploy the Miru demo stack from AWS CloudShell, then verify it end to end.
# Synthetic data only (Mode=demo). Use a personal AWS account, never an employer's.
#
#   git clone https://github.com/jbyers3/miru
#   bash miru/scripts/deploy-cloudshell.sh
#
# Remove everything later: sam delete --stack-name miru-demo --no-prompts
#
# Optional: SNAPSHOT_BUCKET=<bucket> also publishes a sanitized public snapshot of
# the demo readings to s3://<bucket>/lab/data/miru.json after every run.
set -euo pipefail

STACK="${STACK:-miru-demo}"
REGION="${AWS_REGION:-${AWS_DEFAULT_REGION:-us-east-1}}"
cd "$(dirname "$0")/.."

echo "== Account check"
aws sts get-caller-identity --query '{Account:Account,Identity:Arn}' --output table
echo "Region: $REGION   Stack: $STACK"

echo "== Lambda concurrency check"
LIMIT=$(aws lambda get-account-settings --region "$REGION" --query 'AccountLimit.ConcurrentExecutions' --output text)
echo "Account concurrency limit: $LIMIT"
RESERVED=1
if [ "$LIMIT" -le 100 ]; then
  # New accounts often start at 10, and Lambda keeps at least 100 unreserved,
  # so no function in the account can reserve concurrency yet.
  echo "New-account limit detected; deploying the collector without reserved concurrency."
  RESERVED=0
fi

echo "== Deploying (no build step: Miru uses only the Python standard library)"
sam deploy \
  --template-file template.yaml \
  --stack-name "$STACK" \
  --region "$REGION" \
  --resolve-s3 \
  --capabilities CAPABILITY_IAM \
  --parameter-overrides Mode=demo "CollectorReservedConcurrency=$RESERVED" "SnapshotBucket=${SNAPSHOT_BUCKET:-}" \
  --no-confirm-changeset \
  --no-fail-on-empty-changeset

output() {
  aws cloudformation describe-stacks --stack-name "$STACK" --region "$REGION" \
    --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text
}
API_URL=$(output ApiUrl)
COLLECTOR=$(output CollectorFunction)

echo "== Running the collector once (instead of waiting for the 5-minute schedule)"
aws lambda invoke --function-name "$COLLECTOR" --region "$REGION" \
  --payload '{}' --cli-binary-format raw-in-base64-out /tmp/miru-collect.json >/dev/null
cat /tmp/miru-collect.json; echo
if grep -q errorMessage /tmp/miru-collect.json; then
  echo "Collector returned an error. Check: sam logs --stack-name $STACK --name Collector" >&2
  exit 1
fi

echo "== Unsigned request (should be refused: the API is IAM-only)"
UNSIGNED=$(curl -s -o /dev/null -w "%{http_code}" "$API_URL/api/signals" || true)
echo "HTTP $UNSIGNED"
if [ "$UNSIGNED" != "403" ]; then
  echo "Expected HTTP 403 for an unsigned request; check the API's authorizer." >&2
  exit 1
fi

echo "== Signed (SigV4) requests as your CloudShell identity"
# botocore only (not boto3), so this works in plain CloudShell and in a Shiru venv
PYTHON=python3
python3 -c "import botocore" 2>/dev/null || PYTHON=/usr/bin/python3
"$PYTHON" - "$API_URL" "$REGION" <<'PY'
import json, sys, time, urllib.error, urllib.request
import botocore.session
from botocore.auth import SigV4Auth
from botocore.awsrequest import AWSRequest

api, region = sys.argv[1], sys.argv[2]
creds = botocore.session.get_session().get_credentials().get_frozen_credentials()

def get(path):
    request = AWSRequest(method="GET", url=api + path)
    SigV4Auth(creds, "execute-api", region).add_auth(request)
    req = urllib.request.Request(api + path, headers=dict(request.headers.items()))
    for attempt in range(5):  # a fresh stage can take a few seconds to answer
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read())
        except urllib.error.HTTPError as err:
            if attempt == 4:
                raise SystemExit(f"{path}: HTTP {err.code} {err.read().decode()[:200]}")
            time.sleep(3)

status = get("/api/collectors")
print("collectors:", json.dumps(status))
signals = get("/api/signals")
print(f"signals: {len(signals)} rows")
for row in sorted(signals, key=lambda r: (r["source"], r["resource"], r["metric"])):
    print(f"  {row['status']:<8} {row['source']:<16} {row['resource']:<22} {row['metric']} = {row['value']}{row['unit']}")
PY

echo
echo "Miru is live."
echo "  API:       $API_URL   (GET /api/signals, /api/collectors; SigV4, service execute-api, region $REGION)"
echo "  Collector: $COLLECTOR (runs every 5 minutes)"
echo "  Remove:    sam delete --stack-name $STACK --region $REGION --no-prompts"
