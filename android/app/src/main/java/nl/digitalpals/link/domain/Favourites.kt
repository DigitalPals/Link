package nl.digitalpals.link.domain

/** One change a phone makes to the shared favourites: re-applied as such after a 409. */
sealed interface FavouriteChange {
    /** Star [number] (any writing; it is normalized), at the end of the list. */
    data class Add(val number: String) : FavouriteChange

    data class Remove(val number: String) : FavouriteChange

    /** Move [number] to position [to] (0-based, clamped to the list). */
    data class Move(val number: String, val to: Int) : FavouriteChange
}

sealed interface FavouritesCheck {
    /** The list as the server will store it: every number normalized (E.164, or 1233). */
    data class Ok(val numbers: List<String>) : FavouritesCheck

    /**
     * What the server would answer with 422: [code] is a number refusal
     * (`number_premium_blocked`, …) or `invalid_field`, [index] the entry at fault
     * (null for the list as a whole: too many entries).
     */
    data class Refused(val code: String, val index: Int?) : FavouritesCheck
}

/**
 * The favourites rules (contract 4.8): a port of the call service's check of a
 * `PUT /v1/favourites` list, tested against
 * server/callsvc/contract/testdata/favourites_rules.json. At most [MAX]
 * entries; each number normalized by [NumberRules.normalizeOutbound] (a number
 * Link can't call is refused with the same code as a call); no number twice.
 */
object FavouritesRules {
    const val MAX = 24

    fun check(numbers: List<String>): FavouritesCheck {
        if (numbers.size > MAX) return FavouritesCheck.Refused("invalid_field", null)
        val out = ArrayList<String>(numbers.size)
        val seen = HashSet<String>()
        numbers.forEachIndexed { i, raw ->
            when (val c = NumberRules.normalizeOutbound(raw)) {
                is NumberCheck.Refused -> return FavouritesCheck.Refused(c.reason.code, i)
                is NumberCheck.Allowed -> {
                    if (!seen.add(c.e164)) return FavouritesCheck.Refused("invalid_field", i)
                    out += c.e164
                }
            }
        }
        return FavouritesCheck.Ok(out)
    }

    /** The normalized form of [number] when Link may star it, else null. */
    fun normalize(number: String): String? = (NumberRules.normalizeOutbound(number) as? NumberCheck.Allowed)?.e164

    /** Whether [number] is in [favourites] (any writing of it). */
    fun contains(favourites: List<String>, number: String): Boolean {
        val n = normalize(number) ?: return false
        return favourites.any { normalize(it) == n }
    }

    /**
     * [current] with [change] applied, or null when there is nothing to send: the
     * number is already there (add), isn't there (remove, move), or stays where it is.
     * The result is checked with [check] before the PUT.
     */
    fun apply(current: List<String>, change: FavouriteChange): List<String>? = when (change) {
        is FavouriteChange.Add -> {
            val n = normalize(change.number) ?: change.number
            if (contains(current, n)) null else current + n
        }
        is FavouriteChange.Remove -> {
            val n = normalize(change.number)
            val i = current.indexOfFirst { normalize(it) == n }
            if (n == null || i < 0) null else current.toMutableList().apply { removeAt(i) }
        }
        is FavouriteChange.Move -> {
            val n = normalize(change.number)
            val i = current.indexOfFirst { normalize(it) == n }
            if (n == null || i < 0) {
                null
            } else {
                val list = current.toMutableList()
                val item = list.removeAt(i)
                val to = change.to.coerceIn(0, list.size)
                list.add(to, item)
                if (list == current) null else list
            }
        }
    }
}
