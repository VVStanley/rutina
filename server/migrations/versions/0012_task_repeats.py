"""Add recurring tasks and preserve accepted completion results."""

import sqlalchemy as sa
from alembic import op

revision = "0012_task_repeats"
down_revision = "0011_tasks"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("tasks", sa.Column("repeat", sa.String(12)))
    op.add_column("tasks", sa.Column("previous_task_id", sa.BigInteger()))
    op.add_column("tasks", sa.Column("completed_from_version", sa.BigInteger()))
    op.add_column(
        "tasks",
        sa.Column("repeat_protected", sa.Boolean(), nullable=False, server_default=sa.false()),
    )
    op.create_unique_constraint("uq_tasks_home_id", "tasks", ["home_id", "id"])
    op.create_unique_constraint("uq_tasks_home_previous", "tasks", ["home_id", "previous_task_id"])
    op.create_foreign_key(
        "fk_tasks_home_previous",
        "tasks",
        "tasks",
        ["home_id", "previous_task_id"],
        ["home_id", "id"],
    )
    op.create_check_constraint(
        "ck_tasks_repeat",
        "tasks",
        "repeat IN ('one_month', 'two_months', 'three_months', 'six_months', 'one_year')",
    )
    op.create_check_constraint(
        "ck_tasks_repeat_date", "tasks", "repeat IS NULL OR planned_on IS NOT NULL"
    )
    op.create_check_constraint("ck_tasks_previous_distinct", "tasks", "previous_task_id <> id")
    op.add_column(
        "purchase_submissions",
        sa.Column(
            "task_already_completed", sa.Boolean(), nullable=False, server_default=sa.false()
        ),
    )


def downgrade() -> None:
    op.drop_column("purchase_submissions", "task_already_completed")
    op.drop_constraint("ck_tasks_previous_distinct", "tasks", type_="check")
    op.drop_constraint("ck_tasks_repeat_date", "tasks", type_="check")
    op.drop_constraint("ck_tasks_repeat", "tasks", type_="check")
    op.drop_constraint("fk_tasks_home_previous", "tasks", type_="foreignkey")
    op.drop_constraint("uq_tasks_home_previous", "tasks", type_="unique")
    op.drop_constraint("uq_tasks_home_id", "tasks", type_="unique")
    op.drop_column("tasks", "repeat_protected")
    op.drop_column("tasks", "completed_from_version")
    op.drop_column("tasks", "previous_task_id")
    op.drop_column("tasks", "repeat")
