package com.anaalarm.model

/**
 * The wake-up buddy species. Values are persisted in DataStore as plain strings; unknown
 * stored values always fall back to the default so a future version or a damaged
 * preference can never crash rendering.
 */
object Avatars {
    const val CHEETAH = "cheetah"
    const val DINO = "dino"
    const val ZEBRA = "zebra"

    /** Display order everywhere (settings picker, previews). */
    val ALL = listOf(CHEETAH, DINO, ZEBRA)

    const val DEFAULT = CHEETAH

    /** Safe parse: anything unrecognized becomes the default species. */
    fun from(value: String?): String =
        if (value != null && value in ALL) value else DEFAULT
}
