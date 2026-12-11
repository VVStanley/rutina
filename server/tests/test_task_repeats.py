from datetime import date

import pytest

from rutina.features.tasks.service import TaskDateError, next_repeat_date
from rutina.features.tasks.types import TaskRepeat


@pytest.mark.parametrize(
    ("completed", "repeat", "expected"),
    [
        (date(2026, 1, 31), TaskRepeat.ONE_MONTH, date(2026, 2, 28)),
        (date(2028, 1, 31), TaskRepeat.ONE_MONTH, date(2028, 2, 29)),
        (date(2027, 2, 28), TaskRepeat.ONE_MONTH, date(2027, 3, 28)),
        (date(2026, 3, 10), TaskRepeat.TWO_MONTHS, date(2026, 5, 10)),
        (date(2026, 11, 30), TaskRepeat.THREE_MONTHS, date(2027, 2, 28)),
        (date(2027, 8, 31), TaskRepeat.SIX_MONTHS, date(2028, 2, 29)),
        (date(2028, 2, 29), TaskRepeat.ONE_YEAR, date(2029, 2, 28)),
    ],
)
def test_repeat_date(completed: date, repeat: TaskRepeat, expected: date) -> None:
    assert next_repeat_date(completed, repeat) == expected


def test_repeat_cannot_overflow_the_supported_calendar() -> None:
    with pytest.raises(TaskDateError):
        next_repeat_date(date.max, TaskRepeat.ONE_MONTH)
