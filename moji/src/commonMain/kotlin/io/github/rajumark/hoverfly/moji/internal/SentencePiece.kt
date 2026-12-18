package io.github.rajumark.hoverfly.moji.internal

/**
 * Minimal SentencePiece *unigram* encoder, matching the Moji tokenizer
 * (identity normalization, add_dummy_prefix, whitespace -> "▁", no byte fallback).
 *
 * Viterbi over code points: a piece scores its log-prob; a character with no
 * single-char piece becomes an unknown node scored minScore - 10 (SentencePiece's
 * kUnkPenalty). Consecutive unknowns are merged into one unk id, as SentencePiece does.
 *
 * Pieces live in a trie over code points, flattened into arrays at load. The encoder walks
 * the trie from each start position instead of building a substring and hashing it for every
 * (start, length) pair, which dominated tokenization on mobile. The search order and
 * tie-breaking are unchanged, so the ids are identical. The build uses primitive arrays only
 * (no boxing), so loading stays cheap.
 */
internal class SentencePiece(pieces: String) {
    private val maxLen: Int
    private val unkScore: Float

    // Trie in flat arrays. Node 0 is the root. Children of node k are
    // childCp/childNode[childStart[k] until childStart[k + 1]], sorted by code point.
    private val childStart: IntArray
    private val childCp: IntArray
    private val childNode: IntArray
    private val pieceId: IntArray // -1 when no piece ends at this node
    private val pieceScore: FloatArray

    init {
        // A node per code point at most, and a code point takes at least one char of the text.
        val cap = pieces.length + 1
        val parentOf = IntArray(cap)
        val cpOf = IntArray(cap)
        val pId = IntArray(cap) { -1 }
        val pScore = FloatArray(cap)
        val edges = EdgeTable(cap)
        var nodes = 1
        var minScore = Float.MAX_VALUE
        var depth = 1
        for (line in pieces.lineSequence()) {
            val parts = line.split('\t', limit = 3)
            if (parts.size != 3) continue
            val score = parts[1].toFloat()
            val str = parts[2]
            var node = 0
            var count = 0
            var i = 0
            while (i < str.length) {
                val cp = str.cpAt(i)
                i += cpLen(cp)
                count++
                val key = (node.toLong() shl 21) or cp.toLong()
                var child = edges.get(key)
                if (child < 0) {
                    child = nodes++
                    edges.put(key, child)
                    parentOf[child] = node
                    cpOf[child] = cp
                }
                node = child
            }
            // A later duplicate piece overwrites the earlier one, as a map assignment would.
            pId[node] = parts[0].toInt()
            pScore[node] = score
            depth = maxOf(depth, count)
            minScore = minOf(minScore, score)
        }
        maxLen = depth
        unkScore = minScore - 10f

        // Flatten: count children per node, prefix-sum to starts, then fill.
        val count = IntArray(nodes + 1)
        for (k in 1 until nodes) count[parentOf[k] + 1]++
        for (k in 0 until nodes) count[k + 1] += count[k]
        childStart = count.copyOf()
        val fill = count.copyOf()
        childCp = IntArray(maxOf(0, nodes - 1))
        childNode = IntArray(maxOf(0, nodes - 1))
        for (k in 1 until nodes) {
            val p = parentOf[k]
            val at = fill[p]++
            childCp[at] = cpOf[k]
            childNode[at] = k
        }
        // Sort each node's children by code point (insertion sort; fan-out is small).
        for (p in 0 until nodes) {
            for (a in childStart[p] + 1 until childStart[p + 1]) {
                val cp = childCp[a]
                val nd = childNode[a]
                var b = a - 1
                while (b >= childStart[p] && childCp[b] > cp) {
                    childCp[b + 1] = childCp[b]
                    childNode[b + 1] = childNode[b]
                    b--
                }
                childCp[b + 1] = cp
                childNode[b + 1] = nd
            }
        }
        pieceId = pId.copyOf(nodes)
        pieceScore = pScore.copyOf(nodes)
    }

    /** The child of [node] reached by code point [cp], or -1. */
    private fun child(node: Int, cp: Int): Int {
        var lo = childStart[node]
        var hi = childStart[node + 1] - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = childCp[mid]
            if (c < cp) lo = mid + 1 else if (c > cp) hi = mid - 1 else return childNode[mid]
        }
        return -1
    }

    /** [text] must already be normalized (see [Featurizer.normalize]). */
    fun encode(text: String): IntArray {
        if (text.isEmpty()) return IntArray(0)
        val s = "▁" + text.replace(' ', '▁')
        val cps = Featurizer.codePoints(s)
        val n = cps.size
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val backLen = IntArray(n + 1)
        val backId = IntArray(n + 1)
        best[0] = 0f
        for (i in 0 until n) {
            if (best[i] == Float.NEGATIVE_INFINITY) continue
            var hasSingle = false
            val maxL = minOf(maxLen, n - i)
            var node = 0
            for (l in 1..maxL) {
                node = child(node, cps[i + l - 1])
                if (node < 0) break
                val id = pieceId[node]
                if (id < 0) continue
                if (l == 1) hasSingle = true
                val sc = best[i] + pieceScore[node]
                if (sc > best[i + l]) { best[i + l] = sc; backLen[i + l] = l; backId[i + l] = id }
            }
            if (!hasSingle) {
                val sc = best[i] + unkScore
                if (sc > best[i + 1]) { best[i + 1] = sc; backLen[i + 1] = 1; backId[i + 1] = UNK }
            }
        }
        // Backtrack from the end (ids come out reversed), then emit in order, merging consecutive UNK.
        val rev = IntArray(n)
        var k = 0
        var pos = n
        while (pos > 0) { rev[k++] = backId[pos]; pos -= backLen[pos] }
        val merged = IntArray(k)
        var m = 0
        for (j in k - 1 downTo 0) {
            val id = rev[j]
            if (!(id == UNK && m > 0 && merged[m - 1] == UNK)) merged[m++] = id
        }
        return merged.copyOf(m)
    }

    /** Open-addressing map from (parent node, code point) to child node, for the trie build only. */
    private class EdgeTable(expected: Int) {
        private val mask: Int
        private val keys: LongArray
        private val vals: IntArray

        init {
            var c = 16
            while (c < expected) c = c shl 1
            mask = c - 1
            keys = LongArray(c) { -1L }
            vals = IntArray(c)
        }

        private fun slot(key: Long): Int = ((key * -7046029254386353131L) ushr 33).toInt() and mask

        fun get(key: Long): Int {
            var h = slot(key)
            while (true) {
                val k = keys[h]
                if (k == key) return vals[h]
                if (k == -1L) return -1
                h = (h + 1) and mask
            }
        }

        fun put(key: Long, value: Int) {
            var h = slot(key)
            while (keys[h] != -1L && keys[h] != key) h = (h + 1) and mask
            keys[h] = key
            vals[h] = value
        }
    }

    companion object { const val UNK = 1 }
}
