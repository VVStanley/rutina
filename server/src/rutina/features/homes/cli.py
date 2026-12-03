from argparse import ArgumentParser
from asyncio import run
from getpass import GetPassWarning, getpass
from warnings import catch_warnings, simplefilter

from rutina.config import Settings
from rutina.db.session import DatabaseUnavailableError, build_engine
from rutina.features.auth.service import utc_now
from rutina.features.homes.errors import HomeCreationError
from rutina.features.homes.service import HomeService

DEFAULT_TIME_ZONE = "Asia/Irkutsk"


async def create_home(time_zone: str, email: str, name: str, password: str) -> int:
    engine = build_engine(Settings())
    try:
        return await HomeService(engine, utc_now).create_home(time_zone, email, name, password)
    finally:
        await engine.dispose()


def main() -> None:
    parser = ArgumentParser(description="Создать дом и учётную запись администратора.")
    parser.add_argument("--time-zone")
    parser.add_argument("--email")
    parser.add_argument("--name")
    args = parser.parse_args()

    try:
        email = args.email if args.email is not None else input("Почта администратора: ")
        name = args.name if args.name is not None else input("Имя администратора: ")
        time_zone = args.time_zone
        if time_zone is None:
            time_zone = input(f"Часовой пояс [{DEFAULT_TIME_ZONE}]: ").strip() or DEFAULT_TIME_ZONE
        with catch_warnings():
            simplefilter("error", GetPassWarning)
            password = getpass("Пароль администратора: ")
            confirmation = getpass("Повторите пароль: ")
    except (EOFError, GetPassWarning, KeyboardInterrupt):
        raise SystemExit("Для скрытого ввода пароля нужен интерактивный терминал.") from None
    if password != confirmation:
        raise SystemExit("Пароли не совпадают.")
    try:
        home_id = run(create_home(time_zone, email, name, password))
    except HomeCreationError as error:
        raise SystemExit(str(error)) from None
    except DatabaseUnavailableError:
        raise SystemExit("Не удалось подключиться к базе данных.") from None
    print(f"Дом создан. ID: {home_id}")


if __name__ == "__main__":
    main()
