package com.samourai.sentinel.ui.settings

import com.samourai.sentinel.ui.webview.ExplorerHealth

internal enum class ExplorerRowTone {
    GREEN,
    THIRD_PARTY,
    QUIET,
    AMBER,
    RED,
}

/** Which line the Block Explorer row shows. The screen maps it to copy. */
internal enum class ExplorerRowText {
    NONE,
    TOR_REQUIRED,
    TOR_STARTING,
    BOUND,
    THIRD_PARTY,
    CHECKING,
    NOT_CHECKED,
    COULD_NOT_CONFIRM,
    UNREACHABLE,
}

internal data class ExplorerRowPresentation(
    val text: ExplorerRowText,
    val tone: ExplorerRowTone,
)

/**
 * Network screen Block Explorer row: the line and its tone, from the
 * explorer health and the shared liveliness phase.
 *
 * No explorer is quiet, Tor required is red, and waiting for Tor is
 * amber. A last good check is green when bound, or the third-party
 * tone for another explorer. With no last-known-good, a probe already
 * running is amber "Checking…" and an idle row is a quiet "Not
 * checked yet". #865: a tapped retry shows amber "Checking…" too,
 * so every "Checking…" state on this row and on the Dojo row is
 * amber. "Could not confirm" is amber, and unreachable is red.
 */
internal object ExplorerStatusRow {
    fun present(
        health: ExplorerHealth,
        phase: NetworkRowLiveliness.Phase,
    ): ExplorerRowPresentation = when (health) {
        ExplorerHealth.NONE ->
            ExplorerRowPresentation(ExplorerRowText.NONE, ExplorerRowTone.QUIET)
        ExplorerHealth.TOR_REQUIRED ->
            ExplorerRowPresentation(ExplorerRowText.TOR_REQUIRED, ExplorerRowTone.RED)
        ExplorerHealth.TOR_STARTING ->
            ExplorerRowPresentation(ExplorerRowText.TOR_STARTING, ExplorerRowTone.AMBER)
        else -> when (phase) {
            NetworkRowLiveliness.Phase.LAST_GOOD ->
                if (health == ExplorerHealth.THIRD_PARTY) {
                    ExplorerRowPresentation(ExplorerRowText.THIRD_PARTY, ExplorerRowTone.THIRD_PARTY)
                } else {
                    ExplorerRowPresentation(ExplorerRowText.BOUND, ExplorerRowTone.GREEN)
                }
            NetworkRowLiveliness.Phase.UNCHECKED ->
                // Same as the Dojo row: a probe already running
                // with no last-known-good is "Checking…", not an
                // idle "Not checked yet".
                if (health == ExplorerHealth.CHECKING) {
                    ExplorerRowPresentation(ExplorerRowText.CHECKING, ExplorerRowTone.AMBER)
                } else {
                    ExplorerRowPresentation(ExplorerRowText.NOT_CHECKED, ExplorerRowTone.QUIET)
                }
            NetworkRowLiveliness.Phase.RETRYING ->
                // #865: a tapped retry shows "Checking…" in amber,
                // like every other check in flight on this row and on
                // the Dojo row.
                ExplorerRowPresentation(ExplorerRowText.CHECKING, ExplorerRowTone.AMBER)
            NetworkRowLiveliness.Phase.GRACE_EXCEEDED ->
                ExplorerRowPresentation(ExplorerRowText.COULD_NOT_CONFIRM, ExplorerRowTone.AMBER)
            NetworkRowLiveliness.Phase.HARD_FAILURE ->
                ExplorerRowPresentation(ExplorerRowText.UNREACHABLE, ExplorerRowTone.RED)
        }
    }
}
