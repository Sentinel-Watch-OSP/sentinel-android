"""The accepted signed-message layouts, kept in one place on purpose.

A release signature covers the exact bytes of the released text (MESSAGE.txt
or UPDATE-NOTICE.txt), wrapped by the signing wallet. These are the only
wrappings accepted. Each is: an optional fixed first line, the text, a blank
line, then one "BIP47: <payment code>" line. LF only, and no trailing newline.

    mobile:  <text>\n\nBIP47: <code>
    desktop: Ashigaru BIP47 signed message:\n<text>\n\nBIP47: <code>

The list reflects what Ashigaru Mobile and Ashigaru Desktop produce today.
The two layouts are frozen per ADR 0002 (#823). Any change (adding, removing
or renaming a layout) belongs here and in the shared test vectors, and
nowhere else.
"""

# (name, prefix) pairs. The order matters only for matching: the empty
# prefix must come last so a known prefix is always recognized first.
LAYOUTS = (
    ("desktop", "Ashigaru BIP47 signed message:\n"),
    ("mobile", ""),
)

BIP47_SEPARATOR = "\n\n"
BIP47_LINE_PREFIX = "BIP47: "


def wrap(layout, text, code):
    """The exact bytes a wallet signs for text under the named layout."""
    for name, prefix in LAYOUTS:
        if name == layout:
            return prefix + text + BIP47_SEPARATOR + BIP47_LINE_PREFIX + code
    raise ValueError("unknown layout %r" % layout)


def split_prefix(body):
    """Return (layout name, inner text) for the part before the BIP47 line."""
    for name, prefix in LAYOUTS:
        if body.startswith(prefix):
            return name, body[len(prefix):]
    raise AssertionError("unreachable: the mobile layout has an empty prefix")
