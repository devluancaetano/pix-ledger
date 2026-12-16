from decimal import Decimal

from reconciliation import reconcile


def test_balanced_accounts_pass():
    accounts = [
        {"accountId": "a", "balanceCents": Decimal(7000)},
        {"accountId": "b", "balanceCents": Decimal(3000)},
    ]
    entries = {
        "a": [{"entryType": "DEPOSIT", "amountCents": Decimal(10000)},
              {"entryType": "DEBIT", "amountCents": Decimal(3000)}],
        "b": [{"entryType": "CREDIT", "amountCents": Decimal(3000)}],
    }
    report = reconcile(accounts, entries)
    assert report["ok"]
    assert report["totalBalanceCents"] == 10000


def test_reports_the_difference_for_a_broken_account():
    report = reconcile([{"accountId": "a", "balanceCents": 500}],
                       {"a": [{"entryType": "DEPOSIT", "amountCents": 400}]})
    assert not report["ok"]
    assert report["mismatches"] == [
        {"account_id": "a", "balance_cents": 500, "entries_sum_cents": 400, "difference_cents": 100}
    ]


def test_account_without_entries_must_have_zero_balance():
    assert reconcile([{"accountId": "a", "balanceCents": 0}], {})["ok"]
