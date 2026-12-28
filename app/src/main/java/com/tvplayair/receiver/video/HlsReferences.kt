package com.tvplayair.receiver.video

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil

// A name such as 2026-12-02T15:35:47.ts has a colon, but no scheme can start with a digit (RFC 3986, section 3.1).
private const val FALSE_SCHEME = """(?![A-Za-z][A-Za-z0-9+.\-]*:)[^\s#/?:"]*:"""
private val falseSchemeAtStart = Regex("^$FALSE_SCHEME")
private val falseSchemeInPlaylist = Regex("""(^[ \t]*|URI=")(?=$FALSE_SCHEME)""", RegexOption.MULTILINE)

/** Marks the names of a playlist that only look like absolute addresses as relative to it. */
internal fun withRelativeNames(playlist: String): String = falseSchemeInPlaylist.replace(playlist, "$1./")

/** The absolute address of [reference], which a playlist at [playlistUrl] names. */
@OptIn(UnstableApi::class)
internal fun resolveHlsReference(playlistUrl: String, reference: String): String {
    val name = reference.trim()
    return UriUtil.resolve(playlistUrl, if (falseSchemeAtStart.containsMatchIn(name)) "./$name" else name)
}
