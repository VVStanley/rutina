from datetime import date

from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker

from rutina.db.queries.auth import list_accounts_by_email, lock_demo_seed
from rutina.db.queries.homes import get_home, list_cards
from rutina.db.queries.purchases import demo_reference_exists
from rutina.features.homes.models import FamilyCard
from rutina.features.homes.types import FamilyCardKind
from rutina.features.purchases.models import Category

DEMO_ACCOUNTING_START = date(2025, 1, 1)
DEMO_OPENING_BALANCE = 100_000
DEMO_TIME_ZONE = "Asia/Irkutsk"


async def seed_demo_purchases(
    engine: AsyncEngine, lock_id: int, home_admins: tuple[str, str]
) -> None:
    async with async_sessionmaker(engine).begin() as session:
        await lock_demo_seed(session, lock_id)
        accounts = await list_accounts_by_email(session, home_admins)
        if len(accounts) != len(home_admins):
            raise ValueError("Demo home administrators must be seeded first.")

        for account in accounts:
            home = await get_home(session, account.home_id, lock="update")
            if home.time_zone is None:
                home.time_zone = DEMO_TIME_ZONE
            if home.accounting_starts_on is None:
                home.accounting_starts_on = DEMO_ACCOUNTING_START
                home.opening_balance_kopecks = DEMO_OPENING_BALANCE

            first_home = account.normalized_email == home_admins[0]
            category = "Хозтовары" if first_home else "Продукты"
            recipient = "Марина" if first_home else "Алексей"
            if not await demo_reference_exists(session, home.id, category, Category):
                session.add(Category(home_id=home.id, name=category))
            matches = [
                card for card in await list_cards(session, home.id) if card.name == recipient
            ]
            if not matches:
                session.add(FamilyCard(home_id=home.id, name=recipient, kind=FamilyCardKind.PERSON))
            elif len(matches) == 1 and matches[0].kind is None:
                matches[0].kind = FamilyCardKind.PERSON
