def test_encrypt_password_is_not_plaintext(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    from kubefactory.security.credentials import decrypt_text, encrypt_text

    token = encrypt_text("Secret123!")
    assert token.startswith("KF1.")
    assert token != "Secret123!"
    assert decrypt_text(token) == "Secret123!"
    assert (tmp_path / "credentials" / "master.key").exists()


def test_encrypt_password_uses_random_nonce(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    from kubefactory.security.credentials import decrypt_text, encrypt_text

    first = encrypt_text("Secret123!")
    second = encrypt_text("Secret123!")

    assert first != second
    assert decrypt_text(first) == "Secret123!"
    assert decrypt_text(second) == "Secret123!"


def test_decrypt_rejects_tampered_token(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    from kubefactory.security.credentials import decrypt_text, encrypt_text

    token = encrypt_text("Secret123!")
    tampered = token[:-1] + ("A" if token[-1] != "A" else "B")

    try:
        decrypt_text(tampered)
        assert False, "tampered token should fail"
    except ValueError as exc:
        assert str(exc) == "password decrypt failed"


def test_existing_base64_master_key_is_reused(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    credentials_dir = tmp_path / "credentials"
    credentials_dir.mkdir()
    (credentials_dir / "master.key").write_text(
        "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=\n",
        encoding="utf-8",
    )
    (credentials_dir / "master.key").chmod(0o600)

    from kubefactory.security.credentials import decrypt_text, encrypt_text

    token = encrypt_text("Secret123!")

    assert token.startswith("KF1.")
    assert decrypt_text(token) == "Secret123!"


def test_legacy_fixed_ciphertext_still_decrypts_after_package_rename(tmp_path, monkeypatch):
    monkeypatch.setenv("KF_DATA_DIR", str(tmp_path))
    monkeypatch.delenv("KF_DB_PATH", raising=False)
    key_dir = tmp_path / "credentials"
    key_dir.mkdir(mode=0o700)
    key_path = key_dir / "master.key"
    key = b"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
    key_path.write_bytes(key)
    key_path.chmod(0o600)
    # Fixed AES-CTR/HMAC fixture derived with the original KubeFoundry domain values.
    token = (
        "KF1.AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh-3H7IjPMhgcEvhlUJYmKj6"
        "UA_tYjEgomJycES4C6kUt8TgJ21DOhnpapDpw93W9bmmGEsSfA8"
    )
    from kubefactory.security.credentials import decrypt_text

    assert decrypt_text(token) == "Legacy-凭据-Pass123!"
    assert key_path.read_bytes() == key
