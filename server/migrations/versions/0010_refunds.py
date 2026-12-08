"""Add refunds and their monthly change feed."""

import sqlalchemy as sa
from alembic import op

revision = "0010_refunds"
down_revision = "0009_income_and_balance"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "refunds",
        sa.Column("id", sa.BigInteger(), sa.Identity()),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("purchase_id", sa.BigInteger(), nullable=False),
        sa.Column("amount_kopecks", sa.BigInteger(), nullable=False),
        sa.Column("received_on", sa.Date(), nullable=False),
        sa.Column("version", sa.BigInteger(), nullable=False, server_default=sa.text("1")),
        sa.PrimaryKeyConstraint("id", name="pk_refunds"),
        sa.ForeignKeyConstraint(
            ("home_id", "purchase_id"),
            ("purchases.home_id", "purchases.id"),
            name="fk_refunds_home_purchase",
        ),
        sa.UniqueConstraint("home_id", "purchase_id", name="uq_refunds_home_purchase"),
        sa.CheckConstraint("amount_kopecks > 0", name="ck_refunds_amount_positive"),
        sa.CheckConstraint("version > 0", name="ck_refunds_version_positive"),
    )
    op.create_index("ix_refunds_home_date_id", "refunds", ["home_id", "received_on", "id"])
    op.create_table(
        "refund_sync_changes",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("month", sa.Date(), nullable=False),
        sa.Column("refund_id", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.PrimaryKeyConstraint("home_id", "month", "refund_id", name="pk_refund_sync_changes"),
        sa.ForeignKeyConstraint(
            ("home_id",), ("purchase_sync_state.home_id",), name="fk_refund_sync_changes_home_id"
        ),
        sa.CheckConstraint("revision > 0", name="ck_refund_sync_changes_revision"),
        sa.CheckConstraint("extract(day from month) = 1", name="ck_refund_sync_changes_month"),
    )
    op.create_index(
        "ix_refund_sync_changes_home_month_revision",
        "refund_sync_changes",
        ["home_id", "month", "revision"],
    )


def downgrade() -> None:
    op.drop_table("refund_sync_changes")
    op.drop_table("refunds")
