package nl.digitalpals.link.domain

/**
 * How the Fold is held, as far as a call cares: which automatic speaker rule applies (Speaker
 * when unfolded, Speaker when half-folded) and how the call screens lay out.
 */
enum class Posture {
    /** Shut, on the cover screen; also a phone that doesn't fold. */
    FOLDED,

    /** Open flat, or half-open like a book (the hinge upright). */
    FLAT,

    /** Half-open with the hinge across the screen: standing on a table, the top half up. */
    TABLETOP,
}

/**
 * Pure rules for [Posture]. The call screens read androidx.window's folding feature (only a
 * visible activity can); the call layer also has the display's size, which works without one.
 */
object PostureRules {
    /**
     * What a window's folding feature says: half-opened with a horizontal hinge is the tabletop;
     * flat, or half-opened like a book, counts as open. [halfOpened] is `FoldingFeature.State
     * .HALF_OPENED`, [horizontalHinge] `FoldingFeature.Orientation.HORIZONTAL`.
     */
    fun fromFeature(halfOpened: Boolean, horizontalHinge: Boolean): Posture =
        if (halfOpened && horizontalHinge) Posture.TABLETOP else Posture.FLAT

    /** What the display's size says (`DisplayFoldMonitor`): it can't tell half-open from flat. */
    fun fromDisplay(unfolded: Boolean): Posture = if (unfolded) Posture.FLAT else Posture.FOLDED

    /**
     * The posture a call goes by: what a call screen sees while it shows one ([reported]), else
     * the display's size. A screen reports nothing when its window has no fold in it (the cover
     * screen, a phone that doesn't fold, a window beside the hinge) or when it isn't visible.
     * [heldTabletop]: the last report was the tabletop and the display hasn't changed since
     * ([holdsTabletop]); the display can't tell half-folded from flat, so the tabletop holds.
     */
    fun effective(reported: Posture?, displayUnfolded: Boolean, heldTabletop: Boolean = false): Posture =
        reported ?: if (heldTabletop && displayUnfolded) Posture.TABLETOP else fromDisplay(displayUnfolded)

    /**
     * A call screen stops reporting while its last report was [lastReported]: the tabletop holds
     * while the display still says unfolded, until the display changes or a screen reports again.
     */
    fun holdsTabletop(lastReported: Posture?, displayUnfolded: Boolean): Boolean =
        lastReported == Posture.TABLETOP && displayUnfolded
}
