"""
Daily job (EventBridge schedule): checks every account against its statement,
writes a JSON report to S3 and alerts through SNS when anything does not add up.

The full scan is fine for a portfolio-sized table. In production this would read
from a GSI or an export to S3 instead of scanning the live table.
"""
from __future__ import annotations

import json
import os
from datetime import datetime, timezone

import boto3
from boto3.dynamodb.conditions import Attr, Key

from reconciliation import reconcile

_table = boto3.resource("dynamodb").Table(os.environ["TABLE_NAME"])
_s3 = boto3.client("s3")
_sns = boto3.client("sns")
_bucket = os.environ["REPORT_BUCKET"]
_topic_arn = os.environ["ALERT_TOPIC_ARN"]


def handler(_event, _context):
    accounts = _scan_accounts()
    entries = {a["accountId"]: _entries_of(a["accountId"]) for a in accounts}
    report = reconcile(accounts, entries)
    now = datetime.now(timezone.utc)
    report["generatedAt"] = now.isoformat()

    key = f"reconciliation/{now:%Y/%m/%d}/report.json"
    _s3.put_object(Bucket=_bucket, Key=key, Body=json.dumps(report, indent=2).encode(),
                   ContentType="application/json")
    print(json.dumps({"level": "INFO", "report": key, "ok": report["ok"],
                      "accounts": report["accountsChecked"]}))

    if not report["ok"]:
        _sns.publish(
            TopicArn=_topic_arn,
            Subject="[pix-ledger] reconciliation found mismatches",
            Message=json.dumps({"report": f"s3://{_bucket}/{key}", "mismatches": report["mismatches"]}, indent=2),
        )
    return {"ok": report["ok"], "report": key}


def _scan_accounts() -> list[dict]:
    items, kwargs = [], {"FilterExpression": Attr("entityType").eq("ACCOUNT")}
    while True:
        page = _table.scan(**kwargs)
        items.extend(page["Items"])
        if "LastEvaluatedKey" not in page:
            return items
        kwargs["ExclusiveStartKey"] = page["LastEvaluatedKey"]


def _entries_of(account_id: str) -> list[dict]:
    items, kwargs = [], {
        "KeyConditionExpression": Key("PK").eq(f"ACCOUNT#{account_id}") & Key("SK").begins_with("ENTRY#"),
        "ConsistentRead": True,
    }
    while True:
        page = _table.query(**kwargs)
        items.extend(page["Items"])
        if "LastEvaluatedKey" not in page:
            return items
        kwargs["ExclusiveStartKey"] = page["LastEvaluatedKey"]
