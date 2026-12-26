#!/usr/bin/env python3
"""
將 knowledge_packs/sources/*.json 驗證並打包輸出至 dist/knowledge/，
同時產生含版本號與 SHA-256 的 manifest.json，供 GitHub Releases 單向發布。
"""
import hashlib
import json
import math
import shutil
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC_DIR = ROOT / "knowledge_packs" / "sources"
OUT_DIR = ROOT / "dist" / "knowledge"
RELEASE_BASE_URL = "https://raw.githubusercontent.com/evan03207/picnick/main/knowledge_packs/sources"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    h.update(path.read_bytes())
    return h.hexdigest()


def main() -> None:
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    packs = []

    if SRC_DIR.exists():
        for src in sorted(SRC_DIR.glob("*.json")):
            data = json.loads(src.read_text(encoding="utf-8"))
            pack_id = data["packId"]
            pack_type = data["type"]
            region = data.get("region", "GLOBAL")
            version = int(data.get("version", 1))

            dest = OUT_DIR / f"{pack_id}.json"
            shutil.copy2(src, dest)
            size_kb = max(1, math.ceil(dest.stat().st_size / 1024))
            packs.append(
                {
                    "packId": pack_id,
                    "type": pack_type,
                    "region": region,
                    "version": version,
                    "downloadUrl": f"{RELEASE_BASE_URL}/{dest.name}",
                    "sha256": sha256_file(dest),
                    "approxSizeKb": size_kb,
                }
            )

    manifest = {"schemaVersion": 1, "packs": packs}
    (OUT_DIR / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"Built {len(packs)} knowledge packs -> {OUT_DIR}")


if __name__ == "__main__":
    main()
