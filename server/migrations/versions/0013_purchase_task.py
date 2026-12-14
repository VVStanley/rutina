"""Allow a purchase to belong to one task in its own home."""

import sqlalchemy as sa
from alembic import op

revision = "0013_purchase_task"
down_revision = "0012_task_repeats"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("purchases", sa.Column("task_id", sa.BigInteger()))
    op.create_foreign_key(
        "fk_purchases_home_task", "purchases", "tasks", ["home_id", "task_id"], ["home_id", "id"]
    )
    op.create_index("ix_purchases_home_task", "purchases", ["home_id", "task_id"])


def downgrade() -> None:
    op.drop_index("ix_purchases_home_task", table_name="purchases")
    op.drop_constraint("fk_purchases_home_task", "purchases", type_="foreignkey")
    op.drop_column("purchases", "task_id")
