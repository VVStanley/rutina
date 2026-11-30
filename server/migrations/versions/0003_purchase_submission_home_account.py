"""Require purchase submissions to belong to the account's home."""

from alembic import op

revision = "0003_purchase_submission_home"
down_revision = "0002_purchases"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_unique_constraint("uq_accounts_home_id_id", "accounts", ["home_id", "id"])
    op.create_foreign_key(
        "fk_purchase_submissions_home_account",
        "purchase_submissions",
        "accounts",
        ["home_id", "account_id"],
        ["home_id", "id"],
    )
    op.drop_constraint(
        "fk_purchase_submissions_home_id", "purchase_submissions", type_="foreignkey"
    )
    op.drop_constraint(
        "fk_purchase_submissions_account_id", "purchase_submissions", type_="foreignkey"
    )


def downgrade() -> None:
    op.create_foreign_key(
        "fk_purchase_submissions_home_id", "purchase_submissions", "homes", ["home_id"], ["id"]
    )
    op.create_foreign_key(
        "fk_purchase_submissions_account_id",
        "purchase_submissions",
        "accounts",
        ["account_id"],
        ["id"],
    )
    op.drop_constraint(
        "fk_purchase_submissions_home_account", "purchase_submissions", type_="foreignkey"
    )
    op.drop_constraint("uq_accounts_home_id_id", "accounts", type_="unique")
