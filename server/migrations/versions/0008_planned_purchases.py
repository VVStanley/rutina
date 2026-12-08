"""Add planned purchases and their change feed."""

import sqlalchemy as sa
from alembic import op

revision = "0008_planned_purchases"
down_revision = "0007_categories"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.drop_constraint("ck_purchases_status", "purchases", type_="check")
    op.create_check_constraint(
        "ck_purchases_status", "purchases", "status IN ('purchased', 'planned')"
    )
    op.alter_column("purchases", "amount_kopecks", nullable=True)
    op.alter_column("purchases", "purchased_on", nullable=True)
    op.add_column("purchases", sa.Column("due_on", sa.Date()))
    op.create_check_constraint(
        "ck_purchases_state_fields",
        "purchases",
        "(status = 'planned' AND purchased_on IS NULL) OR "
        "(status = 'purchased' AND purchased_on IS NOT NULL AND amount_kopecks IS NOT NULL)",
    )
    op.create_table(
        "purchase_plan_sync_changes",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("purchase_id", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.PrimaryKeyConstraint("home_id", "purchase_id", name="pk_purchase_plan_sync_changes"),
        sa.CheckConstraint("revision > 0", name="ck_purchase_plan_sync_changes_revision"),
        sa.ForeignKeyConstraint(
            ["home_id"],
            ["purchase_sync_state.home_id"],
            name="fk_purchase_plan_sync_changes_home_id",
        ),
    )
    op.create_index(
        "ix_purchase_plan_sync_changes_home_revision",
        "purchase_plan_sync_changes",
        ["home_id", "revision"],
    )


def downgrade() -> None:
    # The old schema cannot represent plans or deadlines. Restore a pre-upgrade backup.
    raise RuntimeError("Downgrade requires restoring a pre-upgrade backup")
