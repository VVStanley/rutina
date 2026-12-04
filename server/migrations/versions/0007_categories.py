"""Add the two-level category catalog and its change journal."""

import sqlalchemy as sa
from alembic import op

revision = "0007_categories"
down_revision = "0006_family_cards"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("categories", sa.Column("parent_id", sa.BigInteger(), nullable=True))
    op.add_column(
        "categories", sa.Column("version", sa.BigInteger(), server_default="1", nullable=False)
    )
    op.create_foreign_key(
        "fk_categories_home_parent",
        "categories",
        "categories",
        ["home_id", "parent_id"],
        ["home_id", "id"],
    )
    op.create_check_constraint("ck_categories_not_own_parent", "categories", "parent_id <> id")
    op.create_check_constraint("ck_categories_version_positive", "categories", "version > 0")
    op.create_index("ix_categories_home_parent", "categories", ["home_id", "parent_id"])
    op.create_index("ix_purchases_home_category", "purchases", ["home_id", "category_id"])
    op.create_table(
        "category_sync_changes",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("category_id", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.Column("removed", sa.Boolean(), nullable=False),
        sa.PrimaryKeyConstraint("home_id", "category_id", name="pk_category_sync_changes"),
        sa.CheckConstraint("revision > 0", name="ck_category_sync_changes_revision"),
        sa.ForeignKeyConstraint(
            ["home_id"], ["purchase_sync_state.home_id"], name="fk_category_sync_changes_home_id"
        ),
    )
    op.create_index(
        "ix_category_sync_changes_home_revision", "category_sync_changes", ["home_id", "revision"]
    )


def downgrade() -> None:
    op.drop_table("category_sync_changes")
    op.drop_index("ix_purchases_home_category", table_name="purchases")
    op.drop_index("ix_categories_home_parent", table_name="categories")
    op.drop_constraint("ck_categories_version_positive", "categories", type_="check")
    op.drop_constraint("ck_categories_not_own_parent", "categories", type_="check")
    op.drop_constraint("fk_categories_home_parent", "categories", type_="foreignkey")
    op.drop_column("categories", "version")
    op.drop_column("categories", "parent_id")
