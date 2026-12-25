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


def test_gateway_spec_covers_all_endpoints():
    spec = yaml.safe_load((Path(main.__file__).parent / "openapi.yaml").read_text("utf-8"))
    methods = {"get", "post", "put", "patch", "delete"}

    def endpoints(paths):
        return {(p, m) for p, ops in paths.items() for m in ops if m in methods}

    assert endpoints(spec["paths"]) == endpoints(main.app.openapi()["paths"])
