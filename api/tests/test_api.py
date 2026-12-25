from pathlib import Path

import psycopg
import pytest
import yaml
from fastapi.testclient import TestClient

import main


@pytest.fixture
def client(monkeypatch):
    for key, value in {
        "DB_HOST": "db.invalid",
        "DB_NAME": "istmd",
        "DB_USER": "reader",
        "DB_PASSWORD": "gizli",
    }.items():
        monkeypatch.setenv(key, value)
    # TestClient "with" ile açılmadığı için başlangıç beklemesi çalışmaz.
    return TestClient(main.app)


class FakeConnection:
    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def execute(self, query):
        assert query == "SELECT 1"


def test_health_ok(client, monkeypatch):
    monkeypatch.setattr(psycopg, "connect", lambda **kwargs: FakeConnection())
    response = client.get("/api/v1/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "database": "up"}


def test_health_database_down(client, monkeypatch):
    def refuse(**kwargs):
        raise psycopg.OperationalError("connection to 10.156.0.2 refused")

    monkeypatch.setattr(psycopg, "connect", refuse)
    response = client.get("/api/v1/health")
    assert response.status_code == 503
    assert response.json()["error"] == "database unreachable"
    assert "10.156.0.2" not in response.text


def test_trips_by_class_totals_and_cache(client, monkeypatch):
    rows = [
        {"class_id": 2, "class_name": "Walk", "trip_count": 3, "dominant_trip_count": 1},
        {"class_id": 6, "class_name": "Bus", "trip_count": 2, "dominant_trip_count": 2},
    ]
    calls = []

    class StatsConnection(FakeConnection):
        def execute(self, query):
            calls.append(query)
            return self

        def fetchone(self):
            return {"n": 4}

        def fetchall(self):
            return rows

    monkeypatch.setattr(main, "_stats_cache", None)
    monkeypatch.setattr(psycopg, "connect", lambda **kwargs: StatsConnection())
    expected = {"total_trips": 4, "unlabeled_trips": 1, "classes": rows}
    assert client.get("/api/v1/stats/trips-by-class").json() == expected
    assert client.get("/api/v1/stats/trips-by-class").json() == expected
    assert len(calls) == 2  # ikinci istek önbellekten


def test_trips_by_class_database_error(client, monkeypatch):
    def refuse(**kwargs):
        raise psycopg.OperationalError("connection to 10.156.0.2 refused")

    monkeypatch.setattr(main, "_stats_cache", None)
    monkeypatch.setattr(psycopg, "connect", refuse)
    response = client.get("/api/v1/stats/trips-by-class")
    assert response.status_code == 503
    assert "10.156.0.2" not in response.text


def test_gateway_spec_covers_all_endpoints():
    spec = yaml.safe_load((Path(main.__file__).parent / "openapi.yaml").read_text("utf-8"))
    methods = {"get", "post", "put", "patch", "delete"}

    def endpoints(paths):
        return {(p, m) for p, ops in paths.items() for m in ops if m in methods}

    assert endpoints(spec["paths"]) == endpoints(main.app.openapi()["paths"])
