"""Handlers against moto's in-memory AWS, with items shaped exactly as the Java ledger writes them."""
import importlib
import json

import boto3
import pytest
from boto3.dynamodb.types import TypeSerializer
from moto import mock_aws

REGION = "us-east-2"
TABLE = "ledger-test"
BUCKET = "reports-test"


@pytest.fixture
def aws(monkeypatch):
    monkeypatch.setenv("AWS_DEFAULT_REGION", REGION)
    monkeypatch.setenv("AWS_ACCESS_KEY_ID", "testing")
    monkeypatch.setenv("AWS_SECRET_ACCESS_KEY", "testing")
    with mock_aws():
        ddb = boto3.resource("dynamodb", region_name=REGION)
        table = ddb.create_table(
            TableName=TABLE,
            KeySchema=[{"AttributeName": "PK", "KeyType": "HASH"}, {"AttributeName": "SK", "KeyType": "RANGE"}],
            AttributeDefinitions=[{"AttributeName": "PK", "AttributeType": "S"},
                                  {"AttributeName": "SK", "AttributeType": "S"}],
            BillingMode="PAY_PER_REQUEST",
        )
        boto3.client("s3", region_name=REGION).create_bucket(
            Bucket=BUCKET, CreateBucketConfiguration={"LocationConstraint": REGION})
        sns = boto3.client("sns", region_name=REGION)
        topic = sns.create_topic(Name="alerts")["TopicArn"]
        sqs = boto3.client("sqs", region_name=REGION)
        queue_url = sqs.create_queue(QueueName="alerts-inbox")["QueueUrl"]
        queue_arn = sqs.get_queue_attributes(QueueUrl=queue_url, AttributeNames=["QueueArn"])["Attributes"]["QueueArn"]
        sns.subscribe(TopicArn=topic, Protocol="sqs", Endpoint=queue_arn)
        monkeypatch.setenv("TABLE_NAME", TABLE)
        monkeypatch.setenv("REPORT_BUCKET", BUCKET)
        monkeypatch.setenv("ALERT_TOPIC_ARN", topic)
        yield {"table": table, "sqs": sqs, "queue_url": queue_url}


def alerts(aws):
    messages = aws["sqs"].receive_message(QueueUrl=aws["queue_url"], MaxNumberOfMessages=10).get("Messages", [])
    return [json.loads(m["Body"]) for m in messages]


def put_account(table, account_id, balance):
    table.put_item(Item={"PK": f"ACCOUNT#{account_id}", "SK": "META", "entityType": "ACCOUNT",
                         "accountId": account_id, "ownerId": "u", "balanceCents": balance,
                         "version": 0, "createdAt": "2026-12-10T00:00:00Z"})


def put_entry(table, account_id, ref, entry_type, amount, at):
    table.put_item(Item={"PK": f"ACCOUNT#{account_id}", "SK": f"ENTRY#{at}#{ref}", "entityType": "ENTRY",
                         "accountId": account_id, "referenceId": ref, "entryType": entry_type,
                         "amountCents": amount, "createdAt": at})


def stream_record(transfer_id, amount, at, seq="1"):
    ser = TypeSerializer()
    image = {"PK": f"TRANSFER#{transfer_id}", "SK": "TRANSFER", "entityType": "TRANSFER",
             "transferId": transfer_id, "fromAccountId": "a", "toAccountId": "b",
             "amountCents": amount, "description": "", "createdAt": at}
    return {"eventID": seq, "eventName": "INSERT",
            "dynamodb": {"SequenceNumber": seq, "NewImage": {k: ser.serialize(v) for k, v in image.items()}}}


def test_risky_transfer_is_flagged_once_even_if_the_stream_redelivers(aws):
    import risk_handler
    importlib.reload(risk_handler)
    at = "2026-12-10T03:30:00.123456789Z"  # 00:30 in Sao Paulo
    put_entry(aws["table"], "a", "tx-1", "DEBIT", 600_000, at)

    record = stream_record("tx-1", 600_000, at)
    assert risk_handler.handler({"Records": [record, record]}, None) == {"batchItemFailures": []}

    risk = aws["table"].get_item(Key={"PK": "RISK#tx-1", "SK": "RISK"})["Item"]
    assert risk["score"] == 70
    assert len(alerts(aws)) == 1


def test_velocity_counts_only_recent_debits_of_the_source(aws):
    import risk_handler
    importlib.reload(risk_handler)
    for i in range(5):
        put_entry(aws["table"], "a", f"tx-{i}", "DEBIT", 100, f"2026-12-10T15:0{i}:00Z")
    put_entry(aws["table"], "a", "old", "DEBIT", 100, "2026-12-10T14:00:00Z")
    put_entry(aws["table"], "a", "dep", "DEPOSIT", 100, "2026-12-10T15:01:30Z")
    assert risk_handler.count_recent_debits(
        "a", risk_handler.parse_instant("2026-12-10T15:04:00Z"), "2026-12-10T15:04:00Z") == 5


def test_bad_record_is_reported_without_failing_the_batch(aws):
    import risk_handler
    importlib.reload(risk_handler)
    good = stream_record("tx-ok", 1_000, "2026-12-10T15:00:00Z", seq="10")
    bad = {"eventID": "11", "dynamodb": {"SequenceNumber": "11", "NewImage": {}}}
    assert risk_handler.handler({"Records": [good, bad]}, None) == {"batchItemFailures": [{"itemIdentifier": "11"}]}


def test_reconciliation_writes_report_and_alerts_on_mismatch(aws):
    import reconciliation_handler
    importlib.reload(reconciliation_handler)
    put_account(aws["table"], "a", 7000)
    put_entry(aws["table"], "a", "d1", "DEPOSIT", 10000, "2026-12-10T10:00:00Z")
    put_entry(aws["table"], "a", "t1", "DEBIT", 3000, "2026-12-10T11:00:00Z")
    put_account(aws["table"], "broken", 999)

    result = reconciliation_handler.handler({}, None)

    assert result["ok"] is False
    body = boto3.client("s3", region_name=REGION).get_object(Bucket=BUCKET, Key=result["report"])["Body"].read()
    report = json.loads(body)
    assert report["accountsChecked"] == 2
    assert [m["account_id"] for m in report["mismatches"]] == ["broken"]
    assert len(alerts(aws)) == 1
