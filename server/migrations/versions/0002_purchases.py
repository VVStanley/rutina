"""Add configured homes, purchase reference data and purchased purchases."""

import sqlalchemy as sa
from alembic import op

revision = "0002_purchases"
down_revision = "0001_auth"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("homes", sa.Column("time_zone", sa.Text(), nullable=True))
    op.add_column("homes", sa.Column("opening_balance_kopecks", sa.BigInteger(), nullable=True))
    op.add_column("homes", sa.Column("accounting_starts_on", sa.Date(), nullable=True))
    op.create_check_constraint(
        "ck_homes_accounting_pair",
        "homes",
        "(opening_balance_kopecks IS NULL) = (accounting_starts_on IS NULL)",
    )
    op.create_check_constraint(
        "ck_homes_accounting_time_zone",
        "homes",
        "accounting_starts_on IS NULL OR time_zone IS NOT NULL",
    )

    for table in ("categories", "family_cards"):
        op.create_table(
            table,
            sa.Column("id", sa.BigInteger(), sa.Identity(), nullable=False),
            sa.Column("home_id", sa.BigInteger(), nullable=False),
            sa.Column("name", sa.Text(), nullable=False),
            sa.PrimaryKeyConstraint("id", name=f"pk_{table}"),
            sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name=f"fk_{table}_home_id"),
            sa.UniqueConstraint("home_id", "id", name=f"uq_{table}_home_id_id"),
        )

    op.create_table(
        "purchases",
        sa.Column("id", sa.BigInteger(), sa.Identity(), nullable=False),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("name", sa.Text(), nullable=False),
        sa.Column("status", sa.String(9), nullable=False),
        sa.Column("amount_kopecks", sa.BigInteger(), nullable=False),
        sa.Column("purchased_on", sa.Date(), nullable=False),
        sa.Column("category_id", sa.BigInteger(), nullable=False),
        sa.Column("recipient_id", sa.BigInteger(), nullable=True),
        sa.Column("comment", sa.Text(), nullable=True),
        sa.PrimaryKeyConstraint("id", name="pk_purchases"),
        sa.UniqueConstraint("home_id", "id", name="uq_purchases_home_id_id"),
        sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name="fk_purchases_home_id"),
        sa.ForeignKeyConstraint(
            ["home_id", "category_id"],
            ["categories.home_id", "categories.id"],
            name="fk_purchases_home_category",
        ),
        sa.ForeignKeyConstraint(
            ["home_id", "recipient_id"],
            ["family_cards.home_id", "family_cards.id"],
            name="fk_purchases_home_recipient",
        ),
        sa.CheckConstraint("status IN ('purchased')", name="ck_purchases_status"),
        sa.CheckConstraint("amount_kopecks >= 0", name="ck_purchases_amount_kopecks"),
    )
    op.create_index("ix_purchases_home_date_id", "purchases", ["home_id", "purchased_on", "id"])

    op.create_table(
        "purchase_submissions",
        sa.Column("id", sa.Uuid(), nullable=False),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("account_id", sa.BigInteger(), nullable=False),
        sa.Column("expires_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("purchase_id", sa.BigInteger(), nullable=True),
        sa.Column("fingerprint", sa.LargeBinary(), nullable=True),
        sa.PrimaryKeyConstraint("id", name="pk_purchase_submissions"),
        sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name="fk_purchase_submissions_home_id"),
        sa.ForeignKeyConstraint(
            ["account_id"], ["accounts.id"], name="fk_purchase_submissions_account_id"
        ),
        sa.ForeignKeyConstraint(
            ["home_id", "purchase_id"],
            ["purchases.home_id", "purchases.id"],
            name="fk_purchase_submissions_home_purchase",
            ondelete="CASCADE",
        ),
        sa.CheckConstraint(
            "(purchase_id IS NULL) = (fingerprint IS NULL)", name="ck_purchase_submissions_result"
        ),
    )
    op.create_index("ix_purchase_submissions_expires_at", "purchase_submissions", ["expires_at"])
    op.create_index(
        "ix_purchase_submissions_home_purchase", "purchase_submissions", ["home_id", "purchase_id"]
    )


def downgrade() -> None:
    op.drop_table("purchase_submissions")
    op.drop_table("purchases")
    op.drop_table("family_cards")
    op.drop_table("categories")
    op.drop_constraint("ck_homes_accounting_time_zone", "homes")
    op.drop_constraint("ck_homes_accounting_pair", "homes")
    op.drop_column("homes", "accounting_starts_on")
    op.drop_column("homes", "opening_balance_kopecks")
    op.drop_column("homes", "time_zone")
