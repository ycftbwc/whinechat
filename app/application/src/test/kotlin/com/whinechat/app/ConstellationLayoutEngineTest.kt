package com.whinechat.app

import com.whinechat.model.MatchExplanation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot

class ConstellationLayoutEngineTest {
    @Test
    fun barnesHutApproximatesNaiveRepulsion() {
        val xs = floatArrayOf(-120f, -80f, 10f, 140f, 200f, -15f)
        val ys = floatArrayOf(-50f, 90f, -110f, 60f, -30f, 150f)
        val root = ConstellationLayoutEngine.QuadNode(0f, 0f, 300f)
        for (i in xs.indices) root.insert(i, xs[i], ys[i])

        for (i in xs.indices) {
            val out = FloatArray(2)
            root.accumulateRepulsion(i, xs[i], ys[i], theta = 0.5f, strength = 10_000f, out = out)
            val (nfx, nfy) = ConstellationLayoutEngine.naiveRepulsion(xs, ys, i, 10_000f)
            val err = hypot(out[0] - nfx, out[1] - nfy)
            val mag = hypot(nfx, nfy).coerceAtLeast(1e-3f)
            assertTrue("Relative error $err / $mag too high for node $i", err / mag < 0.25f)
        }
    }

    @Test
    fun layoutKeepsMeAtOriginAndProducesFinitePositions() {
        val model = ConstellationGraphModel(
            nodes = listOf(
                GraphNode("me", "Me", GraphNodeKind.ME, radius = 26f),
                GraphNode("t1", "Coffee", GraphNodeKind.TAG, radius = 14f),
                GraphNode("p1", "Maya", GraphNodeKind.PEER, radius = 18f),
            ),
            edges = listOf(
                GraphEdge("me", "t1", sharedHighlight = true),
                GraphEdge("p1", "t1", sharedHighlight = true),
            ),
        )
        val out = ConstellationLayoutEngine.layout(model, reducedMotion = false)
        val me = out.nodes.first { it.kind == GraphNodeKind.ME }
        assertEquals(0f, me.x, 0.001f)
        assertEquals(0f, me.y, 0.001f)
        assertTrue(out.nodes.all { it.x.isFinite() && it.y.isFinite() })
        assertTrue(abs(out.nodes.last().x) + abs(out.nodes.last().y) > 1f)
    }

    @Test
    fun matchExplanationFormatsSharedInterests() {
        val m = MatchExplanation(listOf("Coffee", "Cycling", "Jazz", "Vinyl"))
        assertEquals("You both like Coffee, Cycling, Jazz +1 more", m.summary())
    }
}
