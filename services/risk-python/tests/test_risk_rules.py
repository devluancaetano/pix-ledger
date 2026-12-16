from datetime import datetime, timezone

from risk_rules import TransferEvent, assess, is_night_in_brazil, parse_instant


def event(amount_cents: int, when: str) -> TransferEvent:
    return TransferEvent("tx-1", "acc-a", "acc-b", amount_cents, parse_instant(when))


def test_small_daytime_transfer_is_clean():
    result = assess(event(5_000, "2026-12-10T15:00:00Z"), recent_debits_from_source=1)
    assert result.score == 0
    assert not result.should_alert


def test_night_is_measured_in_sao_paulo_time():
    # 02:00 UTC is 23:00 in Sao Paulo (UTC-3); 12:00 UTC is 09:00.
    assert is_night_in_brazil(datetime(2026, 12, 10, 2, 0, tzinfo=timezone.utc))
    assert not is_night_in_brazil(datetime(2026, 12, 10, 12, 0, tzinfo=timezone.utc))


def test_high_value_at_night_alerts():
    result = assess(event(600_000, "2026-12-10T03:30:00Z"), recent_debits_from_source=1)
    assert result.reasons == ["high_value", "night_time_value"]
    assert result.score == 70
    assert result.should_alert


def test_velocity_alone_does_not_alert_but_adds_up():
    assert assess(event(1_000, "2026-12-10T15:00:00Z"), 5).score == 40
    combined = assess(event(150_000, "2026-12-10T01:00:00Z"), 6)
    assert combined.reasons == ["night_time_value", "velocity"]
    assert combined.should_alert


def test_score_is_capped_at_100():
    assert assess(event(900_000, "2026-12-10T04:00:00Z"), 10).score == 100


def test_parses_java_instants_with_nanoseconds():
    parsed = parse_instant("2026-12-10T12:00:00.123456789Z")
    assert parsed == datetime(2026, 12, 10, 12, 0, 0, 123456, tzinfo=timezone.utc)
    assert parse_instant("2026-12-10T12:00:00Z").tzinfo is not None
