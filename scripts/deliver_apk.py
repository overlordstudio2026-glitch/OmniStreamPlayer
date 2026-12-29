"""OmniStreamPlayer 一條龍 APK 交付腳本（Fail-Closed）。

流程：
1. 由 origin/apk-export 無損提取 app-debug.apk（或 --local-only-verify 沿用現有本機檔）
2. 產出標準三檔名：D_PRO_OmniStream_<ver>.apk、OmniStream_<ver>.apk、app-debug.apk
3. S7 二進位驗證：檔案大小、SHA-256、公鑰憑證 SHA-1/SHA-256、自訂 icon 數量、零秘密檔檢查
4. G-09 同步：呼叫 D_SYS/tools/sync_deliverable_to_drive.py 同步至固定位置並核對本機 DriveFS SHA-256
5. S8 伺服器端回讀：呼叫 D_SYS/Google-Cloud/tools/verify_backup_probe.mjs 實測從 Google 雲端下載比對，
   並直接輸出驗證通過的 Google Drive 手機下載連結與資料夾連結。

任一步驟失敗一律回傳非零退出碼，絕不假報完成。
"""
import argparse
import base64
import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8", line_buffering=True)

PROJECT_ROOT = Path(__file__).resolve().parent.parent
STUDIO_ROOT = PROJECT_ROOT.parent.parent
BUILD_GRADLE = PROJECT_ROOT / "app/build.gradle.kts"
SYNC_TOOL = STUDIO_ROOT / "D_SYS/tools/sync_deliverable_to_drive.py"
BACKUP_DEST_CFG = STUDIO_ROOT / "D_SYS/Google-Cloud/backup-destination.json"
PROBE_TOOL = STUDIO_ROOT / "D_SYS/Google-Cloud/tools/verify_backup_probe.mjs"
RECEIPTS_DIR = STUDIO_ROOT / "D_SYS/Google-Cloud/receipts"
EXPECTED_CERT_SHA1 = "F8:53:60:72:9F:D6:66:00:46:12:A1:52:CE:D4:BA:A5:D0:80:F9:C8"


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest().upper()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().upper()


def read_gradle_version_and_id() -> tuple[str, str]:
    text = BUILD_GRADLE.read_text(encoding="utf-8")
    v_match = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    id_match = re.search(r'applicationId\s*=\s*"([^"]+)"', text)
    if not v_match or not id_match:
        raise RuntimeError(f"無法從 {BUILD_GRADLE} 解析 versionName 或 applicationId")
    return v_match.group(1), id_match.group(1)


def verify_apk_s7(apk_path: Path, expected_app_id: str, expected_version: str) -> dict:
    raw = apk_path.read_bytes()
    if len(raw) < 100_000:
        raise RuntimeError(f"APK 檔案異常過小：{len(raw)} bytes")

    apk_sha = sha256_bytes(raw)
    cert_sha1 = None
    cert_sha256 = None

    with zipfile.ZipFile(apk_path) as z:
        names = z.namelist()
        rsa_files = [n for n in names if n.upper().startswith("META-INF/") and n.upper().endswith(".RSA")]
        if not rsa_files:
            raise RuntimeError("APK 缺少 META-INF/*.RSA 簽章憑證")
        cert_bytes = z.read(rsa_files[0])
        proc = subprocess.run(["keytool", "-printcert", "-rfc"], input=cert_bytes, capture_output=True)
        m = re.search(b"-----BEGIN CERTIFICATE-----(.+?)-----END CERTIFICATE-----", proc.stdout, re.S)
        if not m:
            raise RuntimeError("無法解析 APK 公開憑證")
        der = base64.b64decode(b"".join(m.group(1).split()))
        fmt = lambda d: ":".join(f"{b:02X}" for b in d)
        cert_sha1 = fmt(hashlib.sha1(der).digest())
        cert_sha256 = fmt(hashlib.sha256(der).digest())

        icons = [n for n in names if "ic_launcher" in n]
        if not icons:
            raise RuntimeError("S7 失敗：APK 缺少自訂品牌 ic_launcher 圖示資源")

        suspicious = [
            n for n in names
            if any(n.lower().endswith(ext) for ext in (".keystore", ".jks", ".db", ".sqlite", ".env", ".pem", ".p12"))
        ]
        if suspicious:
            raise RuntimeError(f"S7 失敗：APK 偵測到不應打包的敏感檔案：{suspicious}")

        manifest = z.read("AndroidManifest.xml")
        for marker in (expected_app_id, expected_version):
            if (marker.encode("utf-16-le") not in manifest) and (marker.encode("utf-8") not in manifest):
                raise RuntimeError(f"S7 失敗：AndroidManifest.xml 未檢出預期識別標記：{marker}")

    if cert_sha1 != EXPECTED_CERT_SHA1:
        raise RuntimeError(f"S7 警告：簽章公鑰 SHA-1 與既定憑證不符 ({cert_sha1} != {EXPECTED_CERT_SHA1})")

    return {
        "size_bytes": len(raw),
        "apk_sha256": apk_sha,
        "cert_sha1": cert_sha1,
        "cert_sha256": cert_sha256,
        "launcher_icon_count": len(icons),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="OmniStreamPlayer Fail-Closed APK 交付與雲端回讀驗證")
    parser.add_argument("--version", help="版本字串 YYYYMMDD_HHMM（省略則自動讀 app/build.gradle.kts）")
    parser.add_argument("--local-only-verify", action="store_true", help="不重新 git fetch apk-export，直接使用本機 app-debug.apk")
    parser.add_argument("--dry-run", action="store_true", help="僅執行 S7 靜態檢核並印出後續同步與回讀指令，不寫入 DriveFS 或建立新回執")
    parser.add_argument("--timeout-seconds", type=int, default=180, help="Google Drive 伺服器回讀逾時秒數")
    args = parser.parse_args()

    gradle_version, app_id = read_gradle_version_and_id()
    version = args.version or gradle_version
    print(f"[INFO] 目標套件={app_id} 版本={version}")

    apk_names = [
        f"D_PRO_OmniStream_{version}.apk",
        f"OmniStream_{version}.apk",
        "app-debug.apk",
    ]
    base_apk = PROJECT_ROOT / "app-debug.apk"

    if not args.local_only_verify:
        print("[1/5] 從 origin/apk-export 無損提取 app-debug.apk...")
        subprocess.run(["git", "-C", str(PROJECT_ROOT), "fetch", "origin", "apk-export"], check=True)
        raw_apk = subprocess.check_output(["git", "-C", str(PROJECT_ROOT), "show", "origin/apk-export:app-debug.apk"])
        if not args.dry_run:
            for name in apk_names:
                (PROJECT_ROOT / name).write_bytes(raw_apk)
        else:
            print(f"[DRY-RUN] origin/apk-export:app-debug.apk 大小={len(raw_apk)} bytes")
    else:
        print("[1/5] 使用既有本機 app-debug.apk...")
        if not base_apk.exists():
            print(f"[ERROR] 找不到本機檔案：{base_apk}")
            return 2
        if not args.dry_run:
            for name in apk_names[:2]:
                shutil.copy2(base_apk, PROJECT_ROOT / name)

    target_apk = PROJECT_ROOT / apk_names[0] if (PROJECT_ROOT / apk_names[0]).exists() else base_apk
    print(f"[2/5] 執行 S7 APK 靜態身分與憑證檢查 ({target_apk.name})...")
    s7 = verify_apk_s7(target_apk, app_id, version)
    print(
        f"[PASS S7] size={s7['size_bytes']} bytes | SHA256={s7['apk_sha256']} | "
        f"CERT_SHA1={s7['cert_sha1']} | icons={s7['launcher_icon_count']}"
    )

    dest_cfg = json.loads(BACKUP_DEST_CFG.read_text(encoding="utf-8"))
    cloud_dir = Path(dest_cfg["mount_path"]) / "D_PRO/OmniStreamPlayer"
    rel_paths = [f"D_PRO/OmniStreamPlayer/{name}" for name in apk_names]
    receipt_path = RECEIPTS_DIR / f"omnistream-apk-provider_{version}_{time.strftime('%H%M%S')}.json"

    if args.dry_run:
        print(f"[DRY-RUN] G-09 同步目標：{cloud_dir}")
        print(f"[DRY-RUN] 將執行：python {SYNC_TOOL} {' '.join(rel_paths)}")
        print(f"[DRY-RUN] 將執行：node {PROBE_TOOL} --manifest <temp> --out {receipt_path} --timeout-seconds {args.timeout_seconds} --poll-seconds 10")
        return 0

    print("[3/5] 透過 G-09 (sync_deliverable_to_drive.py) 同步三檔至固定公司雲端資料夾...")
    status_proc = subprocess.run([sys.executable, str(SYNC_TOOL), "--status"], cwd=str(STUDIO_ROOT))
    if status_proc.returncode != 0:
        print("[ERROR] G-09 狀態檢查失敗，停止交付。")
        return 2

    sync_proc = subprocess.run([sys.executable, str(SYNC_TOOL), *rel_paths], cwd=str(STUDIO_ROOT))
    if sync_proc.returncode != 0:
        print("[ERROR] G-09 雲端同步失敗（非 0 退出碼）。")
        return 2

    for name in apk_names:
        dst = cloud_dir / name
        if not dst.exists() or sha256_file(dst) != s7["apk_sha256"]:
            print(f"[ERROR] DriveFS 本機雜湊驗證失敗：{dst}")
            return 2
    print(f"[PASS G-09] DriveFS 本機三檔 SHA-256 一致：{cloud_dir}")

    print("[4/5] 透過 verify_backup_probe.mjs 向 Google 伺服器實測下載回讀驗證...")
    RECEIPTS_DIR.mkdir(parents=True, exist_ok=True)
    manifest = {
        "schema_version": 1,
        "account": dest_cfg["account"],
        "root_id": dest_cfg["root_id"],
        "entries": [
            {"local_path": f"D_PRO/OmniStreamPlayer/{apk_names[0]}", "name": apk_names[0]},
            {"local_path": f"D_PRO/OmniStreamPlayer/{apk_names[1]}", "name": apk_names[1]},
        ],
    }
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".json", delete=False) as tf:
        json.dump(manifest, tf, ensure_ascii=False, indent=2)
        manifest_path = Path(tf.name)

    try:
        probe_proc = subprocess.run(
            [
                "node",
                str(PROBE_TOOL),
                "--manifest",
                str(manifest_path),
                "--out",
                str(receipt_path),
                "--timeout-seconds",
                str(args.timeout_seconds),
                "--poll-seconds",
                "10",
            ],
            cwd=str(STUDIO_ROOT),
        )
    finally:
        manifest_path.unlink(missing_ok=True)

    if probe_proc.returncode != 0 or not receipt_path.exists():
        print(f"[ERROR] Google Drive 伺服器回讀未通過（exit={probe_proc.returncode}），請檢查回執：{receipt_path}")
        return 2

    receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
    if receipt.get("status") != "verified":
        print(f"[ERROR] 雲端回讀狀態非 verified：{receipt.get('status')}")
        return 2

    print("[5/5] 交付完成！驗證通過的手機下載連結（帳號：overlordstudio2026@gmail.com）：")
    parent_id = None
    for entry in receipt.get("entries", []):
        fid = entry.get("file_id")
        ancestry = entry.get("ancestry") or []
        if ancestry and parent_id is None:
            parent_id = ancestry[0]
        print(f"  - {Path(entry['local_path']).name}: https://drive.google.com/file/d/{fid}/view")
    if parent_id:
        print(f"  - 固定交付資料夾: https://drive.google.com/drive/folders/{parent_id}")
    print(f"  - 驗證收據: {receipt_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
