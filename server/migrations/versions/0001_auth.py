"""Create the initial PostgreSQL schema for authentication."""

import sqlalchemy as sa
from alembic import op

revision = "0001_auth"
down_revision = None
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "homes",
        sa.Column("id", sa.BigInteger(), sa.Identity(), nullable=False),
        sa.PrimaryKeyConstraint("id", name="pk_homes"),
    )
    op.create_table(
        "accounts",
        sa.Column("id", sa.BigInteger(), sa.Identity(), nullable=False),
        sa.Column("home_id", sa.BigInteger(), nullable=False),
        sa.Column("normalized_email", sa.Text(), nullable=False),
        sa.Column("password_hash", sa.Text(), nullable=False),
        sa.Column("role", sa.String(13), nullable=False),
        sa.Column("is_active", sa.Boolean(), nullable=False),
        sa.PrimaryKeyConstraint("id", name="pk_accounts"),
        sa.ForeignKeyConstraint(["home_id"], ["homes.id"], name="fk_accounts_home_id"),
        sa.UniqueConstraint("normalized_email", name="uq_accounts_normalized_email"),
        sa.CheckConstraint("role IN ('administrator', 'member')", name="ck_accounts_role"),
    )
    op.create_index(
        "uq_accounts_administrator_home_id",
        "accounts",
        ["home_id"],
        unique=True,
        postgresql_where=sa.text("role = 'administrator'"),
    )
    op.create_table(
        "sessions",
        sa.Column("token_hash", sa.LargeBinary(), nullable=False),
        sa.Column("account_id", sa.BigInteger(), nullable=False),
        sa.Column("expires_at", sa.DateTime(timezone=True), nullable=False),
        sa.PrimaryKeyConstraint("token_hash", name="pk_sessions"),
        sa.ForeignKeyConstraint(["account_id"], ["accounts.id"], name="fk_sessions_account_id"),
    )
    op.create_table(
        "login_attempt_counters",
        sa.Column("key_type", sa.String(5), nullable=False),
        sa.Column("key_value", sa.Text(), nullable=False),
        sa.Column("attempts", sa.Integer(), nullable=False),
        sa.Column("window_ends_at", sa.DateTime(timezone=True), nullable=False),
        sa.PrimaryKeyConstraint("key_type", "key_value", name="pk_login_attempt_counters"),
        sa.CheckConstraint(
            "key_type IN ('email', 'ip')", name="ck_login_attempt_counters_key_type"
        ),
        sa.CheckConstraint("attempts >= 0", name="ck_login_attempt_counters_attempts"),
    )
    op.create_index(
        "ix_login_attempt_counters_window_ends_at", "login_attempt_counters", ["window_ends_at"]
    )


def downgrade() -> None:
    op.drop_table("login_attempt_counters")
    op.drop_table("sessions")
    op.drop_table("accounts")
    op.drop_table("homes")
