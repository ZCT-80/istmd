"""TransportSense API. Bağlantı ayarları ortam değişkenlerinden okunur:
DB_HOST, DB_PORT (varsayılan 5432), DB_NAME, DB_USER, DB_PASSWORD.
"""

import logging
import os
import time
from contextlib import asynccontextmanager

import psycopg
from fastapi import FastAPI
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse

log = logging.getLogger("uvicorn.error")

# Cloud Run'ın VPC bağlantısı yeni açılan bir kopyada birkaç saniye gecikebilir.
STARTUP_WAIT_SECONDS = float(os.environ.get("DB_STARTUP_WAIT_SECONDS", "30"))


def check_database() -> bool:
    """Veritabanına bağlanıp basit bir sorgu çalıştırır."""
    try:
        with psycopg.connect(
            host=os.environ["DB_HOST"],
            port=os.environ.get("DB_PORT", "5432"),
            dbname=os.environ["DB_NAME"],
            user=os.environ["DB_USER"],
            password=os.environ["DB_PASSWORD"],
            connect_timeout=5,
            options="-c statement_timeout=5000",
        ) as conn:
            conn.execute("SELECT 1")
        return True
    except psycopg.Error as exc:
        # Ayrıntı yalnızca loga yazılır, istemciye gönderilmez.
        log.error("Veritabanı kontrolü başarısız: %s", exc)
        return False


def wait_for_database() -> None:
    """Veritabanını bekler; süre dolarsa API yine açılır ve 503 bildirir."""
    deadline = time.monotonic() + STARTUP_WAIT_SECONDS
    while not check_database() and time.monotonic() < deadline:
        time.sleep(1)


@asynccontextmanager
async def lifespan(app: FastAPI):
    await run_in_threadpool(wait_for_database)
    yield


app = FastAPI(title="TransportSense API", version="1.0.0", lifespan=lifespan)


@app.get("/api/v1/health")
def health():
    if check_database():
        return {"status": "ok", "database": "up"}
    return JSONResponse(
        status_code=503,
        content={"status": "error", "database": "down", "error": "database unreachable"},
    )
