# Miru · Java 21

This branch contains a Java implementation of the local service and both AWS Lambda handlers. The Python implementation and root SAM template remain available for comparison. The Java build reuses the existing dashboard HTML. No Python runtime is required by Java.

## Run locally

Use JDK 21 and Maven 3.9+ from the repository root.

```sh
mvn -B -f java/pom.xml clean verify
java -jar java/target/miru.jar --once
java -jar java/target/miru.jar --port 8080 --interval 60
```

Open http://127.0.0.1:8080/ or GET `/api/signals` and `/api/collectors`. The server is loopback-only and unauthenticated. Demo uses 13 synthetic observations. Use `--db PATH` to override the SQLite file. Default paths match Python, so use a separate file when comparing implementations. A failed collector leaves earlier readings intact. One-shot runs exit 1 on collection failure.

For live mode use the vendor environment variables below with `java -jar java/target/miru.jar --mode live --once`. Local CloudWatch uses an HTTPS gateway. Lambda uses the native SDK. HTTPS redirects are refused and responses are capped at 5 MB.

## AWS demo

Build the jar first. With SAM CLI and AWS credentials, deploy **only to a fresh stack** for evaluation. AWS charges may apply.

```sh
sam validate --template-file java/template.yaml
sam deploy --template-file java/template.yaml --guided --stack-name miru-java-demo
```

Choose demo, leave the snapshot bucket empty, and use zero reserved concurrency if required by your account. The template retains IAM authorization, the five-minute schedule and the live-mode secret requirement. See [AWS configuration](AWS-DEPLOY.md) for the secret format. The root deployment script targets Python. Java uses 512 MB functions and individual DynamoDB writes per signal. Validate latency and throughput before live use. The deployment history below refers to Python only.

## Code guide

Start with [Pipeline](java/src/main/java/miru/Pipeline.java) for validation and failure isolation, [Collectors](java/src/main/java/miru/Collectors.java) for HTTPS and TLS, [Main](java/src/main/java/miru/Main.java) for scheduling and HTTP, and [Aws](java/src/main/java/miru/Aws.java) for Lambda entry points. The [tests](java/src/test/java/miru/) use temporary SQLite databases and synthetic metrics without AWS credentials.

---

# Python reference implementation

*Miru* (見る) is Japanese for "to see." It collects signals from security, database and cloud tools so [Shiru](https://github.com/jbyers3/shiru) (知る, "to know") can reason about them: **Miru sees. Shiru knows. Engineers decide.**

AWS edition: scheduled Lambda collectors, DynamoDB latest telemetry and IAM-authenticated API Gateway, defined as code in one AWS SAM template. **Deployed and verified on AWS** in demo mode (December 2026): the collector runs every 5 minutes, anonymous API requests are refused with HTTP 403, and SigV4-signed requests return the latest signals.

```mermaid
flowchart LR
  EB["EventBridge rule<br/>every 5 minutes"] --> C["Collector Lambda"]
  C -->|"latest value per signal"| DB[("DynamoDB")]
  U["Signed caller<br/>(SigV4)"] --> API["API Gateway<br/>AWS_IAM auth"]
  A["Anonymous caller"] -.->|"HTTP 403"| API
  API --> Q["Query Lambda"]
  Q --> DB
```

Deploy your own copy from AWS CloudShell in about 3 minutes, with nothing to install:

```sh
git clone https://github.com/jbyers3/miru
bash miru/scripts/deploy-cloudshell.sh
```

See [AWS deployment](AWS-DEPLOY.md) for the script's checks, cost, the SAM template, Secrets Manager configuration, the native CloudWatch collector, and limitations. Local mode described below remains available.

Python 3.10+; standard library only. The dashboard reads the backend, not hard-coded HTML values.

## Run

`python -m miru` starts a synthetic demo. `python -m miru --mode live --interval 60` enables configured collectors. `--once` collects without serving. Demo/live use separate default SQLite files. Bind is loopback only; no authentication. Do not expose publicly.

## Plug in vendors

Each vendor module extends `RestCollector`. Override `fetch()` for native SDK/auth/pagination and `normalize(payload)` to return `Signal` objects. The default HTTP fetch uses HTTPS and optional bearer credentials; its default `items` response schema is a Miru adapter contract, **not a verified native vendor API schema**. No guessed vendor endpoints are included. Configure each enabled vendor with `PREFIX_ENABLED=1`, `PREFIX_URL`, `PREFIX_PATH`, `PREFIX_TOKEN`, `PREFIX_APPLICATION`. Prefixes: CIPHERTRUST, NORTON, CYBERARK, DYNATRACE, CLOUDWATCH, SQLSERVER. Supply real credentials through a secure runtime mechanism, never commit them.

Example generic proxy or test endpoint:

```sh
export DYNATRACE_ENABLED=1
export DYNATRACE_URL=https://your-approved-gateway.example
export DYNATRACE_PATH=/normalized-metrics
python -m miru --mode live --once
```

Expected adapter-contract response: `{"items":[{"resource":"demo","metric":"latency","value":120,"unit":"ms","status":"healthy"}]}`. For direct Dynatrace calls override headers and normalization for your API version. CloudWatch requires AWS signing/SDK; SQL Server requires a driver and read-only catalog/DMV queries, or approved HTTPS gateways. CyberArk and CipherTrust may need session/token exchange. Norton/Symantec product and API versions vary. These native clients are not implemented. For SQL inventory, expensive queries and long-running queries, emit separate metric rows with safe query identifiers, not raw SQL text. TLS has a real verified socket collector: set TLS_ENABLED=1, TLS_HOST, optional TLS_PORT/TLS_APPLICATION. Certificate verification failures appear as collector errors.

## Pipeline

Collectors -> normalized Signal -> SQLite -> /api/signals -> dashboard. /api/collectors reports latest collection outcomes. A failed collector does not stop others. Stored last-known observations remain available after errors; inspect timestamps and collector status. No retention, production scheduler, retries, pagination, secret vault or multitenant security yet. Keep data synthetic or explicitly authorized. Tests: `python -m unittest discover -s tests -v`.
