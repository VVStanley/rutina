from asyncio import run
from dataclasses import dataclass

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.config import Environment, Settings
from rutina.db.queries.auth import list_accounts_by_email, lock_demo_seed
from rutina.db.queries.homes import get_home, list_cards
from rutina.db.session import build_engine
from rutina.features.auth.credentials import hash_password, normalize_email
from rutina.features.auth.models import Account, Home
from rutina.features.auth.types import AccountRole
from rutina.features.homes.models import FamilyCard
from rutina.features.homes.types import FamilyCardKind
from rutina.features.purchases.demo_data import seed_demo_purchases

DEMO_SEED_LOCK_ID = 0x727574696E61


@dataclass(frozen=True, slots=True)
class DemoAccount:
    email: str
    password: str
    role: AccountRole
    card_name: str


DEMO_ADMIN = DemoAccount(
    "admin.one@example.test",
    "Demo account for home one",
    AccountRole.ADMINISTRATOR,
    "Первый администратор",
)
DEMO_MEMBER = DemoAccount(
    "member.one@example.test", "Demo member for home one", AccountRole.MEMBER, "Участник"
)
DEMO_OTHER_ADMIN = DemoAccount(
    "admin.two@example.test",
    "Demo account for home two",
    AccountRole.ADMINISTRATOR,
    "Второй администратор",
)
DEMO_HOMES = ((DEMO_ADMIN, DEMO_MEMBER), (DEMO_OTHER_ADMIN,))


async def create_demo_home(session: AsyncSession, demo_accounts: tuple[DemoAccount, ...]) -> None:
    home = Home()
    session.add(home)
    await session.flush()
    for demo in demo_accounts:
        session.add(
            Account(
                home_id=home.id,
                normalized_email=normalize_email(demo.email),
                password_hash=hash_password(demo.password),
                role=demo.role,
                is_active=True,
            )
        )


async def seed_demo_accounts(engine: AsyncEngine) -> bool:
    sessions = async_sessionmaker(engine)
    demos = {normalize_email(demo.email): demo for group in DEMO_HOMES for demo in group}
    async with sessions.begin() as session:
        await lock_demo_seed(session, DEMO_SEED_LOCK_ID)
        existing = await list_accounts_by_email(session, list(demos))
        if existing:
            by_email = {account.normalized_email: account for account in existing}
            if (
                len(by_email) != len(demos)
                or any(account.role != demos[email].role for email, account in by_email.items())
                or by_email[DEMO_ADMIN.email].home_id != by_email[DEMO_MEMBER.email].home_id
                or by_email[DEMO_ADMIN.email].home_id == by_email[DEMO_OTHER_ADMIN.email].home_id
            ):
                return False
        else:
            for demo_accounts in DEMO_HOMES:
                await create_demo_home(session, demo_accounts)
            await session.flush()
            by_email = {
                account.normalized_email: account
                for account in await list_accounts_by_email(session, list(demos))
            }

        for group in DEMO_HOMES:
            home_id = by_email[group[0].email].home_id
            await get_home(session, home_id, lock="update")
            linked_ids = {card.account_id for card in await list_cards(session, home_id)}
            for demo in group:
                account = by_email[demo.email]
                if account.id not in linked_ids:
                    session.add(
                        FamilyCard(
                            home_id=home_id,
                            name=demo.card_name,
                            kind=FamilyCardKind.PERSON,
                            account_id=account.id,
                        )
                    )
        return True


async def main() -> None:
    settings = Settings()
    if settings.environment != Environment.LOCAL:
        raise SystemExit("Demo accounts can only be created in the local environment.")

    engine = build_engine(settings)
    try:
        if not await seed_demo_accounts(engine):
            raise SystemExit("The database contains conflicting demo accounts.")
        await seed_demo_purchases(
            engine, DEMO_SEED_LOCK_ID, (DEMO_ADMIN.email, DEMO_OTHER_ADMIN.email)
        )
    finally:
        await engine.dispose()
    print("Demo accounts are ready.")


if __name__ == "__main__":
    run(main())
