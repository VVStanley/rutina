from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from datetime import datetime

from fastapi import FastAPI
from fastapi.exceptions import RequestValidationError

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.features.auth.router import build_auth_router
from rutina.features.auth.service import AuthService, utc_now
from rutina.features.finance.router import build_finance_router
from rutina.features.finance.service import FinanceService
from rutina.features.health.router import build_health_router
from rutina.features.homes.router import build_home_router
from rutina.features.homes.service import HomeService
from rutina.features.notes.router import build_note_router
from rutina.features.notes.service import NoteService
from rutina.features.payments.router import build_payment_router
from rutina.features.payments.service import PaymentService
from rutina.features.purchases.categories import CategoryService
from rutina.features.purchases.category_router import build_category_router
from rutina.features.purchases.router import build_purchase_router
from rutina.features.purchases.service import PurchaseService
from rutina.features.tasks.router import build_task_router
from rutina.features.tasks.service import TaskService
from rutina.observability import configure_logging, invalid_request, observe_request


def create_app(
    settings: Settings | None = None, *, clock: Callable[[], datetime] = utc_now
) -> FastAPI:
    configure_logging()
    engine = build_engine(settings if settings is not None else Settings())

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        try:
            yield
        finally:
            await engine.dispose()

    app = FastAPI(title="Rutina API", lifespan=lifespan)
    app.middleware("http")(observe_request)
    app.add_exception_handler(RequestValidationError, invalid_request)
    app.include_router(build_health_router(engine))
    app.include_router(build_auth_router(AuthService(engine, clock)))
    app.include_router(build_home_router(HomeService(engine, clock)))
    app.include_router(build_finance_router(FinanceService(engine, clock)))
    app.include_router(build_purchase_router(PurchaseService(engine, clock)))
    app.include_router(build_category_router(CategoryService(engine, clock)))
    app.include_router(build_payment_router(PaymentService(engine, clock)))
    app.include_router(build_note_router(NoteService(engine, clock)))
    app.include_router(build_task_router(TaskService(engine, clock)))
    return app
