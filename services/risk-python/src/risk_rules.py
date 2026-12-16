"""Pure risk-scoring rules. No AWS imports here, so the rules are trivial to unit test."""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from datetime import timedelta, timezone

# Brazil has had no daylight saving time since 2019, so Sao Paulo is always UTC-3.
# A fixed offset avoids depending on the OS time zone database (missing on Windows
# and not guaranteed in the Lambda runtime).
SAO_PAULO = timezone(timedelta(hours=-3),"America/Sao_Paulo")

HIGH_VALUE_CENTS = 500_000          # R$ 5.000,00
NIGHT_VALUE_CENTS = 100_000         # R$ 1.000,00
NIGHT_START_HOUR, NIGHT_END_HOUR = 22, 6
VELOCITY_WINDOW_MINUTES = 10
VELOCITY_MAX_TRANSFERS = 5
ALERT_THRESHOLD = 70


@dataclass(frozen=True)
class TransferEvent:
    transfer_id: str
    from_account_id: str
    to_account_id: str
    amount_cents: int
    created_at: datetime


@dataclass
class RiskAssessment:
    transfer_id: str
    score: int = 0
    reasons: list[str] = field(default_factory=list)

    @property
    def should_alert(self) -> bool:
        return self.score >= ALERT_THRESHOLD

    def add(self, points: int, reason: str) -> None:
        self.score = min(100, self.score + points)
        self.reasons.append(reason)


def parse_instant(value: str) -> datetime:
    """Parse a Java Instant string ("2026-12-10T12:00:00.123456789Z"), keeping at most microseconds."""
    text = value.strip().replace("Z", "+00:00")
    main, sep, offset = text.partition("+")
    if "." in main:
        seconds, fraction = main.split(".", 1)
        main = f"{seconds}.{fraction[:6].ljust(6, '0')}"
    return datetime.fromisoformat(main + sep + offset)


def is_night_in_brazil(moment: datetime) -> bool:
    hour = moment.astimezone(SAO_PAULO).hour
    return hour >= NIGHT_START_HOUR or hour < NIGHT_END_HOUR


def assess(event: TransferEvent, recent_debits_from_source: int) -> RiskAssessment:
    """
    recent_debits_from_source: debits from the source account in the last
    VELOCITY_WINDOW_MINUTES, including this transfer.
    """
    result = RiskAssessment(event.transfer_id)
    if event.amount_cents >= HIGH_VALUE_CENTS:
        result.add(40, "high_value")
    if event.amount_cents >= NIGHT_VALUE_CENTS and is_night_in_brazil(event.created_at):
        result.add(30, "night_time_value")
    if recent_debits_from_source >= VELOCITY_MAX_TRANSFERS:
        result.add(40, "velocity")
    return result
