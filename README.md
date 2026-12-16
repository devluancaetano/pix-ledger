# pix-ledger

[![ci](https://github.com/devluancaetano/pix-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/devluancaetano/pix-ledger/actions/workflows/ci.yml)

A serverless, Pix-style instant transfer ledger on AWS: atomic transfers, safe retries through idempotency keys, asynchronous fraud scoring and a daily reconciliation job.

It was built to explore the hard parts of moving money (consistency, retries, auditability) with managed AWS services and nothing to patch or scale by hand.

```mermaid
flowchart LR
    client([Client]) -->|JWT| apigw[API Gateway<br/>Cognito authorizer<br/>schema validation + throttling]
    apigw --> ledger["Ledger core<br/>Java 21 + SnapStart"]
    ledger -->|TransactWriteItems| ddb[(DynamoDB<br/>single table)]
    ddb -->|Streams<br/>filter: new TRANSFER| risk["Risk scoring<br/>Python"]
    risk -->|RISK item| ddb
    risk -->|score ≥ 70| sns[[SNS alerts]]
    cron([EventBridge<br/>daily 03:00 BRT]) --> recon["Reconciliation<br/>Python"]
    recon -->|read| ddb
    recon -->|JSON report| s3[(S3)]
    recon -->|mismatch| sns
```

## Why three languages

Each language sits where it is the natural choice, not to show off a list.

| Component | Language | Why |
|---|---|---|
| Ledger core: transfers, balances, idempotency | **Java 21** | The language of most banking back ends. Strong typing and `BigDecimal` where a bug costs money. Lambda SnapStart removes most of Java's cold-start penalty. |
| Fraud scoring and reconciliation | **Python** | Data-oriented, rule-heavy code that changes often; the rules are pure functions that are trivial to test. Python is also where a future ML model would live. |
| Infrastructure and API contract | **TypeScript (AWS CDK)** | One typed program defines every resource, packages Java and Python functions side by side, and declares the request schemas API Gateway validates. |

## Design decisions

**One transaction per transfer.** A single DynamoDB `TransactWriteItems` call writes six items: the idempotency record, the debit, the credit, the transfer and one statement line per side. Either all of them are written or none are, so there is never a debit without its credit.

**No negative balances, no read-then-write race.** The debit carries the condition `balanceCents >= :amount`, so DynamoDB checks the funds at write time. Two concurrent transfers cannot both spend the same money.

**Safe retries.** `POST /transfers` requires an `Idempotency-Key` header (scoped per user, kept for 24 h):

- the same key with the same body returns the original transfer (`200`, `Idempotent-Replayed: true`) and charges nothing;
- the same key with a different body is rejected (`409 IDEMPOTENCY_CONFLICT`);
- a concurrent-update conflict returns `409 CONCURRENT_UPDATE`, and the client can retry with the same key because nothing was written.

**Money is never a float.** Amounts travel as decimal strings (`"150.25"`), are parsed with `BigDecimal` and stored as whole cents (`long`).

**No account enumeration.** An account that exists but belongs to someone else answers `404`, exactly like one that does not exist.

**Every balance change leaves a statement entry.** That is what makes the daily reconciliation possible: for every account, `balance == Σ entries`. Mismatches are written to S3 and sent to SNS.

**Asynchronous risk scoring.** Scoring runs from DynamoDB Streams, so it never adds latency to a transfer. An event filter delivers only newly inserted transfers, so other writes cost no invocations. The handler reports partial batch failures, retried records go to a DLQ, and a conditional write keeps stream redeliveries from producing duplicate alerts.

| Rule | Points |
|---|---|
| Amount ≥ R$ 5.000 | +40 |
| Amount ≥ R$ 1.000 between 22:00 and 06:00 (São Paulo time) | +30 |
| 5 or more debits from the same account within 10 minutes | +40 |

An alert fires at a score of 70 or more.

**A single Java Lambda behind all routes.** It gives one SnapStart snapshot and one warm pool. UUIDs are generated per request, never during init, so restored snapshots never share random state.

**SnapStart plus priming.** SnapStart restores only what init prepared. With only the DynamoDB client built during init, the first request after a restore still loaded the SDK, Jackson and the routing code. The handler now primes itself during init with two harmless requests for an account that does not exist (they stop at a `GetItem` that finds nothing). First measurements from the CloudWatch `REPORT` lines (Java 21, 1024 MB, us-east-2):

| | SnapStart only (2 cold starts) | SnapStart + priming (1 cold start) |
|---|---|---|
| Restore Duration | 568 to 650 ms | 685 ms |
| First request Duration | 1,456 to 2,686 ms | 615 ms |

**Cheap to run and hard to run up a bill.** Every resource is pay-per-use. API Gateway rejects invalid bodies and missing headers before a Lambda is invoked, the stage is throttled to 10 req/s, logs are kept for a week, and an optional monthly budget e-mails you at 80 % of US$ 5.

## API

All routes require a Cognito ID token in the `Authorization` header.

| Method | Path | Description |
|---|---|---|
| `POST` | `/accounts` | Open an account for the caller |
| `GET` | `/accounts/{accountId}` | Balance |
| `POST` | `/accounts/{accountId}/deposits` | Sandbox deposit, max 10000.00: `{"amount":"100.00"}` |
| `GET` | `/accounts/{accountId}/statement?limit=20` | Statement, newest first |
| `POST` | `/transfers` | Header `Idempotency-Key`; body `{"fromAccountId","toAccountId","amount","description"}` |

## Repository layout

```
services/ledger-java/   Java 21 ledger core: domain, application services, DynamoDB adapter, Lambda handler
services/risk-python/   Python risk scoring (Streams) and daily reconciliation (EventBridge)
infra/                  AWS CDK app in TypeScript
scripts/demo.sh         End-to-end demo against a deployed stack
```

## Running the tests

```bash
mvn -f services/ledger-java/pom.xml verify          # Java: domain, idempotency and API tests
pip install -r services/risk-python/requirements-dev.txt
python -m pytest services/risk-python               # Python: rules, plus handlers against moto
cd infra && npm ci && npm test                      # CDK: assertions on the synthesized template
```

GitHub Actions runs all three on every push.

## Deploying

You need an AWS account with the CLI configured, Node 22, Java 21 with Maven, and Python 3.13 for the tests.

```bash
mvn -f services/ledger-java/pom.xml package         # builds services/ledger-java/target/ledger.jar
cd infra
npm ci
npx cdk bootstrap                                   # once per account and region
npx cdk deploy -c alertEmail=you@example.com        # e-mail is optional: alerts + budget warning
```

Confirm the SNS subscription e-mail AWS sends you. Then run the demo (Linux, macOS, WSL or Git Bash; needs `jq`):

```bash
./scripts/demo.sh
```

To delete everything:

```bash
npx cdk destroy
```

## Roadmap

- Scheduled transfers (Pix Agendado) with EventBridge Scheduler
- Refunds as a Step Functions saga
- A GSI for listing transfers by account, plus pagination on statements
- CloudWatch dashboard and alarms on DLQ depth and 5xx rate
