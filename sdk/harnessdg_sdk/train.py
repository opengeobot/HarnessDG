"""Optional training & reproducible snapshot helpers for HarnessDG SDK 3.0.

Zero top-level third-party imports: core SDK remains 100% stdlib-only.
Optional extras (`pip install harnessdg-sdk[train]`) enable PyArrow RecordBatch
and PyTorch IterableDataset integration.
"""
from __future__ import annotations

import json
from pathlib import Path
from typing import Callable, Dict, Iterator, List, Optional

REPRODUCIBILITY_DISCLAIMER = (
    "dataset_lock.json guarantees data-input reproducibility only (pinned revision, "
    "commit_digest, manifest_digest, spec_digest, rule_version, and parse options). "
    "Full model result reproducibility additionally requires pinning training code, "
    "software environment, random seeds, and hardware kernels."
)


def compute_global_shard(
    global_rank: int = 0,
    world_size: int = 1,
    worker_id: int = 0,
    num_workers: int = 1,
) -> tuple[int, int]:
    """Combine DDP rank and DataLoader worker into a single disjoint (shard_id, num_shards)."""
    if world_size < 1 or num_workers < 1:
        raise ValueError("world_size and num_workers must be >= 1")
    if not (0 <= global_rank < world_size):
        raise ValueError(f"global_rank {global_rank} out of range [0, {world_size})")
    if not (0 <= worker_id < num_workers):
        raise ValueError(f"worker_id {worker_id} out of range [0, {num_workers})")
    total_shards = world_size * num_workers
    shard_id = global_rank * num_workers + worker_id
    return shard_id, total_shards


class ShardedDatasetIterable:
    """Disjoint (rank, worker) iterable with epoch/seed/cursor checkpoint resume."""

    def __init__(
        self,
        fetch_batch: Callable[..., dict],
        global_rank: int = 0,
        world_size: int = 1,
        worker_id: Optional[int] = None,
        num_workers: Optional[int] = None,
        batch_size: int = 256,
        seed: int = 0,
        epoch: int = 0,
        cursor: int = 0,
    ):
        self.fetch_batch = fetch_batch
        self.global_rank = global_rank
        self.world_size = world_size
        self.worker_id = worker_id
        self.num_workers = num_workers
        self.batch_size = max(1, batch_size)
        self.seed = seed
        self.epoch = epoch
        self.cursor = max(0, cursor)

    def _resolve_worker(self) -> tuple[int, int]:
        if self.worker_id is not None and self.num_workers is not None:
            return self.worker_id, self.num_workers
        try:
            import torch.utils.data as tud  # type: ignore
            info = tud.get_worker_info()
            if info is not None:
                return int(info.id), int(info.num_workers)
        except Exception:
            pass
        return 0, 1

    def state_dict(self) -> Dict[str, int]:
        return {
            "global_rank": self.global_rank,
            "world_size": self.world_size,
            "seed": self.seed,
            "epoch": self.epoch,
            "cursor": self.cursor,
        }

    def load_state_dict(self, state: Dict[str, int]) -> None:
        self.global_rank = int(state.get("global_rank", self.global_rank))
        self.world_size = int(state.get("world_size", self.world_size))
        self.seed = int(state.get("seed", self.seed))
        self.epoch = int(state.get("epoch", self.epoch))
        self.cursor = int(state.get("cursor", self.cursor))

    def __iter__(self) -> Iterator[dict]:
        wid, nworkers = self._resolve_worker()
        shard_id, num_shards = compute_global_shard(self.global_rank, self.world_size, wid, nworkers)
        cur = self.cursor
        while True:
            page = self.fetch_batch(
                num_shards=num_shards,
                shard_id=shard_id,
                cursor=cur,
                batch_size=self.batch_size,
                seed=self.seed,
                epoch=self.epoch,
            )
            rows = page.get("rows") or []
            for row in rows:
                cur += 1
                self.cursor = cur
                yield row
            if not page.get("has_more") or not rows:
                break
            cur = int(page.get("next_cursor", cur))
            self.cursor = cur


def to_pytorch_dataset(fetch_batch: Callable[..., dict], **kwargs):
    """Return a torch.utils.data.IterableDataset when torch is installed, else ShardedDatasetIterable."""
    base = ShardedDatasetIterable(fetch_batch, **kwargs)
    try:
        import torch.utils.data as tud  # type: ignore

        class _TorchIterable(tud.IterableDataset):  # type: ignore
            def __init__(self, inner: ShardedDatasetIterable):
                self._inner = inner

            def state_dict(self):
                return self._inner.state_dict()

            def load_state_dict(self, state):
                self._inner.load_state_dict(state)

            def __iter__(self):
                return iter(self._inner)

        return _TorchIterable(base)
    except ImportError:
        return base


def to_arrow_batches(iter_rows_fn: Callable[[], Iterator[List[dict]]]):
    """Yield pyarrow.RecordBatch objects (requires `pip install harnessdg-sdk[train]`)."""
    try:
        import pyarrow as pa  # type: ignore
    except ImportError as exc:
        raise ImportError(
            "pyarrow is required for to_arrow_batches(). Install with: pip install 'harnessdg-sdk[train]'"
        ) from exc
    for batch_rows in iter_rows_fn():
        if batch_rows:
            yield pa.RecordBatch.from_pylist(batch_rows)


def write_dataset_lock(path: str | Path, meta: dict) -> dict:
    """Write dataset_lock.json locking immutable snapshot coordinates and digests."""
    lock = {
        "schema_version": "3.0",
        "dataset_id": meta.get("dataset_id"),
        "slug": meta.get("slug", ""),
        "revision_id": meta.get("revision_id"),
        "number": meta.get("number"),
        "commit_digest": meta.get("commit_digest", ""),
        "manifest_digest": meta.get("manifest_digest", ""),
        "spec_digest": meta.get("spec_digest", ""),
        "rule_version": meta.get("rule_version", "v3.0"),
        "parse_options": meta.get("parse_options", {"all_varchar": True, "encoding": "utf-8"}),
        "reproducibility_disclaimer": REPRODUCIBILITY_DISCLAIMER,
    }
    dest = Path(path)
    dest.write_text(json.dumps(lock, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return lock
