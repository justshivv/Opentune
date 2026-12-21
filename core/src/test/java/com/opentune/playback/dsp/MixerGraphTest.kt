package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MixerGraphTest {
    private val frames = 512

    private fun impulseInto(
        graph: MixerGraph,
        busId: String,
        value: Float = 1f,
    ) {
        val input = graph.inputBuffer(busId)
        input[0] = value
        input[1] = value
    }

    @Test
    fun singleBusPassesThroughAtUnity() {
        val graph = MixerGraphBuilder(frames, 100).addBus(BusSpec("main")).build()
        impulseInto(graph, "main", 0.5f)
        val out = FloatArray(frames * 2)
        graph.process(out, frames)
        assertEquals(0.5f, out[0], 0.001f)
        assertEquals(0.5f, out[1], 0.001f)
        assertEquals(0, graph.totalLatencySamples)
    }

    @Test
    fun sendFeedsTargetBusWithGain() {
        val graph =
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("dry", toMaster = false))
                .addBus(BusSpec("verb"))
                .addSend(SendSpec("dry", "verb", gain = 0.5f))
                .build()
        impulseInto(graph, "dry")
        val out = FloatArray(frames * 2)
        graph.process(out, frames)
        assertEquals(0.5f, out[0], 0.001f)
    }

    @Test
    fun muteAndSoloFollowMixerRules() {
        fun build(
            muted: Boolean,
            soloOther: Boolean,
        ): Float {
            val graph =
                MixerGraphBuilder(frames, 100)
                    .addBus(BusSpec("a", muted = muted))
                    .addBus(BusSpec("b", solo = soloOther))
                    .build()
            impulseInto(graph, "a")
            val out = FloatArray(frames * 2)
            graph.process(out, frames)
            return out[0]
        }
        assertEquals(1f, build(muted = false, soloOther = false), 0.001f)
        assertEquals(0f, build(muted = true, soloOther = false), 0.001f)
        assertEquals(0f, build(muted = false, soloOther = true), 0.001f)
    }

    @Test
    fun preFaderSendIgnoresMutePostFaderDoesNot() {
        fun build(preFader: Boolean): Float {
            val graph =
                MixerGraphBuilder(frames, 100)
                    .addBus(BusSpec("dry", muted = true, toMaster = false))
                    .addBus(BusSpec("verb"))
                    .addSend(SendSpec("dry", "verb", preFader = preFader))
                    .build()
            impulseInto(graph, "dry")
            val out = FloatArray(frames * 2)
            graph.process(out, frames)
            return out[0]
        }
        assertEquals(1f, build(preFader = true), 0.001f)
        assertEquals(0f, build(preFader = false), 0.001f)
    }

    @Test
    fun cycleIsRejectedAtBuildTime() {
        val builder =
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("a"))
                .addBus(BusSpec("b"))
                .addSend(SendSpec("a", "b"))
                .addSend(SendSpec("b", "a"))
        val error = assertThrows(MixerGraphException::class.java) { builder.build() }
        assertTrue(error.message!!.contains("cycle"))
    }

    @Test
    fun costOverBudgetIsRejectedAtBuildTime() {
        val builder =
            MixerGraphBuilder(frames, costBudgetMacPerSample = 50)
                .addBus(BusSpec("a", costMacPerSample = 30))
                .addBus(BusSpec("b", costMacPerSample = 30))
        val error = assertThrows(MixerGraphException::class.java) { builder.build() }
        assertTrue(error.message!!.contains("budget"))
    }

    @Test
    fun latencyCompensationAlignsDryAndLatentPaths() {
        val delayFrames = 100
        val ring = FloatArray(delayFrames * 2)
        var index = 0
        val latent =
            BusProcessor { buffer, offset, count ->
                for (frame in 0 until count) {
                    val slot = index * 2
                    val left = buffer[offset + frame * 2]
                    val right = buffer[offset + frame * 2 + 1]
                    buffer[offset + frame * 2] = ring[slot]
                    buffer[offset + frame * 2 + 1] = ring[slot + 1]
                    ring[slot] = left
                    ring[slot + 1] = right
                    index = (index + 1) % delayFrames
                }
            }
        val graph =
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("dry"))
                .addBus(BusSpec("latent", latencySamples = delayFrames, processor = latent))
                .build()
        assertEquals(delayFrames, graph.totalLatencySamples)
        impulseInto(graph, "dry")
        impulseInto(graph, "latent")
        val out = FloatArray(frames * 2)
        graph.process(out, frames)
        // Both impulses must land together at frame 100, nothing earlier.
        assertEquals(0f, out[0], 0.001f)
        assertEquals(2f, out[delayFrames * 2], 0.001f)
    }

    @Test
    fun midSideLaneProcessorSeesMidAndSide() {
        val killSide =
            BusProcessor { buffer, offset, count ->
                for (frame in 0 until count) buffer[offset + frame * 2 + 1] = 0f
            }
        val graph =
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("ms", laneMode = LaneMode.MID_SIDE, processor = killSide))
                .build()
        val input = graph.inputBuffer("ms")
        input[0] = 0.8f
        input[1] = -0.2f
        val out = FloatArray(frames * 2)
        graph.process(out, frames)
        assertEquals(0.3f, out[0], 0.001f)
        assertEquals(0.3f, out[1], 0.001f)
    }

    @Test
    fun swapPublishesNewGraphAndReturnsRetired() {
        val first = MixerGraphBuilder(frames, 100).addBus(BusSpec("a")).build()
        val second = MixerGraphBuilder(frames, 100).addBus(BusSpec("b")).build()
        val swapper = MixerGraphSwapper(first)
        val retired = swapper.swap(second)
        assertSame(first, retired)
        assertSame(second, swapper.current)
    }

    @Test
    fun resetClearsBusProcessorsToo() {
        // A processor holding state — a rack, a room — must not keep
        // the sound it froze with when the graph is reset.
        var resets = 0
        val processor = object : BusProcessor {
            override fun process(buffer: FloatArray, offset: Int, frames: Int) {}
            override fun reset() {
                resets++
            }
        }
        val graph = MixerGraphBuilder(frames, 100)
            .addBus(BusSpec("a", processor = processor))
            .build()
        graph.reset()
        assertEquals(1, resets)
    }

    @Test
    fun unknownBusAndDuplicateIdsAreRejected() {
        assertThrows(MixerGraphException::class.java) {
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("a"))
                .addSend(SendSpec("a", "ghost"))
                .build()
        }
        assertThrows(MixerGraphException::class.java) {
            MixerGraphBuilder(frames, 100)
                .addBus(BusSpec("a"))
                .addBus(BusSpec("a"))
                .build()
        }
    }
}
