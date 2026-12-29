"""HarnessDG V3.0 Python SDK (AI for Science, Multi-Branch, Sharing, MCP & Train)."""
from .client import Client, ApiException, EXIT_OK, EXIT_PREFLIGHT, EXIT_AUTH, EXIT_CONFLICT, EXIT_INTERRUPTED, EXIT_INGEST
from .transfer import build_plan, normalize_relpath, verify_receipt_dir, TransferPlan
from .train import ShardedDatasetIterable, compute_global_shard, write_dataset_lock, REPRODUCIBILITY_DISCLAIMER

__all__ = [
    "Client",
    "ApiException",
    "TransferPlan",
    "ShardedDatasetIterable",
    "compute_global_shard",
    "write_dataset_lock",
    "REPRODUCIBILITY_DISCLAIMER",
    "build_plan",
    "normalize_relpath",
    "verify_receipt_dir",
    "EXIT_OK",
    "EXIT_PREFLIGHT",
    "EXIT_AUTH",
    "EXIT_CONFLICT",
    "EXIT_INTERRUPTED",
    "EXIT_INGEST",
]
__version__ = "3.0.0"
