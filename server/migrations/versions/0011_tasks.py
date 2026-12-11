"""Store tasks and their synchronization changes."""

import sqlalchemy as sa
from alembic import op

revision = "0011_tasks"
down_revision = "0010_refunds"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "tasks",
        sa.Column("id", sa.BigInteger(), sa.Identity(), primary_key=True),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("author_id", sa.BigInteger(), nullable=False),
        sa.Column("version", sa.BigInteger(), nullable=False),
        sa.Column("name", sa.Text(), nullable=False),
        sa.Column("comment", sa.Text()),
        sa.Column("planned_on", sa.Date()),
        sa.Column("planned_at", sa.Time()),
        sa.Column("recipient_id", sa.BigInteger()),
        sa.Column("priority", sa.String(7), nullable=False),
        sa.Column("completed_on", sa.Date()),
        sa.Column("marked_by", sa.BigInteger()),
        sa.Column("marked_at", sa.DateTime(timezone=True)),
        sa.ForeignKeyConstraint(
            ("home_id", "author_id"),
            ("accounts.home_id", "accounts.id"),
            name="fk_tasks_home_author",
        ),
        sa.ForeignKeyConstraint(
            ("home_id", "marked_by"),
            ("accounts.home_id", "accounts.id"),
            name="fk_tasks_home_marker",
        ),
        sa.ForeignKeyConstraint(
            ("home_id", "recipient_id"),
            ("family_cards.home_id", "family_cards.id"),
            name="fk_tasks_home_recipient",
        ),
        sa.CheckConstraint("version > 0", name="ck_tasks_version_positive"),
        sa.CheckConstraint(
            "planned_at IS NULL OR planned_on IS NOT NULL", name="ck_tasks_planned_time"
        ),
        sa.CheckConstraint("priority IN ('minimal', 'medium', 'high')", name="ck_tasks_priority"),
        sa.CheckConstraint(
            "(marked_by IS NULL) = (marked_at IS NULL) AND "
            "(completed_on IS NULL OR marked_at IS NOT NULL)",
            name="ck_tasks_mark",
        ),
    )
    op.create_index("ix_tasks_home_completed", "tasks", ["home_id", "completed_on"])
    op.create_index("ix_tasks_home_recipient", "tasks", ["home_id", "recipient_id"])
    op.create_table(
        "task_sync_changes",
        sa.Column("home_id", sa.BigInteger(), primary_key=True),
        sa.Column("scope", sa.Text(), primary_key=True),
        sa.Column("task_id", sa.BigInteger(), primary_key=True),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.ForeignKeyConstraint(
            ("home_id",), ("purchase_sync_state.home_id",), name="fk_task_sync_changes_home"
        ),
        sa.CheckConstraint("revision > 0", name="ck_task_sync_changes_revision"),
    )
    op.create_index(
        "ix_task_sync_changes_scope_revision", "task_sync_changes", ["home_id", "scope", "revision"]
    )


def downgrade() -> None:
    op.drop_table("task_sync_changes")
    op.drop_table("tasks")
