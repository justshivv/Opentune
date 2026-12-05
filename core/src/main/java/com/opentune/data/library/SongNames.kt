package com.opentune.data.library

import java.text.Normalizer

/**
 * A song's name as a play's key and an import both read it: case and the
 * bracketed asides either service hangs on a title ("[2024 Remaster]", "(Radio
 * Edit)") taken off, spaces folded, so the same song found on another video
 * still reads as the same song. Brackets inside brackets — "((Cinematic
 * Version))", "(Album Version (Edited))" — are taken off a layer at a time
 * until none is left, and a bracket with no pair takes itself off too.
 */
internal fun songTitle(title: String): String {
    val plain = title.lowercase()
    var name = plain
    while (true) {
        val stripped = name.replace(bracketed, " ")
        if (stripped == name) break
        name = stripped
    }
    val bare = name.replace(bracketStrays, " ").replace(spaces, " ").trim()
    // A title that is nothing but a bracketed aside — "[Explicit]", "(Intro)" —
    // keeps its own words rather than becoming no name at all, which every such
    // title would then share with every other.
    return bare.ifEmpty { plain.replace(spaces, " ").trim() }
}

/**
 * An act's name word by word: no case, punctuation or bracketed aside, so
 * "P!nk" and "Pink" come down to words to compare, and "will.i.am" to
 * "will i am". An ampersand or a plus is read as the "and" it stands for, so a
 * duet reads as one, and an article is dropped, since it never names an act.
 */
internal fun actWords(artist: String): List<String> =
    artist.lowercase().replace(bracketed, "-")
        .replace(singersJoined, " and ")
        .split(wordBreaks)
        .filter { it.isNotEmpty() && it !in articles }

/**
 * A name without the marks its letters wear, so the same name spelled with and
 * without them — "Beyoncé" and "Beyonce", "Björk" and "Bjork" — reads as one.
 * Only the marks go: a letter of its own still makes another name, which is
 * what keeps "REMONES" off "Ramones". A play's key reads its song the same way.
 */
internal fun unaccented(name: String): String =
    Normalizer.normalize(name, Normalizer.Form.NFD)
        .filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() }

/** A bracketed aside a title or a name carries: "(Radio Edit)", "[2004 Remaster]", "{Explicit}". */
private val bracketed = Regex("\\([^)]*\\)|\\[[^\\]]*\\]|\\{[^}]*\\}")
private val bracketStrays = Regex("[()\\[\\]{}]")
private val spaces = Regex("\\s+")
private val wordBreaks = Regex("[^\\p{L}\\p{N}]+")
private val singersJoined = Regex("[&+]")

/** Articles: they never name one act rather than another. */
private val articles = setOf("the", "a", "an")
