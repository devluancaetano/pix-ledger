"""
DynamoDB Streams consumer: scores every new TRANSFER item.
High-risk transfers get a RISK# item in the table and an SNS alert.
The stream filter in the CDK stack delivers only INSERTs of TRANSFER items.
"""
from __future__ import annotations

import json
import os
from datetime import datetime, timedelta, timezone

import boto3
from boto3.dynamodb.conditions import Attr, Key
from boto3.dynamodb.types import TypeDeserializer

from risk_rules import VELOCITY_WINDOW_MINUTES, TransferEvent, assess, parse_instant

_deserializer = TypeDeserializer()
_table = boto3.resource("dynamodb").Table(os.environ["TABLE_NAME"])
_sns = boto3.client("sns")
_topic_arn = os.environ["ALERT_TOPIC_ARN"]


def handler(event, _context):
    failures = []
    for record in event.get("Records", []):
        try:
            process(record)
        except Exception as exc:  # report this record only; the rest of the batch still counts
            print(json.dumps({"level": "ERROR", "eventID": record.get("eventID"), "error": repr(exc)}))
            failures.append({"itemIdentifier": record["dynamodb"]["SequenceNumber"]})
    return {"batchItemFailures": failures}


def process(record: dict) -> None:
    image = {k: _deserializer.deserialize(v) for k, v in record["dynamodb"]["NewImage"].items()}
    transfer = TransferEvent(
        transfer_id=image["transferId"],
        from_account_id=image["fromAccountId"],
        to_account_id=image["toAccountId"],
        amount_cents=int(image["amountCents"]),
        created_at=parse_instant(image["createdAt"]),
    )
    recent = count_recent_debits(transfer.from_account_id, transfer.created_at, image["createdAt"])
    assessment = assess(transfer, recent)
    print(json.dumps({"level": "INFO", "transferId": transfer.transfer_id,
                      "score": assessment.score, "reasons": assessment.reasons}))
    if not assessment.should_alert:
        return

    # Conditional put makes stream redeliveries harmless: one RISK item and one alert per transfer.
    try:
        _table.put_item(
            Item={
                "PK": f"RISK#{transfer.transfer_id}",
                "SK": "RISK",
                "entityType": "RISK",
                "transferId": transfer.transfer_id,
                "fromAccountId": transfer.from_account_id,
                "score": assessment.score,
                "reasons": assessment.reasons,
                "assessedAt": datetime.now(timezone.utc).isoformat(),
            },
            ConditionExpression="attribute_not_exists(PK)",
        )
    except _table.meta.client.exceptions.ConditionalCheckFailedException:
        return

    _sns.publish(
        TopicArn=_topic_arn,
        Subject=f"[pix-ledger] transfer {transfer.transfer_id} scored {assessment.score}",
        Message=json.dumps({
            "transferId": transfer.transfer_id,
            "fromAccountId": transfer.from_account_id,
            "toAccountId": transfer.to_account_id,
            "amount": f"{transfer.amount_cents / 100:.2f}",
            "score": assessment.score,
            "reasons": assessment.reasons,
        }, indent=2),
    )


def count_recent_debits(account_id: str, created_at: datetime, created_at_raw: str) -> int:
    """Debits from the account in the window, this transfer included."""
    since = created_at - timedelta(minutes=VELOCITY_WINDOW_MINUTES)
    # Entry sort keys are ENTRY#{ISO-8601 instant}#{ref}. A second-precision prefix as the lower
    # bound and the transfer's own raw timestamp as the upper bound keep the range lexicographic.
    lower = "ENTRY#" + since.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S")
    upper = "ENTRY#" + created_at_raw + "#~"
    response = _table.query(
        KeyConditionExpression=Key("PK").eq(f"ACCOUNT#{account_id}") & Key("SK").between(lower, upper),
        FilterExpression=Attr("entryType").eq("DEBIT"),
        Select="COUNT",
    )
    return response["Count"]
