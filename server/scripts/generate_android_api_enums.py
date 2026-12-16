from argparse import ArgumentParser
from pathlib import Path
from typing import Annotated

from pydantic import BaseModel, Field, SecretStr

from rutina.config import Environment, Settings
from rutina.main import create_app

PROJECT_ROOT = Path(__file__).resolve().parents[2]
KOTLIN_ROOT = PROJECT_ROOT / "android/app/src/main/kotlin"
KOTLIN_PACKAGES = {
    "AccountRole": "app.rutina.feature.auth.data",
    "ErrorCode": "app.rutina.core.network",
    "FamilyCardKind": "app.rutina.feature.home.data",
    "PaymentCadence": "app.rutina.feature.payments.data",
    "PurchaseStatus": "app.rutina.feature.purchases.data",
    "TaskPriority": "app.rutina.feature.tasks.data",
    "TaskRepeat": "app.rutina.feature.tasks.data",
}
EnumValue = Annotated[str, Field(pattern=r"^[a-z][a-z0-9_]*$")]


class EnumSchema(BaseModel):
    enum: tuple[EnumValue, ...] = Field(min_length=1)


def render_enum(name: str, package: str, schema: EnumSchema) -> str:
    entries = "\n".join(f'    {value.upper()}("{value}"),' for value in schema.enum)
    return f"""// Generated from OpenAPI by make generate-android-api-enums.
package {package}

internal enum class {name}(
    val wireName: String,
) {{
{entries}
}}
"""


def main() -> None:
    parser = ArgumentParser()
    parser.add_argument("--check", action="store_true")
    parser.add_argument("name", nargs="?", choices=list(KOTLIN_PACKAGES))
    args = parser.parse_args()
    settings = Settings(
        _env_file=None,
        environment=Environment.TEST,
        database_host="unused.invalid",
        database_name="rutina_test",
        database_user="rutina_test",
        database_password=SecretStr("unused"),
    )
    schemas = create_app(settings).openapi()["components"]["schemas"]
    names = KOTLIN_PACKAGES if args.name is None else (args.name,)
    for name in names:
        package = KOTLIN_PACKAGES[name]
        output = KOTLIN_ROOT.joinpath(*package.split("."), f"{name}.kt")
        generated = render_enum(name, package, EnumSchema.model_validate(schemas[name]))
        if args.check:
            if not output.is_file() or output.read_text(encoding="utf-8") != generated:
                raise SystemExit(
                    f"Android {name} is out of date. Run make generate-android-api-enums."
                )
        else:
            output.write_text(generated, encoding="utf-8")


if __name__ == "__main__":
    main()
