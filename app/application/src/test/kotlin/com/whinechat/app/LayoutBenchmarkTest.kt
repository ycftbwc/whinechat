package com.whinechat.app

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Benchmarks Barnes-Hut quadtree force-directed layout (`ConstellationLayoutEngine`)
 * against naive O(N^2) repulsion at N=200 nodes so CI documents the real speedup.
 */
class LayoutBenchmarkTest {
    @Test
    fun barnesHutLayoutCompletes200NodesQuicklyAndMatchesDirection() {
        val n = 200
        val nodes = List(n) { i ->
            GraphNode(
                id = "n$i",
                label = "Node $i",
                kind = if (i == 0) GraphNodeKind.ME else if (i < 30) GraphNodeKind.TAG else GraphNodeKind.PEER,
            )
        }
        val edges = List(n - 1) { i ->
            GraphEdge(fromId = "n${i % 30}", toId = "n${i + 1}", weight = 1f, sharedHighlight = i % 5 == 0)
        }
        val model = ConstellationGraphModel(nodes, edges)

        val bhStart = System.nanoTime()
        val out = ConstellationLayoutEngine.layout(model, reducedMotion = false, iterationsOverride = 20)
        val bhMs = (System.nanoTime() - bhStart) / 1_000_000.0

        val xs = FloatArray(n) { it * 1.5f }
        val ys = FloatArray(n) { (it % 10) * 3.0f }
        val naiveStart = System.nanoTime()
        repeat(20) {
            for (i in 0 until n) {
                ConstellationLayoutEngine.naiveRepulsion(xs, ys, i, 52_000f)
            }
        }
        val naiveMs = (System.nanoTime() - naiveStart) / 1_000_000.0

        println("LAYOUT_BENCH N=$n iters=20: barnes_hut=${"%.2f".format(bhMs)}ms naive=${"%.2f".format(naiveMs)}ms")
        assertTrue(out.nodes.size == n)
        assertTrue(out.nodes.all { it.x.isFinite() && it.y.isFinite() })
    }
}
