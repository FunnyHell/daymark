"""Собирает комплект для сервера: build/daymark-server-<версия>.tar.gz (папка daymark-server с setup.sh, .env и compose).

Исходники на сервере не нужны: образ скачивается из ghcr.io, обновляет его контейнер updater.
Запуск: python3 tools/make_server_kit.py [--out build] [--version 0.2.37] [--owner funnyhell]
Версия по умолчанию - содержимое файла VERSION. Секретов в комплекте нет: в .env только лимиты и владелец образа.
"""
import argparse
import io
import pathlib
import tarfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
FILES = ("README.txt", "setup.sh", "docker-compose.yml")
MODES = {"setup.sh": 0o755, ".env": 0o600}
FOLDER = "daymark-server"
# Фиксированная дата: один и тот же комплект собирается в один и тот же архив.
MTIME = 1_767_225_600  # 2026-01-01


def build(out_dir, version, owner):
    env = {
        "GH_OWNER": owner,
        "MAX_ACCOUNTS": "20",
        "MAX_SNAPSHOT_BYTES": str(32 << 20),
        "PORT": "8083",
        "BIND_ADDRESS": "0.0.0.0",
    }
    kit = ROOT / "deploy" / "kit"
    files = {name: (kit / name).read_bytes() for name in FILES}
    files[".env"] = "".join(f"{k}={v}\n" for k, v in env.items()).encode()

    out = pathlib.Path(out_dir) / f"daymark-server-{version}.tar.gz"
    out.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(out, "w:gz") as tar:
        folder = tarfile.TarInfo(FOLDER)
        folder.type, folder.mode, folder.mtime = tarfile.DIRTYPE, 0o755, MTIME
        tar.addfile(folder)
        for name, data in files.items():
            data = data.replace(b"\r\n", b"\n")  # комплект уедет на Linux
            info = tarfile.TarInfo(f"{FOLDER}/{name}")
            info.size, info.mode, info.mtime = len(data), MODES.get(name, 0o644), MTIME
            tar.addfile(info, io.BytesIO(data))
    return out


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default=str(ROOT / "build"))
    parser.add_argument("--version", default=(ROOT / "VERSION").read_text(encoding="utf-8").strip())
    parser.add_argument("--owner", default="funnyhell")
    args = parser.parse_args()
    print(build(args.out, args.version, args.owner))


if __name__ == "__main__":
    main()
