package nl.digitalpals.link.ui

import androidx.compose.runtime.Immutable
import nl.digitalpals.link.domain.FavouriteTile

/** The favourites on top of Calls (contract 4.8): shared by both phones, kept on Link. */
@Immutable
data class FavouritesUiState(
    val favourites: List<FavouriteTile> = emptyList(),
    /** A favourites list is known (from the server or the cache): the hint shows when it's empty. */
    val loaded: Boolean = true,
    /** Edit and Add need the Link server. */
    val canEdit: Boolean = true,
    /** Unfolded: the tiles wrap into a grid. */
    val twoPane: Boolean = false,
)

/**
 * The assistant's call on top of Calls (contract 4.16): who, for how long, the caller's latest
 * line when one is known, Listen (the live view) and Pick up.
 */
@Immutable
data class AssistantLiveUi(
    val who: String,
    /** When this phone first saw the call: the time counts from here. */
    val sinceMs: Long,
    /** The caller's latest line, when a flow has it; null leaves it out. */
    val lastLine: String? = null,
    /** The call carries the suspected spam label (contract 4.19). */
    val suspectedSpam: Boolean = false,
)

const val ASSISTANT_ANSWERING = "Assistant is answering"
const val PICK_UP = "Pick up"
