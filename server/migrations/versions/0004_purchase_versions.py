"""Add purchase versions and confirmations for mutations of existing purchases."""

import sqlalchemy as sa
from alembic import op

revision = "0004_purchase_versions"
down_revision = "0003_purchase_submission_home"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column(
        "purchases",
        sa.Column("version", sa.BigInteger(), server_default=sa.text("1"), nullable=False),
    )
    op.create_check_constraint("ck_purchases_version_positive", "purchases", "version > 0")
    op.add_column("purchase_submissions", sa.Column("mutation_target_id", sa.BigInteger()))
    op.drop_constraint("ck_purchase_submissions_result", "purchase_submissions", type_="check")
    op.create_check_constraint(
        "ck_purchase_submissions_result",
        "purchase_submissions",
        "(purchase_id IS NOT NULL OR mutation_target_id IS NOT NULL) = "
        "(fingerprint IS NOT NULL) AND (purchase_id IS NULL OR mutation_target_id IS NULL)",
    )


def downgrade() -> None:
    submissions = sa.table("purchase_submissions", sa.column("mutation_target_id"))
    op.execute(submissions.delete().where(submissions.c.mutation_target_id.is_not(None)))
    op.drop_constraint("ck_purchase_submissions_result", "purchase_submissions", type_="check")
    op.create_check_constraint(
        "ck_purchase_submissions_result",
        "purchase_submissions",
        "(purchase_id IS NULL) = (fingerprint IS NULL)",
    )
    op.drop_column("purchase_submissions", "mutation_target_id")
    op.drop_constraint("ck_purchases_version_positive", "purchases", type_="check")
    op.drop_column("purchases", "version")
