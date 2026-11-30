#!/usr/bin/env python3
"""Exercise catalog administration through the actual Core HTTP API on an isolated fixture."""

import argparse
import base64
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from io import BytesIO
import json
import os
from pathlib import Path
import socket
import subprocess
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import ProxyHandler, Request, build_opener
import uuid
import zipfile

import openpyxl
from PIL import Image
import psycopg

ROOT = Path(__file__).resolve().parents[1]
OPENER = build_opener(ProxyHandler({}))
PASSWORD = "LocalFixture-Only-818"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_http(url, process):
    deadline = time.monotonic() + 75
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"Process exited with {process.returncode}")
        try:
            with OPENER.open(url, timeout=2) as response:
                if response.status == 200:
                    return
        except (URLError, TimeoutError):
            time.sleep(0.15)
    raise TimeoutError(url)


def image(index):
    out = BytesIO()
    format_name = "JPEG" if index % 2 else "PNG"
    Image.new("RGB", (44, 32), (index % 256, index // 256, 102)).save(out, format=format_name)
    return out.getvalue()


def image_file(index):
    suffix = "jpg" if index % 2 else "png"
    return f"目录/测试画（{index:04d}）.{suffix}"


def art_archive(first, last):
    out = BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as archive:
        for index in range(first, last + 1):
            archive.writestr(image_file(index), image(index))
    return out.getvalue()


def workbook(count):
    out = BytesIO()
    book = openpyxl.Workbook()
    book.active.title = "使用说明"
    book.active.append(["请查看下一张表"])
    sheet = book.create_sheet("国画清单")
    sheet.append(["合成画作目录"])
    sheet.append([])
    sheet.append(["高清原图文件名", "画 作 名 称", "创作朝代", "编号", "画家", "内部备注"])
    for index in range(1, count + 1):
        # The Excel reference varies parentheses, extension case and path style.
        sheet.append([image_file(index).replace("/", "\\").replace("（", "(").replace("）", ")").upper(),
                      "山水 同名" if index in (1, 2) else f"合成画作 {index:04d}", "清",
                      index, "测试画家", "不公开的单元格"])
        sheet.cell(index + 3, 4).number_format = "0000"
    book.save(out)
    book.close()
    return out.getvalue()


def run_api(port, connection):
    base = f"http://127.0.0.1:{port}"
    admin = "/api/v1/admin"

    def request(path, method="GET", data=None, token=None, status=200):
        headers = {"Accept": "*/*"}
        if token:
            headers["Authorization"] = "Bearer " + token
        if isinstance(data, bytes):
            headers["Content-Type"] = "application/octet-stream"
        elif data is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(data, ensure_ascii=False).encode()
        try:
            response = OPENER.open(Request(base + path, data=data, headers=headers, method=method), timeout=45)
        except HTTPError as error:
            response = error
        with response:
            body = response.read()
            assert response.status == status, (method, path, response.status, status, body[:1200])
            if "json" in response.headers.get("Content-Type", ""):
                return json.loads(body)
            return body

    def register(username):
        return request("/api/auth/register", "POST",
                       dict(username=username, password=PASSWORD, fullName="合成测试", email=f"{username}@example.test"))["data"]

    def login(username):
        return request("/api/auth/login", "POST", dict(username=username, password=PASSWORD))["data"]["token"]

    owner = register("fixture_owner")
    member = register("fixture_editor")
    register("fixture_regular")
    user = login("fixture_editor")
    request(admin + "/session", status=401)
    request(admin + "/session", token=user, status=403)
    connection.execute("UPDATE catalog_users SET role = 'ROLE_ADMIN' WHERE id = %s", (owner["userId"],))
    token = login("fixture_owner")
    assert request(admin + "/session", token=token)["username"] == "fixture_owner"
    assert request("/api/user/profile", token=token)["data"]["role"] == "ROLE_ADMIN"
    account = admin + f"/accounts/{member['userId']}"
    self_account = admin + f"/accounts/{owner['userId']}"
    request(self_account, "PATCH", {"enabled": False}, token, status=409)
    request(account, "PATCH", {"enabled": False}, token)
    request("/api/user/profile", token=user, status=401)
    request("/api/auth/login", "POST", dict(username="fixture_editor", password=PASSWORD), status=401)
    request(account, "PATCH", {"enabled": True}, token)
    user = login("fixture_editor")
    request(account, "PATCH", {"role": "ROLE_ADMIN"}, token)
    assert request(admin + "/session", token=user)["role"] == "ROLE_ADMIN"
    request(self_account, "PATCH", {"role": "ROLE_USER"}, user)
    request(admin + "/session", token=token, status=403)
    request(account, "PATCH", {"role": "ROLE_USER"}, user, status=409)
    request(self_account, "PATCH", {"role": "ROLE_ADMIN"}, user)

    batch = dict(id=str(uuid.uuid4()), label="合成 500 幅", source="隔离馆藏", rights="合成图片")
    assert request(admin + "/imports", "POST", batch, token)["id"] == batch["id"]
    assert request(admin + "/imports", "POST", batch, token)["id"] == batch["id"]
    path = admin + "/imports/" + batch["id"]
    request(path + "/workbook?" + urlencode({"name": "首批测试.xlsx"}), "PUT", workbook(500), token)
    request(path + "/images?" + urlencode({"path": "第一批.zip"}), "POST", art_archive(1, 495), token)
    before = request(path, token=token)
    mapping = before["suggestion"]
    assert (mapping["sheet"], mapping["headerRow"]) == ("国画清单", 3)
    request(path + "/mapping", "PUT", dict(mapping=mapping, remember=True, version=before["summary"]["version"]), token)
    review = request(path, token=token)
    assert Counter(row["state"] for row in review["rows"]) == {"READY": 495, "NEEDS_REVIEW": 5}
    first = review["rows"][0]
    assert first["number"] == "0001" and first["imagePath"] == image_file(1)
    assert "有同名作品，请核对来源和图片" in first["issues"]
    draft_media = path + "/image?" + urlencode({"path": image_file(1)})
    assert request(draft_media, token=token) == image(1)
    request(draft_media, status=401)
    assert request("/api/v1/paintings?page=0&size=1")["totalElements"] == 0

    selected = [row["row"] for row in review["rows"] if row["state"] == "READY"]
    intent = dict(requestId=str(uuid.uuid4()), rows=selected, version=review["summary"]["version"])
    request(path + "/publications", "POST", dict(intent, rows=selected + [503]), token, status=409)
    # Duplicate clicks while the first request is still running use one receipt.
    with ThreadPoolExecutor(max_workers=2) as executor:
        calls = [executor.submit(request, path + "/publications", "POST", intent, token) for _ in range(2)]
        receipt, replay = [call.result() for call in calls]
    assert receipt == replay and len(receipt["rows"]) == 495
    assert datetime.fromisoformat(receipt["createdAt"]).year >= 2026
    assert request(path + "/publications", "POST", intent, token) == receipt
    assert request("/api/v1/paintings?page=0&size=1")["totalElements"] == 495
    review = request(path, token=token)
    assert len(review["receipts"]) == 1 and review["summary"]["publishedRows"] == 495
    assert Counter(row["state"] for row in review["rows"]) == {"PUBLISHED": 495, "NEEDS_REVIEW": 5}

    request(path + "/images?" + urlencode({"path": "补图.zip"}), "POST", art_archive(496, 500), token)
    review = request(path, token=token)
    second_rows = [row["row"] for row in review["rows"] if row["state"] == "READY"]
    assert second_rows == [499, 500, 501, 502, 503]
    second = request(path + "/publications", "POST", dict(requestId=str(uuid.uuid4()), rows=second_rows,
                     version=review["summary"]["version"]), token)
    assert len(second["rows"]) == 5
    assert request("/api/v1/paintings?page=0&size=1")["totalElements"] == 500
    review = request(path, token=token)
    assert len(review["receipts"]) == 2 and review["summary"]["publishedRows"] == 500
    painting = review["rows"][0]["paintingId"]
    details = request("/api/v1/paintings/" + painting, token=token)
    assert details["title"] == "山水 同名" and "不公开的单元格" not in json.dumps(details, ensure_ascii=False)
    assert request(details["image"]["contentUrl"]) == image(1)
    if details["image"].get("previewUrl"):
        assert request(details["image"]["previewUrl"]).startswith(b"\xff\xd8")
    assert request(path + f"/paintings/{painting}/withdraw", "POST", token=token)["state"] == "WITHDRAWN"
    request("/api/v1/paintings/" + painting, token=token, status=404)
    request(details["image"]["contentUrl"], status=404)
    assert request("/api/v1/paintings?page=0&size=1")["totalElements"] == 499
    audit = request(admin + "/audit", token=token)
    assert all(datetime.fromisoformat(entry["createdAt"]).year >= 2026 for entry in audit)
    actions = Counter(entry["action"] for entry in audit)
    assert actions["PUBLISH_PAINTINGS"] == 2 and actions["WITHDRAW_PAINTING"] == 1
    assert actions["DISABLE_LOGIN"] == 1 and actions["ENABLE_LOGIN"] == 1
    assert len(request(admin + "/accounts?q=fixture_editor", token=token)["items"]) == 1
    return {"rows": 500, "selectedPublication": 495, "followUpPublication": 5, "afterWithdrawal": 499,
            "publishReceipts": 2, "publicImageContentMatches": True, "auditActions": dict(actions),
            "firstBatchId": receipt["batchId"], "accountControls": "PASS"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("pg-bin", "jar", "fixture"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--web", type=Path)
    parser.add_argument("--playwright-module", type=Path)
    args = parser.parse_args()
    args.fixture = args.fixture.resolve()
    args.fixture.mkdir(mode=0o700)
    pg, port = free_port(), free_port()
    web_port = free_port()
    env = {"PATH": os.environ["PATH"], "HOME": str(args.fixture), "LANG": "C.UTF-8"}
    data = args.fixture / "postgres"
    pg_ctl = [str(args.pg_bin / "pg_ctl"), "-D", str(data)]
    pg_started = False
    core = web = None
    try:
        subprocess.run([str(args.pg_bin / "initdb"), "-D", str(data), "-U", "fixture_migrator",
                        "-A", "trust", "--locale=C", "--encoding=UTF8"], env=env, check=True, stdout=subprocess.DEVNULL)
        subprocess.run(pg_ctl + ["-w", "-l", str(args.fixture / "postgres.log"), "-o",
                                 f"-h 127.0.0.1 -p {pg} -c unix_socket_directories=''", "start"],
                       env=env, check=True, stdout=subprocess.DEVNULL)
        pg_started = True
        with psycopg.connect(host="127.0.0.1", port=pg, user="fixture_migrator", dbname="postgres", autocommit=True) as db:
            db.execute("CREATE DATABASE catalog_admin_fixture")
        conn_params = dict(host="127.0.0.1", port=pg, user="fixture_migrator", dbname="catalog_admin_fixture", autocommit=True)
        jdbc = f"jdbc:postgresql://127.0.0.1:{pg}/catalog_admin_fixture"
        with psycopg.connect(**conn_params) as db:
            migrations = sorted((ROOT / "tests/fixtures/full_startup").glob("V*.sql"))
            migrations += sorted((ROOT / "db/postgres/migrations").glob("V*.sql"))
            assert [migration.name[:4] for migration in migrations] == [f"V{i:03}" for i in range(1, 20)]
            for migration in migrations:
                db.execute(migration.read_text(), prepare=False)
            db.execute("CREATE ROLE fixture_runtime LOGIN; GRANT USAGE ON SCHEMA public TO fixture_runtime; "
                       "GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO fixture_runtime; "
                       "GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO fixture_runtime;", prepare=False)
            config = {
                "server.address": "127.0.0.1", "server.port": port,
                "spring.datasource.url": jdbc, "spring.datasource.username": "fixture_runtime",
                "spring.datasource.driver-class-name": "org.postgresql.Driver",
                "spring.flyway.enabled": "false", "spring.jpa.hibernate.ddl-auto": "none",
                "spring.jpa.database-platform": "org.hibernate.dialect.PostgreSQLDialect",
                "auralink.jwt.secret": base64.b64encode(os.urandom(48)).decode(),
                "auralink.cors.allowed-origins": f"http://127.0.0.1:{web_port}",
                "auralink.unified-import.require-succeeded": "false", "auralink.paintings.import-enabled": "false",
                "auralink.catalog-admin.enabled": "true", "auralink.catalog-admin.storage-root": args.fixture / "catalog-admin",
            }
            for name in ("catalog-read", "catalog-auth"):
                config[f"auralink.{name}.enabled"] = "true"
                config[f"auralink.{name}.datasource.jdbc-url"] = jdbc
                config[f"auralink.{name}.datasource.username"] = "fixture_runtime"
            for name in ("catalog-critic", "catalog-guide", "guide", "critic", "creations",
                         "workflows", "creation-providers", "assistant", "vmm-managed"):
                config[f"auralink.{name}.enabled"] = "false"
            for key in ("storage.upload-dir", "storage.audio-dir", "storage.legacy-frontend-audio-dir",
                        "media-assets.managed-dir", "paintings.picture-dir"):
                folder = args.fixture / key.replace(".", "-")
                folder.mkdir()
                config[f"auralink.{key}"] = folder
            config_file = args.fixture / "application.properties"
            config_file.write_text("".join(f"{key}={value}\n" for key, value in config.items()))
            jar = args.jar.resolve()
            unpack = args.fixture / "jar"
            with zipfile.ZipFile(jar) as archive:
                for name in archive.namelist():
                    if name.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                        assert ".." not in Path(name).parts
                        archive.extract(name, unpack)
            probe = args.fixture / "probe"
            probe.mkdir()
            classpath = f"{unpack / 'BOOT-INF/classes'}:{unpack / 'BOOT-INF/lib/*'}"
            subprocess.run(["javac", "-cp", classpath, "-d", str(probe),
                            str(ROOT / "tests/fixtures/CatalogAdminStartupProbe.java")],
                           check=True, env=env, cwd=args.fixture)
            with (args.fixture / "core.log").open("w") as log:
                core = subprocess.Popen(["java", f"-Dloader.path={probe}",
                                         "-Dloader.main=com.auralink.ops.round51.CatalogAdminStartupProbe",
                                         "-cp", str(jar), "org.springframework.boot.loader.launch.PropertiesLauncher",
                                         "--spring.profiles.active=catalog-postgres-production",
                                         f"--spring.config.additional-location=file:{config_file}"],
                                        env=env, cwd=args.fixture, stdout=log, stderr=subprocess.STDOUT)
            wait_http(f"http://127.0.0.1:{port}/api/health", core)
            result = run_api(port, db)
        (args.fixture / "api-result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
        print(json.dumps(result, ensure_ascii=False), flush=True)
        if args.web:
            (args.fixture / "browser-workbook.xlsx").write_bytes(workbook(3))
            (args.fixture / "browser-initial.zip").write_bytes(art_archive(1, 2))
            (args.fixture / "browser-followup.zip").write_bytes(art_archive(3, 3))
            if not args.playwright_module:
                raise ValueError("--web requires --playwright-module")
            web_env = dict(env, NEXT_PUBLIC_API_BASE_URL=f"http://127.0.0.1:{port}", NEXT_TELEMETRY_DISABLED="1")
            with (args.fixture / "web.log").open("w") as log:
                web = subprocess.Popen(["node", "node_modules/next/dist/bin/next", "dev", "--hostname",
                                        "127.0.0.1", "--port", str(web_port)],
                                       env=web_env, cwd=args.web, stdout=log, stderr=subprocess.STDOUT)
            wait_http(f"http://127.0.0.1:{web_port}/admin", web)
            browser_env = dict(web_env, ADMIN_WEB_URL=f"http://127.0.0.1:{web_port}", ADMIN_FIXTURE=str(args.fixture),
                               PLAYWRIGHT_MODULE=str(args.playwright_module), HOME=os.environ["HOME"])
            subprocess.run(["node", "tests/admin.browser.mjs"], env=browser_env, cwd=args.web,
                           check=True, timeout=120)
    finally:
        for process in (web, core):
            if process is not None and process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
        if pg_started:
            subprocess.run(pg_ctl + ["-w", "-m", "fast", "stop"], env=env, check=True, stdout=subprocess.DEVNULL)


if __name__ == "__main__":
    main()
