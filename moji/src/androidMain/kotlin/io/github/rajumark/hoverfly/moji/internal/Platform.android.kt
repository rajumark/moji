package io.github.rajumark.hoverfly.moji.internal

import java.text.Normalizer
import kotlin.io.encoding.Base64

internal actual fun nfkc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC)

// The model is embedded as base64 Kotlin constants (EmbeddedModel, generated at build time).
// Each chunk is a multiple of 4 characters, so chunks decode independently.
internal actual fun readModelFile(name: String): ByteArray {
    val chunks = EmbeddedModel.files[name] ?: error("Moji model file $name is not embedded")
    val parts = chunks.map { Base64.decode(it) }
    val out = ByteArray(parts.sumOf { it.size })
    var at = 0
    for (p in parts) { p.copyInto(out, at); at += p.size }
    return out
}
