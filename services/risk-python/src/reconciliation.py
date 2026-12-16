"""Pure reconciliation logic: does each account's balance equal the sum of its statement entries?"""
from __future__ import annotations

from dataclasses import asdict, dataclass

SIGN = {"DEBIT": -1, "CREDIT": 1, "DEPOSIT": 1}


@dataclass(frozen=True)
class Mismatch:
    account_id: str
    balance_cents: int
    entries_sum_cents: int

    @property
    def difference_cents(self) -> int:
        return self.balance_cents - self.entries_sum_cents


def entries_sum(entries: list[dict]) -> int:
    return sum(SIGN[e["entryType"]] * int(e["amountCents"]) for e in entries)


def reconcile(accounts: list[dict], entries_by_account: dict[str, list[dict]]) -> dict:
    mismatches = []
    total_balance = 0
    for account in accounts:
        account_id = account["accountId"]
        balance = int(account["balanceCents"])
        total_balance += balance
        computed = entries_sum(entries_by_account.get(account_id, []))
        if computed != balance:
            mismatches.append(Mismatch(account_id, balance, computed))
    return {
        "accountsChecked": len(accounts),
        "totalBalanceCents": total_balance,
        "mismatches": [asdict(m) | {"difference_cents": m.difference_cents} for m in mismatches],
        "ok": not mismatches,
    }
