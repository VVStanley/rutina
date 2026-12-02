"""Track changes to purchased items by home and calendar month."""

import sqlalchemy as sa
from alembic import op

revision = "0005_purchase_sync"
down_revision = "0004_purchase_versions"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "purchase_sync_state",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column(
            "generation", sa.Uuid(), server_default=sa.text("gen_random_uuid()"), nullable=False
        ),
        sa.Column("revision", sa.BigInteger(), server_default=sa.text("0"), nullable=False),
        sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name="fk_purchase_sync_state_home_id"),
        sa.PrimaryKeyConstraint("home_id", name="pk_purchase_sync_state"),
        sa.CheckConstraint("revision >= 0", name="ck_purchase_sync_state_revision"),
    )
    op.create_table(
        "purchase_sync_changes",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("month", sa.Date(), nullable=False),
        sa.Column("purchase_id", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.ForeignKeyConstraint(
            ["home_id"], ["purchase_sync_state.home_id"], name="fk_purchase_sync_changes_home_id"
        ),
        sa.PrimaryKeyConstraint("home_id", "month", "purchase_id", name="pk_purchase_sync_changes"),
        sa.CheckConstraint("revision > 0", name="ck_purchase_sync_changes_revision"),
        sa.CheckConstraint("extract(day from month) = 1", name="ck_purchase_sync_changes_month"),
    )
    op.create_index(
        "ix_purchase_sync_changes_home_month_revision",
        "purchase_sync_changes",
        ["home_id", "month", "revision"],
    )


def downgrade() -> None:
    op.drop_table("purchase_sync_changes")
    op.drop_table("purchase_sync_state")
