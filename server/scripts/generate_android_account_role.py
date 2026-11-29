from argparse import ArgumentParser
from pathlib import Path
from typing import Annotated

from pydantic import BaseModel, Field, SecretStr

from rutina.config import Environment, Settings
from rutina.main import create_app

PROJECT_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = PROJECT_ROOT / "android/app/src/main/kotlin/app/rutina/feature/auth/data/AccountRole.kt"
RoleName = Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]*$")]


class AccountRoleSchema(BaseModel):
    enum: tuple[RoleName, ...] = Field(min_length=1)


def render_account_roles() -> str:
    settings = Settings(
        _env_file=None,
        environment=Environment.TEST,
        database_host="unused.invalid",
        database_name="rutina_test",
        database_user="rutina_test",
        database_password=SecretStr("unused"),
    )
    openapi = create_app(settings).openapi()
    roles = AccountRoleSchema.model_validate(openapi["components"]["schemas"]["AccountRole"])
    entries = "\n".join(f'    {role.upper()}("{role}"),' for role in roles.enum)
    return f"""// Generated from OpenAPI by make generate-android-account-role.
package app.rutina.feature.auth.data

internal enum class AccountRole(
    val wireName: String,
) {{
{entries}
}}
"""


def main() -> None:
    parser = ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    generated = render_account_roles()
    if args.check:
        if not OUTPUT.is_file() or OUTPUT.read_text(encoding="utf-8") != generated:
            raise SystemExit(
                "Android AccountRole is out of date. Run make generate-android-account-role."
            )
    else:
        OUTPUT.write_text(generated, encoding="utf-8")


if __name__ == "__main__":
    main()
