"""Local directory scanning, NFC path checks, small-file TAR packing, chunking, and offline receipt verification."""
from __future__ import annotations

import hashlib
import io
import json
import tarfile
import unicodedata
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Tuple

EXCLUDED_DIRS = {".hdg", ".git", ".hg", ".svn", "__pycache__", "node_modules"}
EXCLUDED_FILES = {".env", ".DS_Store", "Thumbs.db"}

DEFAULT_POLICY = {
    "small_file_max_bytes": 1024 * 1024,
    "small_file_min_count": 500,
    "pack_max_files": 1000,
    "pack_max_bytes": 128 * 1024 * 1024,
    "chunk_size_bytes": 8 * 1024 * 1024,
    "max_concurrency": 4,
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.hexdigest()


def normalize_relpath(rel: str) -> str:
    norm = unicodedata.normalize("NFC", rel.replace("\\", "/"))
    if norm.startswith("./"):
        norm = norm[2:]
    return norm


def classify_modality(relpath: str) -> str:
    ext = Path(relpath).suffix.lstrip(".").lower()
    if ext in ("csv", "json", "jsonl"):
        return ext
    if ext in ("jpg", "jpeg", "png", "webp", "gif", "tif", "tiff"):
        return "image"
    if ext in ("wav", "mp3", "ogg", "flac"):
        return "audio"
    if ext in ("mp4", "webm"):
        return "video"
    if ext in ("txt", "md"):
        return "text"
    return "binary"


@dataclass
class PlannedEntry:
    local_path: Path
    rel_path: str
    bytes: int
    sha256: str
    modality: str
    subset: str = "default"
    split: str = "other"
    sample_id: str = ""
    operation: str = "add"
    expected_old_sha256: Optional[str] = None
    object_index: int = 0
    member_index: int = 0


@dataclass
class PlannedObject:
    object_index: int
    kind: str  # FILE or PACK
    display_name: str
    total_bytes: int
    sha256: str
    part_size: int
    part_count: int
    local_file: Optional[Path] = None
    members: List[PlannedEntry] = field(default_factory=list)


@dataclass
class TransferPlan:
    root: Path
    mode: str
    strategy: str
    policy: Dict[str, int]
    entries: List[PlannedEntry] = field(default_factory=list)
    objects: List[PlannedObject] = field(default_factory=list)
    excluded: List[str] = field(default_factory=list)
    errors: List[Dict[str, object]] = field(default_factory=list)
    manifest_digest: str = ""

    def raise_for_errors(self) -> None:
        if self.errors:
            msgs = "; ".join(f"{e.get('path','')}: {e.get('message','')}" for e in self.errors[:5])
            raise ValueError(f"预检发现 {len(self.errors)} 项阻断错误: {msgs}")

    def write_report(self, dest: str | Path) -> None:
        p = Path(dest)
        p.write_text(json.dumps({
            "mode": self.mode,
            "strategy": self.strategy,
            "manifest_digest": self.manifest_digest,
            "total_files": len(self.entries),
            "total_objects": len(self.objects),
            "packs": sum(1 for o in self.objects if o.kind == "PACK"),
            "excluded": self.excluded,
            "errors": self.errors,
        }, ensure_ascii=False, indent=2), encoding="utf-8")


def _build_pack_tar(members: List[PlannedEntry], dest_tar: Path) -> Tuple[int, str]:
    with tarfile.open(dest_tar, "w", format=tarfile.PAX_FORMAT) as tf:
        for m in members:
            info = tarfile.TarInfo(name=m.rel_path)
            info.size = m.bytes
            info.mtime = 0
            info.uid = 0
            info.gid = 0
            info.uname = ""
            info.gname = ""
            with m.local_path.open("rb") as f:
                tf.addfile(info, f)
    return dest_tar.stat().st_size, sha256_file(dest_tar)


def build_plan(
    root_dir: str | Path,
    mode: str = "append",
    strategy: str = "auto",
    subset: str = "default",
    split: str = "other",
    policy: Optional[Dict[str, int]] = None,
    staging_dir: Optional[Path] = None,
) -> TransferPlan:
    root = Path(root_dir).resolve()
    pol = dict(DEFAULT_POLICY)
    if policy:
        pol.update(policy)
    plan = TransferPlan(root=root, mode=mode, strategy=strategy, policy=pol)
    if not root.is_dir():
        plan.errors.append({"path": str(root), "code": "NOT_DIR", "message": "本地目录不存在"})
        return plan

    seen_lower: Dict[str, str] = {}
    for p in sorted(root.rglob("*")):
        rel_obj = p.relative_to(root)
        parts = rel_obj.parts
        if any(seg in EXCLUDED_DIRS for seg in parts) or p.name in EXCLUDED_FILES or p.name.endswith(".part"):
            if p.is_file():
                plan.excluded.append(normalize_relpath(rel_obj.as_posix()))
            continue
        if p.is_symlink():
            plan.errors.append({"path": rel_obj.as_posix(), "code": "SYMLINK_FORBIDDEN", "message": "禁止上传符号链接"})
            continue
        if not p.is_file():
            continue
        rel = normalize_relpath(rel_obj.as_posix())
        lower = rel.lower()
        if lower in seen_lower:
            plan.errors.append({"path": rel, "code": "CASE_CONFLICT", "message": f"路径大小写冲突: {seen_lower[lower]}"})
            continue
        seen_lower[lower] = rel
        size = p.stat().st_size
        if size == 0:
            plan.errors.append({"path": rel, "code": "EMPTY_FILE", "message": "不接受空文件"})
            continue
        # Detect subset/split from optional top-level folders if caller leaves defaults
        entry_subset, entry_split = subset, split
        if split == "other" and parts and parts[0] in ("train", "validation", "test"):
            entry_split = parts[0]
        plan.entries.append(PlannedEntry(
            local_path=p,
            rel_path=rel,
            bytes=size,
            sha256=sha256_file(p),
            modality=classify_modality(rel),
            subset=entry_subset,
            split=entry_split,
        ))

    if not plan.entries and not plan.errors:
        plan.errors.append({"path": str(root), "code": "EMPTY_DIR", "message": "目录中没有可上传文件"})
        return plan

    # Stable manifest digest
    md = hashlib.sha256()
    for e in sorted(plan.entries, key=lambda x: (x.subset, x.split, x.rel_path)):
        md.update(f"{e.subset}|{e.split}|{e.rel_path}|{e.sha256}|{e.bytes}\n".encode("utf-8"))
    plan.manifest_digest = md.hexdigest()

    small_max = int(pol["small_file_max_bytes"])
    small_min = int(pol["small_file_min_count"])
    pack_max_files = int(pol["pack_max_files"])
    pack_max_bytes = int(pol["pack_max_bytes"])
    chunk_size = int(pol["chunk_size_bytes"])

    small_candidates = [e for e in plan.entries if e.bytes <= small_max]
    use_pack = (strategy == "pack") or (strategy == "auto" and len(small_candidates) >= small_min)
    pack_set = {e.rel_path for e in small_candidates} if use_pack else set()

    obj_idx = 0
    if use_pack and small_candidates:
        cur: List[PlannedEntry] = []
        cur_bytes = 0
        for e in small_candidates:
            est = e.bytes + 1024
            if cur and (len(cur) >= pack_max_files or cur_bytes + est > pack_max_bytes):
                obj_idx += 1
                tar_path = (staging_dir / f"pack-{obj_idx}.tar") if staging_dir else None
                if tar_path:
                    staging_dir.mkdir(parents=True, exist_ok=True)
                    tbytes, tsha = _build_pack_tar(cur, tar_path)
                else:
                    tbytes, tsha = cur_bytes, "0" * 64
                for mi, m in enumerate(cur):
                    m.object_index = obj_idx
                    m.member_index = mi
                plan.objects.append(PlannedObject(
                    object_index=obj_idx, kind="PACK", display_name=f"pack-{obj_idx:04d}.tar",
                    total_bytes=tbytes, sha256=tsha, part_size=chunk_size,
                    part_count=max(1, (tbytes + chunk_size - 1) // chunk_size),
                    local_file=tar_path, members=list(cur),
                ))
                cur.clear()
                cur_bytes = 0
            cur.append(e)
            cur_bytes += est
        if cur:
            obj_idx += 1
            tar_path = (staging_dir / f"pack-{obj_idx}.tar") if staging_dir else None
            if tar_path:
                staging_dir.mkdir(parents=True, exist_ok=True)
                tbytes, tsha = _build_pack_tar(cur, tar_path)
            else:
                tbytes, tsha = cur_bytes, "0" * 64
            for mi, m in enumerate(cur):
                m.object_index = obj_idx
                m.member_index = mi
            plan.objects.append(PlannedObject(
                object_index=obj_idx, kind="PACK", display_name=f"pack-{obj_idx:04d}.tar",
                total_bytes=tbytes, sha256=tsha, part_size=chunk_size,
                part_count=max(1, (tbytes + chunk_size - 1) // chunk_size),
                local_file=tar_path, members=list(cur),
            ))

    for e in plan.entries:
        if e.rel_path in pack_set:
            continue
        obj_idx += 1
        e.object_index = obj_idx
        e.member_index = 0
        plan.objects.append(PlannedObject(
            object_index=obj_idx, kind="FILE", display_name=e.rel_path,
            total_bytes=e.bytes, sha256=e.sha256, part_size=chunk_size,
            part_count=max(1, (e.bytes + chunk_size - 1) // chunk_size),
            local_file=e.local_path, members=[e],
        ))
    return plan


def verify_receipt_dir(local_dir: str | Path) -> Dict[str, object]:
    root = Path(local_dir).resolve()
    receipt_path = root / ".hdg" / "receipt.json"
    if not receipt_path.is_file():
        return {"ok": False, "error": "缺少 .hdg/receipt.json 回执文件", "mismatched": [], "missing": []}
    receipt = json.loads(receipt_path.read_text(encoding="utf-8"))
    missing, mismatched = [], []
    verified = 0
    for f in receipt.get("files", []):
        rel = f["path"]
        target = root / rel
        if not target.is_file():
            missing.append(rel)
            continue
        actual_bytes = target.stat().st_size
        actual_sha = sha256_file(target)
        if actual_bytes != f["bytes"] or actual_sha.lower() != f["sha256"].lower():
            mismatched.append({"path": rel, "expected_sha256": f["sha256"], "actual_sha256": actual_sha})
        else:
            verified += 1
    return {
        "ok": not missing and not mismatched,
        "verified": verified,
        "missing": missing,
        "mismatched": mismatched,
        "receipt": receipt,
    }
