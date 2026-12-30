"""The two signed documents, as thin modules over shared field parsing.

MESSAGE.txt (message.py) and UPDATE-NOTICE.txt (notice.py) only define
their fields. Signing and verification live in signedmsg.py, and which
documents a release needs lives in verify.py, so moving the notice's
fields into MESSAGE.txt (or dropping the notice) stays a local change.
"""
