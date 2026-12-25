"""TransportSense API. Bağlantı ayarları ortam değişkenlerinden okunur:
DB_HOST, DB_PORT (varsayılan 5432), DB_NAME, DB_USER, DB_PASSWORD.
"""

import logging
import os
import threading
import time
from contextlib import asynccontextmanager

import psycopg
from fastapi import FastAPI
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse
from psycopg.rows import dict_row

log = logging.getLogger("uvicorn.error")

# Cloud Run'ın VPC bağlantısı yeni açılan bir kopyada birkaç saniye gecikebilir.
STARTUP_WAIT_SECONDS = float(os.environ.get("DB_STARTUP_WAIT_SECONDS", "30"))


# Etiket tablosu büyük olduğu için istatistik sonucu bu süre boyunca saklanır.
STATS_CACHE_SECONDS = 300

# Bir trip birden fazla sınıf içerebilir (yürüyüş + otobüs gibi).
# Etiketler trip'in bütün telefon oturumlarına aynı yazıldığından, her trip için
# etiketi olan tek bir oturum okunur.
TRIPS_BY_CLASS_SQL = """
WITH chosen AS (
    SELECT t.trip_id, s.session_id
    FROM trips t
    CROSS JOIN LATERAL (
        SELECT rs.session_id
        FROM recording_sessions rs
        WHERE rs.trip_id = t.trip_id
          AND EXISTS (SELECT 1 FROM label_streams l
                      WHERE l.session_id = rs.session_id
                        AND l.coarse_label_id IS NOT NULL)
        ORDER BY rs.position_id
        LIMIT 1
    ) s
), per_trip AS (
    SELECT c.trip_id, l.coarse_label_id, count(*) AS samples
    FROM chosen c
    JOIN label_streams l ON l.session_id = c.session_id
    WHERE l.coarse_label_id IS NOT NULL
    GROUP BY c.trip_id, l.coarse_label_id
), ranked AS (
    SELECT *, row_number() OVER (
        PARTITION BY trip_id ORDER BY samples DESC, coarse_label_id) AS rank
    FROM per_trip
)
SELECT ct.label_id AS class_id,
       ct.label_name AS class_name,
       count(r.trip_id) AS trip_count,
       count(r.trip_id) FILTER (WHERE r.rank = 1) AS dominant_trip_count
FROM label_coarse_types ct
LEFT JOIN ranked r ON r.coarse_label_id = ct.label_id
GROUP BY ct.label_id, ct.label_name
ORDER BY ct.label_id
"""


def connect(statement_timeout_ms: int = 5000):
    return psycopg.connect(
        host=os.environ["DB_HOST"],
        port=os.environ.get("DB_PORT", "5432"),
        dbname=os.environ["DB_NAME"],
        user=os.environ["DB_USER"],
        password=os.environ["DB_PASSWORD"],
        connect_timeout=5,
        options=f"-c statement_timeout={statement_timeout_ms}",
        row_factory=dict_row,
    )


def check_database() -> bool:
    """Veritabanına bağlanıp basit bir sorgu çalıştırır."""
    try:
        with connect() as conn:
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


_stats_lock = threading.Lock()
_stats_cache: tuple[float, dict] | None = None


def load_trips_by_class() -> dict:
    # Gateway 60 saniyede vazgeçer; sorgu ondan önce kesilir.
    with connect(statement_timeout_ms=45000) as conn:
        total = conn.execute("SELECT count(*) AS n FROM trips").fetchone()["n"]
        classes = conn.execute(TRIPS_BY_CLASS_SQL).fetchall()
    labeled = sum(row["dominant_trip_count"] for row in classes)
    return {
        "total_trips": total,
        "unlabeled_trips": total - labeled,
        "classes": classes,
    }


@app.get("/api/v1/stats/trips-by-class")
def trips_by_class():
    global _stats_cache
    with _stats_lock:
        if _stats_cache is None or time.monotonic() - _stats_cache[0] > STATS_CACHE_SECONDS:
            try:
                _stats_cache = (time.monotonic(), load_trips_by_class())
            except psycopg.Error as exc:
                log.error("Trip dağılımı okunamadı: %s", exc)
                return JSONResponse(status_code=503, content={"error": "database query failed"})
        return _stats_cache[1]
