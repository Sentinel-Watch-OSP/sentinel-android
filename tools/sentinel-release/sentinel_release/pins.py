"""Values the release checks pin. Override on the command line for tests."""

from .documents.common import REPO

PACKAGE = "com.samourai.sentinel"
# The production APK signing certificate (spec section 4.2).
APK_CERT_SHA256 = "79655c78081589e256d098f737d32b54788bff1ad1d8f66b131a6a5316d21894"
CHANNEL = "stable"

__all__ = ["REPO", "PACKAGE", "APK_CERT_SHA256", "CHANNEL"]
