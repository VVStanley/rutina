"""Add family card types, account links and creation receipts."""

import sqlalchemy as sa
from alembic import op

revision = "0006_family_cards"
down_revision = "0005_purchase_sync"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("family_cards", sa.Column("kind", sa.String(6), nullable=True))
    op.add_column("family_cards", sa.Column("account_id", sa.BigInteger(), nullable=True))
    op.create_check_constraint("ck_family_cards_kind", "family_cards", "kind IN ('person', 'pet')")
    op.create_check_constraint(
        "ck_family_cards_account_person",
        "family_cards",
        "account_id IS NULL OR kind IS NOT DISTINCT FROM 'person'",
    )
    op.create_unique_constraint("uq_family_cards_account_id", "family_cards", ["account_id"])
    op.create_foreign_key(
        "fk_family_cards_home_account",
        "family_cards",
        "accounts",
        ["home_id", "account_id"],
        ["home_id", "id"],
    )
    op.create_table(
        "family_card_submissions",
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("request_id", sa.Uuid(), nullable=False),
        sa.Column("card_id", sa.BigInteger(), nullable=False),
        sa.ForeignKeyConstraint(
            ["home_id"], ["homes.id"], name="fk_family_card_submissions_home_id"
        ),
        sa.PrimaryKeyConstraint("home_id", "request_id", name="pk_family_card_submissions"),
    )


def downgrade() -> None:
    op.drop_table("family_card_submissions")
    op.drop_constraint("fk_family_cards_home_account", "family_cards", type_="foreignkey")
    op.drop_constraint("uq_family_cards_account_id", "family_cards", type_="unique")
    op.drop_constraint("ck_family_cards_account_person", "family_cards", type_="check")
    op.drop_constraint("ck_family_cards_kind", "family_cards", type_="check")
    op.drop_column("family_cards", "account_id")
    op.drop_column("family_cards", "kind")
