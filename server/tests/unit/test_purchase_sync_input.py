from datetime import date

import pytest
from pydantic import ValidationError

from rutina.features.purchases.schemas import PurchaseSyncInput


def test_sync_lists_can_cover_every_supported_calendar_month() -> None:
    fields = PurchaseSyncInput.model_json_schema()["properties"]
    for field in ("cursors", "retained_months"):
        assert fields[field]["maxItems"] == date.max.year * 12
    requested = PurchaseSyncInput(retained_months=["0001-01", "9999-12"]).request()
    assert requested.retained_months == [date.min, date(9999, 12, 1)]


@pytest.mark.parametrize("month", ["0000-01", "2026-13", "2026-4"])
def test_sync_rejects_invalid_retained_months(month: str) -> None:
    with pytest.raises(ValidationError):
        PurchaseSyncInput(retained_months=[month])
