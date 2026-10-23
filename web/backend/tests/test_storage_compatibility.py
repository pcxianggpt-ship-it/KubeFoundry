import sqlite3

import pytest

from kubefactory.store.db import connect, get_db_path


def test_fresh_default_and_real_historical_sqlite_data_are_preserved(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("KF_DB_PATH", raising=False)
    assert get_db_path() == str(tmp_path / "kubefactory.db")
    legacy = tmp_path / "kubefoundry.db"
    with sqlite3.connect(legacy) as old:
        old.execute("create table historical_probe (value text)")
        old.execute("insert into historical_probe values ('preserved')")
    assert get_db_path() == str(legacy)
    current = connect()
    try:
        assert current.execute("select value from historical_probe").fetchone()[0] == "preserved"
    finally:
        current.close()
    assert not (tmp_path / "kubefactory.db").exists()


def test_ambiguous_databases_fail_but_explicit_path_is_authoritative(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("KF_DB_PATH", raising=False)
    (tmp_path / "kubefoundry.db").touch()
    (tmp_path / "kubefactory.db").touch()
    with pytest.raises(ValueError, match="both legacy and current"):
        get_db_path()
    monkeypatch.setenv("KF_DB_PATH", str(tmp_path / "selected.db"))
    assert get_db_path() == str(tmp_path / "selected.db")


def test_historical_database_does_not_create_a_replacement_master_key(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("KF_DB_PATH", raising=False)
    (tmp_path / "kubefoundry.db").touch()
    from kubefactory.security.credentials import load_master_key

    with pytest.raises(ValueError, match="existing master key"):
        load_master_key()
    assert not (tmp_path / "credentials").exists()


def test_symbolic_link_database_is_rejected(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("KF_DB_PATH", raising=False)
    outside = tmp_path / "outside.db"
    outside.touch()
    (tmp_path / "kubefoundry.db").symlink_to(outside)
    with pytest.raises(ValueError, match="symbolic link"):
        get_db_path()
