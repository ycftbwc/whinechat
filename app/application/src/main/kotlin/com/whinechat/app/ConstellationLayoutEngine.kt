package com.whinechat.app

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class GraphNodeKind { ME, TAG, PEER }

data class GraphNode(
    val id: String,
    val label: String,
    val kind: GraphNodeKind,
    val x: Float = 0f,
    val y: Float = 0f,
    val vx: Float = 0f,
    val vy: Float = 0f,
    val radius: Float = 18f,
    val sharedHighlight: Boolean = false,
    val ringHint: Float = 0f,
)

data class GraphEdge(
    val fromId: String,
    val toId: String,
    val weight: Float = 1f,
    val sharedHighlight: Boolean = false,
)

data class ConstellationGraphModel(
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
)

/**
 * Pure Kotlin Barnes-Hut quadtree force-directed layout engine.
 * Designed to run off the main thread on Dispatchers.Default and scale smoothly
 * to hundreds of nodes with adaptive theta and iteration limits.
 */
object ConstellationLayoutEngine {
    private const val MIN_QUAD_SIZE = 1f
    private const val EPSILON = 1f

    internal class QuadNode(
        val cx: Float,
        val cy: Float,
        val halfSize: Float,
    ) {
        var mass: Float = 0f
        var comX: Float = 0f
        var comY: Float = 0f
        var bodyIndex: Int = -1
        var children: Array<QuadNode?>? = null

        fun insert(idx: Int, px: Float, py: Float, depth: Int = 0) {
            if (mass == 0f) {
                mass = 1f
                comX = px
                comY = py
                bodyIndex = idx
                return
            }
            if (halfSize <= MIN_QUAD_SIZE || depth >= 16) {
                val total = mass + 1f
                comX = (comX * mass + px) / total
                comY = (comY * mass + py) / total
                mass = total
                bodyIndex = -1
                return
            }
            if (children == null) {
                split()
                val existing = bodyIndex
                if (existing >= 0) {
                    bodyIndex = -1
                    insertIntoChild(existing, comX, comY, depth + 1)
                }
            }
            val total = mass + 1f
            comX = (comX * mass + px) / total
            comY = (comY * mass + py) / total
            mass = total
            insertIntoChild(idx, px, py, depth + 1)
        }

        private fun split() {
            val h = halfSize * 0.5f
            children = arrayOf(
                QuadNode(cx - h, cy - h, h),
                QuadNode(cx + h, cy - h, h),
                QuadNode(cx - h, cy + h, h),
                QuadNode(cx + h, cy + h, h),
            )
        }

        private fun insertIntoChild(idx: Int, px: Float, py: Float, depth: Int) {
            val east = if (px >= cx) 1 else 0
            val south = if (py >= cy) 2 else 0
            children?.get(east + south)?.insert(idx, px, py, depth)
        }

        fun accumulateRepulsion(
            selfIdx: Int,
            px: Float,
            py: Float,
            theta: Float,
            strength: Float,
            out: FloatArray,
        ) {
            if (mass == 0f || bodyIndex == selfIdx) return
            val dx = px - comX
            val dy = py - comY
            val distSq = dx * dx + dy * dy + EPSILON
            val dist = sqrt(distSq)
            val width = halfSize * 2f

            if (children == null || (width / dist) < theta) {
                val force = (strength * mass) / distSq
                out[0] += (dx / dist) * force
                out[1] += (dy / dist) * force
            } else {
                children?.forEach { child ->
                    child?.accumulateRepulsion(selfIdx, px, py, theta, strength, out)
                }
            }
        }
    }

    fun layout(
        model: ConstellationGraphModel,
        reducedMotion: Boolean = false,
        iterationsOverride: Int? = null,
        previous: ConstellationGraphModel? = null,
        concentricRingsByHop: Boolean = false,
    ): ConstellationGraphModel {
        if (model.nodes.isEmpty()) return model
        val n = model.nodes.size
        val theta = if (n > 80) 0.9f else 0.7f
        val prevById = previous?.nodes?.associateBy { it.id }.orEmpty()
        val warmStart = prevById.isNotEmpty() && !concentricRingsByHop
        val iterations = iterationsOverride ?: when {
            reducedMotion -> 12
            warmStart && n <= 80 -> 24
            n > 150 -> 36
            n > 50 -> 55
            else -> 75
        }
        val repulsion = 52_000f
        val springLength = 155f
        val springK = 0.04f
        val centerGravity = 0.015f
        val damping = 0.82f

        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val vxs = FloatArray(n)
        val vys = FloatArray(n)
        val idToIndex = HashMap<String, Int>(n * 2)

        model.nodes.forEachIndexed { idx, node ->
            idToIndex[node.id] = idx
            val prevNode = prevById[node.id]
            if (node.kind == GraphNodeKind.ME) {
                xs[idx] = 0f
                ys[idx] = 0f
            } else if (prevNode != null && !concentricRingsByHop) {
                xs[idx] = prevNode.x
                ys[idx] = prevNode.y
            } else {
                val angle = (idx * 2.3999632f)
                val ring = when {
                    concentricRingsByHop && node.ringHint > 0f -> node.ringHint
                    node.kind == GraphNodeKind.TAG -> 110f
                    else -> 220f
                }
                xs[idx] = cos(angle) * ring + (idx % 5) * 3f
                ys[idx] = sin(angle) * ring + (idx % 3) * 3f
            }
        }

        val fOut = FloatArray(2)
        val fxs = FloatArray(n)
        val fys = FloatArray(n)

        repeat(iterations) {
            var maxCoord = 50f
            for (i in 0 until n) {
                maxCoord = max(maxCoord, max(abs(xs[i]), abs(ys[i])))
            }
            val root = QuadNode(0f, 0f, maxCoord + 40f)
            for (i in 0 until n) {
                root.insert(i, xs[i], ys[i])
            }
            fxs.fill(0f)
            fys.fill(0f)

            for (i in 0 until n) {
                fOut[0] = 0f
                fOut[1] = 0f
                root.accumulateRepulsion(i, xs[i], ys[i], theta, repulsion, fOut)
                fxs[i] += fOut[0] - xs[i] * centerGravity
                fys[i] += fOut[1] - ys[i] * centerGravity
                val ring = model.nodes[i].ringHint
                if (concentricRingsByHop && ring > 0f) {
                    val dist = sqrt(xs[i] * xs[i] + ys[i] * ys[i] + EPSILON)
                    val pull = (ring - dist) * 0.08f
                    fxs[i] += (xs[i] / dist) * pull
                    fys[i] += (ys[i] / dist) * pull
                }
            }

            for (edge in model.edges) {
                val a = idToIndex[edge.fromId] ?: continue
                val b = idToIndex[edge.toId] ?: continue
                val dx = xs[b] - xs[a]
                val dy = ys[b] - ys[a]
                val dist = sqrt(dx * dx + dy * dy + EPSILON)
                val targetLen = if (edge.sharedHighlight) springLength * 0.85f else springLength
                val f = (dist - targetLen) * springK * edge.weight
                val fx = (dx / dist) * f
                val fy = (dy / dist) * f
                fxs[a] += fx
                fys[a] += fy
                fxs[b] -= fx
                fys[b] -= fy
            }

            for (i in 0 until n) {
                if (model.nodes[i].kind == GraphNodeKind.ME) {
                    xs[i] = 0f
                    ys[i] = 0f
                    continue
                }
                vxs[i] = (vxs[i] + fxs[i]) * damping
                vys[i] = (vys[i] + fys[i]) * damping
                val speed = sqrt(vxs[i] * vxs[i] + vys[i] * vys[i])
                val cap = 32f
                if (speed > cap) {
                    vxs[i] = (vxs[i] / speed) * cap
                    vys[i] = (vys[i] / speed) * cap
                }
                xs[i] += vxs[i]
                ys[i] += vys[i]
            }
        }

        val updated = model.nodes.mapIndexed { i, node -> node.copy(x = xs[i], y = ys[i]) }
        return model.copy(nodes = updated)
    }

    internal fun naiveRepulsion(
        xs: FloatArray,
        ys: FloatArray,
        selfIdx: Int,
        strength: Float,
    ): Pair<Float, Float> {
        var fx = 0f
        var fy = 0f
        for (j in xs.indices) {
            if (j == selfIdx) continue
            val dx = xs[selfIdx] - xs[j]
            val dy = ys[selfIdx] - ys[j]
            val distSq = dx * dx + dy * dy + EPSILON
            val dist = sqrt(distSq)
            val force = strength / distSq
            fx += (dx / dist) * force
            fy += (dy / dist) * force
        }
        return fx to fy
    }
}
