"""Store shared notes and their deletion positions."""

import sqlalchemy as sa
from alembic import op

revision = "0014_notes"
down_revision = "0013_purchase_task"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_index("ix_tasks_home_planned", "tasks", ["home_id", "planned_on"])
    op.create_table(
        "notes",
        sa.Column("id", sa.BigInteger(), sa.Identity(), primary_key=True),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("author_id", sa.BigInteger(), nullable=False),
        sa.Column("text", sa.Text(), nullable=False),
        sa.Column("dated_on", sa.Date()),
        sa.Column("version", sa.BigInteger(), nullable=False),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.ForeignKeyConstraint(
            ["home_id", "author_id"],
            ["accounts.home_id", "accounts.id"],
            name="fk_notes_home_author",
        ),
        sa.CheckConstraint("version > 0", name="ck_notes_version"),
        sa.CheckConstraint("text ~ '[^[:space:]]'", name="ck_notes_text"),
    )
    op.create_index("ix_notes_home_revision", "notes", ["home_id", "revision"])
    op.create_table(
        "note_deletions",
        sa.Column("home_id", sa.BigInteger(), primary_key=True),
        sa.Column("note_id", sa.BigInteger(), primary_key=True),
        sa.Column("revision", sa.BigInteger(), nullable=False),
        sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name="fk_note_deletions_home"),
    )
    op.create_index("ix_note_deletions_home_revision", "note_deletions", ["home_id", "revision"])


def downgrade() -> None:
    op.drop_table("note_deletions")
    op.drop_table("notes")
    op.drop_index("ix_tasks_home_planned", table_name="tasks")
