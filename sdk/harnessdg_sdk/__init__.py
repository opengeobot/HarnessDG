"""HarnessDG V2.1 Python SDK (AI for Science)."""
from .client import Client, ApiException, EXIT_OK, EXIT_PREFLIGHT, EXIT_AUTH, EXIT_CONFLICT, EXIT_INTERRUPTED, EXIT_INGEST
from .transfer import build_plan, normalize_relpath, verify_receipt_dir, TransferPlan

__all__ = [
    "Client",
    "ApiException",
    "TransferPlan",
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
__version__ = "2.1.0"
