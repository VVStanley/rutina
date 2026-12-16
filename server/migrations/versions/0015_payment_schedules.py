"""Store payment schedules and identify materialized purchase occurrences."""

import sqlalchemy as sa
from alembic import op

revision = "0015_payment_schedules"
down_revision = "0014_notes"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "payment_schedules",
        sa.Column("id", sa.BigInteger(), sa.Identity(), primary_key=True),
        sa.Column("home_id", sa.BigInteger(), sa.ForeignKey("homes.id"), nullable=False),
        sa.Column("name", sa.Text(), nullable=False),
        sa.Column("cadence", sa.String(7), nullable=False),
        sa.Column("first_on", sa.Date(), nullable=False),
        sa.Column("ends_on", sa.Date()),
        sa.Column("amount_kopecks", sa.BigInteger()),
        sa.Column("category_id", sa.BigInteger(), nullable=False),
        sa.Column("recipient_id", sa.BigInteger()),
        sa.UniqueConstraint("home_id", "id", name="uq_payment_schedules_home_id_id"),
        sa.ForeignKeyConstraint(
            ["home_id", "category_id"],
            ["categories.home_id", "categories.id"],
            name="fk_payment_schedules_category",
        ),
        sa.ForeignKeyConstraint(
            ["home_id", "recipient_id"],
            ["family_cards.home_id", "family_cards.id"],
            name="fk_payment_schedules_recipient",
        ),
        sa.CheckConstraint("cadence IN ('monthly', 'yearly')", name="ck_payment_schedules_cadence"),
        sa.CheckConstraint("ends_on >= first_on", name="ck_payment_schedules_end"),
        sa.CheckConstraint("amount_kopecks >= 0", name="ck_payment_schedules_amount"),
    )
    op.create_index(
        "ix_payment_schedules_category", "payment_schedules", ["home_id", "category_id"]
    )
    op.create_index(
        "ix_payment_schedules_recipient", "payment_schedules", ["home_id", "recipient_id"]
    )
    op.add_column("purchases", sa.Column("schedule_id", sa.BigInteger()))
    op.add_column("purchases", sa.Column("schedule_month", sa.Date()))
    op.create_foreign_key(
        "fk_purchases_home_schedule",
        "purchases",
        "payment_schedules",
        ["home_id", "schedule_id"],
        ["home_id", "id"],
    )
    op.create_unique_constraint(
        "uq_purchases_schedule_occurrence",
        "purchases",
        ["home_id", "schedule_id", "schedule_month"],
    )
    op.create_check_constraint(
        "ck_purchases_schedule_fields",
        "purchases",
        "(schedule_id IS NULL AND schedule_month IS NULL) OR "
        "(schedule_id IS NOT NULL AND schedule_month IS NOT NULL "
        "AND EXTRACT(DAY FROM schedule_month) = 1 AND due_on IS NOT NULL AND task_id IS NULL)",
    )


def downgrade() -> None:
    op.drop_constraint("ck_purchases_schedule_fields", "purchases", type_="check")
    op.drop_constraint("uq_purchases_schedule_occurrence", "purchases", type_="unique")
    op.drop_constraint("fk_purchases_home_schedule", "purchases", type_="foreignkey")
    op.drop_column("purchases", "schedule_month")
    op.drop_column("purchases", "schedule_id")
    op.drop_table("payment_schedules")
