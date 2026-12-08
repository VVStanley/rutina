"""Add incomes, their monthly change feed and opening balance versions."""

import sqlalchemy as sa
from alembic import op

revision = "0009_income_and_balance"
down_revision = "0008_planned_purchases"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column(
        "homes",
        sa.Column(
            "opening_balance_version", sa.BigInteger(), nullable=False, server_default=sa.text("1")
        ),
    )
    op.create_check_constraint(
        "ck_homes_opening_balance_version", "homes", "opening_balance_version > 0"
    )
    op.create_table(
        "incomes",
        sa.Column("id", sa.BigInteger(), sa.Identity()),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("category_id", sa.BigInteger(), nullable=False),
        sa.Column("amount_kopecks", sa.BigInteger(), nullable=False),
        sa.Column("received_on", sa.Date(), nullable=False),
        sa.Column("comment", sa.Text()),
        sa.Column("version", sa.BigInteger(), nullable=False, server_default=sa.text("1")),
        sa.PrimaryKeyConstraint("id", name="pk_incomes"),
        sa.ForeignKeyConstraint(
            ("home_id", "category_id"),
            ("categories.home_id", "categories.id"),
            name="fk_incomes_home_category",
        ),
        sa.CheckConstraint("amount_kopecks > 0", name="ck_incomes_amount_positive"),
        sa.CheckConstraint("version > 0", name="ck_incomes_version_positive"),
    )
    op.create_index("ix_incomes_home_date_id", "incomes", ["home_id", "received_on", "id"])
    op.create_index("ix_incomes_home_category", "incomes", ["home_id", "category_id"])
    op.create_table(
        "income_sync_changes",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("month", sa.Date(), nullable=False),
        sa.Column("income_id", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.PrimaryKeyConstraint("home_id", "month", "income_id", name="pk_income_sync_changes"),
        sa.ForeignKeyConstraint(
            ("home_id",), ("purchase_sync_state.home_id",), name="fk_income_sync_changes_home_id"
        ),
        sa.CheckConstraint("revision > 0", name="ck_income_sync_changes_revision"),
        sa.CheckConstraint("extract(day from month) = 1", name="ck_income_sync_changes_month"),
    )
    op.create_index(
        "ix_income_sync_changes_home_month_revision",
        "income_sync_changes",
        ["home_id", "month", "revision"],
    )


def downgrade() -> None:
    op.drop_table("income_sync_changes")
    op.drop_table("incomes")
    op.drop_constraint("ck_homes_opening_balance_version", "homes")
    op.drop_column("homes", "opening_balance_version")
