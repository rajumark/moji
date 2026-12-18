package io.github.rajumark.hoverfly.moji.internal

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * The Moji network in plain Kotlin (same math as MojiExport in moji/model.py):
 *
 *   lexical:  mean of n-gram embeddings -> LayerNorm
 *   semantic: token + position embeddings -> LayerNorm -> 1 transformer layer (4 heads)
 *             -> attention pooling
 *   head:     [lexical, semantic] -> Linear -> GELU -> Linear -> softmax over the emoji vocabulary
 *
 * Only real (non-padding) token positions are computed: padded keys get a -1e4 score in the
 * exported graph, whose softmax weight underflows to exactly 0, so the result is the same.
 * Stateless after loading, so one instance can serve several threads.
 */
internal class Network(bin: ByteArray) {

    /** Row-wise symmetric int8 matrix: w[r][c] = scale[r] * q[r * cols + c]. */
    class Q8(val rows: Int, val cols: Int, val scale: FloatArray, val q: ByteArray) {
        /** Dequantized row-major copy, for the dense layers (float math is faster than int8 on ART). */
        fun dense(): Dense {
            val out = FloatArray(rows * cols)
            var k = 0
            for (r in 0 until rows) {
                val s = scale[r]
                for (c in 0 until cols) { out[k] = s * q[k]; k++ }
            }
            return Dense(rows, cols, out)
        }
    }

    class Dense(val rows: Int, val cols: Int, val w: FloatArray)

    private val lex: Q8
    private val tok: Q8
    private val pos: Q8
    private val lnLex: Pair<FloatArray, FloatArray>
    private val ln0: Pair<FloatArray, FloatArray>
    private val ln1: Pair<FloatArray, FloatArray>
    private val ln2: Pair<FloatArray, FloatArray>
    private val inProj: Dense
    private val inProjB: FloatArray
    private val outProj: Dense
    private val outProjB: FloatArray
    private val ff1: Dense
    private val ff1B: FloatArray
    private val ff2: Dense
    private val ff2B: FloatArray
    private val pool: Dense
    private val poolB: FloatArray
    private val head1: Dense
    private val head1B: FloatArray
    private val head2: Dense
    private val head2B: FloatArray

    val nEmoji: Int get() = head2.rows
    private val dSem: Int
    private val dHead: Int

    init {
        val t = read(bin)
        fun q(n: String) = t[n] as? Q8 ?: error("moji.bin: missing matrix $n")
        fun f(n: String) = t[n] as? FloatArray ?: error("moji.bin: missing vector $n")
        fun ln(n: String) = f("$n.weight") to f("$n.bias")
        lex = q("lex.weight"); tok = q("tok.weight"); pos = q("pos.weight")
        lnLex = ln("ln_lex"); ln0 = ln("ln0"); ln1 = ln("ln1"); ln2 = ln("ln2")
        inProj = q("attn.in_proj_weight").dense(); inProjB = f("attn.in_proj_bias")
        outProj = q("attn.out_proj.weight").dense(); outProjB = f("attn.out_proj.bias")
        ff1 = q("ff.0.weight").dense(); ff1B = f("ff.0.bias")
        ff2 = q("ff.2.weight").dense(); ff2B = f("ff.2.bias")
        pool = q("pool.weight").dense(); poolB = f("pool.bias")
        head1 = q("head.0.weight").dense(); head1B = f("head.0.bias")
        head2 = q("head.3.weight").dense(); head2B = f("head.3.bias")
        dSem = tok.cols
        dHead = dSem / HEADS
    }

    /** Softmax probabilities over the emoji vocabulary. */
    fun probs(tokIds: IntArray, gramIds: IntArray): FloatArray {
        // ---- lexical stream: masked mean of n-gram embeddings
        val dLex = lex.cols
        val lexV = FloatArray(dLex)
        var nGram = 0
        for (g in gramIds) if (g > 0) { addRow(lex, g, lexV); nGram++ }
        if (nGram > 0) for (c in 0 until dLex) lexV[c] /= nGram.toFloat()
        layerNorm(lexV, 0, dLex, lnLex)

        // ---- semantic stream. An empty input still attends to position 0 (token 0 = padding).
        val n = maxOf(1, tokIds.size)
        val d = dSem
        val x = FloatArray(n * d)
        for (i in 0 until n) {
            if (i < tokIds.size) addRow(tok, tokIds[i], x, i * d)
            addRow(pos, i, x, i * d)
            layerNorm(x, i * d, d, ln0)
        }

        // multi-head self-attention
        val qkv = FloatArray(n * 3 * d)
        for (i in 0 until n) linear(inProj, inProjB, x, i * d, qkv, i * 3 * d)
        val att = FloatArray(n * d)
        val s = FloatArray(n)
        val inv = 1f / sqrt(dHead.toFloat())
        for (h in 0 until HEADS) {
            val ho = h * dHead
            for (i in 0 until n) {
                val qo = i * 3 * d + ho
                for (j in 0 until n) {
                    val ko = j * 3 * d + d + ho
                    s[j] = dot(qkv, qo, qkv, ko, dHead) * inv
                }
                softmax(s, n)
                val ao = i * d + ho
                for (j in 0 until n) {
                    val w = s[j]
                    val vo = j * 3 * d + 2 * d + ho
                    for (c in 0 until dHead) att[ao + c] += w * qkv[vo + c]
                }
            }
        }
        val tmp = FloatArray(maxOf(d, ff1.rows))
        for (i in 0 until n) {
            linear(outProj, outProjB, att, i * d, tmp, 0)
            for (c in 0 until d) x[i * d + c] += tmp[c]
            layerNorm(x, i * d, d, ln1)
        }
        // feed-forward
        val hid = FloatArray(ff1.rows)
        for (i in 0 until n) {
            linear(ff1, ff1B, x, i * d, hid, 0)
            for (c in hid.indices) hid[c] = gelu(hid[c])
            linear(ff2, ff2B, hid, 0, tmp, 0)
            for (c in 0 until d) x[i * d + c] += tmp[c]
            layerNorm(x, i * d, d, ln2)
        }
        // attention pooling
        val w = FloatArray(n)
        val pw = FloatArray(1)
        for (i in 0 until n) { linear(pool, poolB, x, i * d, pw, 0); w[i] = pw[0] }
        softmax(w, n)

        // ---- head on [lexical, semantic]
        val z = FloatArray(dLex + d)
        lexV.copyInto(z)
        for (i in 0 until n) for (c in 0 until d) z[dLex + c] += w[i] * x[i * d + c]
        val h1 = FloatArray(head1.rows)
        linear(head1, head1B, z, 0, h1, 0)
        for (c in h1.indices) h1[c] = gelu(h1[c])
        val out = FloatArray(head2.rows)
        linear(head2, head2B, h1, 0, out, 0)
        softmax(out, out.size)
        return out
    }

    companion object {
        private const val HEADS = 4
        private const val EPS = 1e-5f

        /** out[oo + r] = b[r] + sum_c W[r][c] * x[xo + c] */
        private fun linear(m: Dense, b: FloatArray, x: FloatArray, xo: Int, out: FloatArray, oo: Int) {
            val cols = m.cols
            val w = m.w
            for (r in 0 until m.rows) {
                out[oo + r] = b[r] + dot(w, r * cols, x, xo, cols)
            }
        }

        /**
         * sum_c a[ao + c] * b[bo + c] over n terms. Four independent accumulators break the serial
         * add chain (the JIT/ART will not reassociate float sums on its own), so this is ~2-3x faster.
         * The summation order differs from a plain loop by float rounding only (~1e-7 relative).
         */
        private fun dot(a: FloatArray, ao: Int, b: FloatArray, bo: Int, n: Int): Float {
            var s0 = 0f
            var s1 = 0f
            var s2 = 0f
            var s3 = 0f
            var s4 = 0f
            var s5 = 0f
            var s6 = 0f
            var s7 = 0f
            var c = 0
            val n8 = n and 7.inv()
            while (c < n8) {
                s0 += a[ao + c] * b[bo + c]
                s1 += a[ao + c + 1] * b[bo + c + 1]
                s2 += a[ao + c + 2] * b[bo + c + 2]
                s3 += a[ao + c + 3] * b[bo + c + 3]
                s4 += a[ao + c + 4] * b[bo + c + 4]
                s5 += a[ao + c + 5] * b[bo + c + 5]
                s6 += a[ao + c + 6] * b[bo + c + 6]
                s7 += a[ao + c + 7] * b[bo + c + 7]
                c += 8
            }
            while (c < n) { s0 += a[ao + c] * b[bo + c]; c++ }
            return ((s0 + s1) + (s2 + s3)) + ((s4 + s5) + (s6 + s7))
        }

        /** out[oo..] += row r of the matrix (an embedding lookup). */
        private fun addRow(m: Q8, r: Int, out: FloatArray, oo: Int = 0) {
            val sc = m.scale[r]
            val base = r * m.cols
            for (c in 0 until m.cols) out[oo + c] += sc * m.q[base + c]
        }

        private fun layerNorm(v: FloatArray, o: Int, n: Int, p: Pair<FloatArray, FloatArray>) {
            var mean = 0f
            for (c in 0 until n) mean += v[o + c]
            mean /= n
            var varc = 0f
            for (c in 0 until n) { val t = v[o + c] - mean; varc += t * t }
            val inv = 1f / sqrt(varc / n + EPS)
            val (g, b) = p
            for (c in 0 until n) v[o + c] = (v[o + c] - mean) * inv * g[c] + b[c]
        }

        private fun softmax(v: FloatArray, n: Int) {
            var mx = Float.NEGATIVE_INFINITY
            for (i in 0 until n) if (v[i] > mx) mx = v[i]
            var sum = 0f
            for (i in 0 until n) { v[i] = exp(v[i] - mx); sum += v[i] }
            for (i in 0 until n) v[i] /= sum
        }

        /** Exact GELU, 0.5 x (1 + erf(x / sqrt 2)), as torch.nn.GELU(). */
        private fun geluExact(x: Double): Double = 0.5 * x * (1.0 + erf(x / 1.4142135623730951))

        private const val GELU_LO = -8f
        private const val GELU_HI = 8f
        private const val GELU_PER_UNIT = 256f // table step 1/256: linear-interpolation error ~1e-6

        /** GELU at x = GELU_LO + i / GELU_PER_UNIT, precomputed once from [geluExact]. */
        private val GELU_TABLE: FloatArray = FloatArray(((GELU_HI - GELU_LO) * GELU_PER_UNIT).toInt() + 2) {
            geluExact(GELU_LO + it / GELU_PER_UNIT.toDouble()).toFloat()
        }

        /**
         * GELU via table lookup + linear interpolation. Outside [GELU_LO, GELU_HI] it is the exact
         * limit (0 below, x above), where erf has saturated. The table replaces a per-element exp/erf
         * (the largest per-call cost after the matrix products), with error ~1e-6 instead of ~1e-7.
         */
        private fun gelu(x: Float): Float {
            if (x >= GELU_HI) return x
            if (x <= GELU_LO) return 0f
            val p = (x - GELU_LO) * GELU_PER_UNIT
            val i = p.toInt()
            val f = p - i
            return GELU_TABLE[i] + f * (GELU_TABLE[i + 1] - GELU_TABLE[i])
        }

        /** erf via the Numerical Recipes erfc Chebyshev fit, fractional error < 1.2e-7. */
        private fun erf(z: Double): Double {
            val a = kotlin.math.abs(z)
            val t = 1.0 / (1.0 + 0.5 * a)
            val r = t * exp(-a * a - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 +
                t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 +
                t * (-0.82215223 + t * 0.17087277)))))))))
            return if (z >= 0) 1.0 - r else r - 1.0
        }

        /** Parses moji.bin (format documented in moji/scripts/export_kotlin.py). */
        private fun read(bytes: ByteArray): Map<String, Any> {
            val buf = LittleEndianReader(bytes)
            require(buf.bytes(4).decodeToString() == "MOJI") { "not a moji.bin file" }
            val version = buf.int()
            require(version == 1) { "unsupported moji.bin version $version" }
            val out = HashMap<String, Any>()
            repeat(buf.int()) {
                val name = buf.bytes(buf.short() and 0xFFFF).decodeToString()
                val dtype = buf.byte().toInt()
                val dims = IntArray(buf.byte().toInt()) { buf.int() }
                val size = dims.fold(1) { a, b -> a * b }
                out[name] = when (dtype) {
                    0 -> buf.floats(size)
                    1 -> {
                        val scale = buf.floats(dims[0])
                        Q8(dims[0], dims[1], scale, buf.bytes(size))
                    }
                    else -> error("moji.bin: unknown dtype $dtype for $name")
                }
            }
            return out
        }
    }

    /** Sequential little-endian reads over a byte array (java.nio.ByteBuffer is JVM-only). */
    private class LittleEndianReader(private val b: ByteArray) {
        private var pos = 0

        fun byte(): Byte = b[pos++]

        fun short(): Int = (b[pos++].toInt() and 0xFF) or ((b[pos++].toInt() and 0xFF) shl 8)

        fun int(): Int = (b[pos++].toInt() and 0xFF) or ((b[pos++].toInt() and 0xFF) shl 8) or
            ((b[pos++].toInt() and 0xFF) shl 16) or ((b[pos++].toInt() and 0xFF) shl 24)

        fun floats(n: Int): FloatArray = FloatArray(n) { Float.fromBits(int()) }

        fun bytes(n: Int): ByteArray = b.copyOfRange(pos, pos + n).also { pos += n }
    }
}
