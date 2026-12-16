from asyncio import run

from alembic import context
from sqlalchemy.engine import Connection

from rutina.config import Environment, Settings
from rutina.db.session import build_engine
from rutina.features.finance import (
    models as finance_models,  # noqa: F401  # Register models on shared metadata.
)
from rutina.features.homes import (
    models as home_models,  # noqa: F401  # Register models on shared metadata.
)
from rutina.features.notes import (
    models as note_models,  # noqa: F401  # Register models on shared metadata.
)
from rutina.features.payments import (
    models as payment_models,  # noqa: F401  # Register models on shared metadata.
)
from rutina.features.purchases.models import Purchase
from rutina.features.tasks import (
    models as task_models,  # noqa: F401  # Register models on shared metadata.
)


def run_migrations(connection: Connection) -> None:
    context.configure(connection=connection, target_metadata=Purchase.metadata)
    with context.begin_transaction():
        context.run_migrations()


async def run_online_migrations(settings: Settings) -> None:
    engine = build_engine(settings)
    try:
        async with engine.connect() as connection:
            await connection.run_sync(run_migrations)
    finally:
        await engine.dispose()


def main() -> None:
    environment = context.get_x_argument(as_dictionary=True).get("environment")
    if environment not in set(Environment):
        raise SystemExit("Select -x environment=local, test or prod.")
    settings = Settings()
    if settings.environment != environment:
        raise SystemExit("Selected environment does not match RUTINA_ENVIRONMENT.")
    run(run_online_migrations(settings))


main()
