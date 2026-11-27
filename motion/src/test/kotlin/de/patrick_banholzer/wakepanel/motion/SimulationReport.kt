// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import de.patrick_banholzer.wakepanel.motion.sim.Scenario
import de.patrick_banholzer.wakepanel.motion.sim.Scenarios
import org.junit.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Renders every standard scenario into build/sim: a PNG with frame thumbnails
 * (changed blocks in red) and a timeline of changed fraction, brightness change
 * and events, plus summary.md. Not an assertion test; it is the visual check
 * of what the detector sees. Runs as part of :motion:test.
 */
class SimulationReport {

    @Test
    fun renderReport() {
        val outDir = File(System.getProperty("wakepanel.simOut") ?: "build/sim").apply { mkdirs() }
        val summary = StringBuilder("# Simulation report\n\n| Scenario | Duration | Events |\n|---|---|---|\n")
        for (scenario in Scenarios.all()) {
            val result = scenario.run(keepFrames = scenario.durationSec <= 200.0)
            if (scenario.durationSec <= 200.0) render(result, File(outDir, "${scenario.name}.png"))
            val events = result.events.joinToString(", ") { (t, e) -> "%.1fs %s".format(t, e) }.ifEmpty { "none" }
            summary.append("| ${scenario.name} | ${scenario.durationSec.toInt()} s | $events |\n")
        }
        File(outDir, "summary.md").writeText(summary.toString())
    }

    private fun render(result: Scenario.Result, file: File) {
        val frames = result.frames
        val thumbsWanted = 8
        // Thumbnails around the interesting part: first event, else evenly spaced.
        val firstEvent = frames.indexOfFirst { it.analysis.event != null }
        val centre = if (firstEvent >= 0) firstEvent else frames.size / 2
        val start = (centre - 3).coerceIn(0, (frames.size - thumbsWanted).coerceAtLeast(0))
        val thumbs = frames.subList(start, (start + thumbsWanted).coerceAtMost(frames.size))
        val tw = 160
        val th = 120
        val chartH = 220
        val img = BufferedImage(tw * thumbsWanted, th + 20 + chartH, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Color(250, 250, 250)
        g.fillRect(0, 0, img.width, img.height)
        g.font = Font(Font.SANS_SERIF, Font.PLAIN, 11)

        thumbs.forEachIndexed { k, rec ->
            val f = rec.frame
            val x0 = k * tw
            for (y in 0 until th) for (x in 0 until tw) {
                val v = f.luma(x * f.width / tw, y * f.height / th)
                img.setRGB(x0 + x, y, (v shl 16) or (v shl 8) or v)
            }
            val a = rec.analysis
            a.changedMask?.let { mask ->
                g.color = Color(255, 0, 0, 110)
                val bw = tw.toDouble() / a.gridCols
                val bh = th.toDouble() / a.gridRows
                for (i in mask.indices) if (mask[i]) {
                    g.fillRect(x0 + ((i % a.gridCols) * bw).toInt(), ((i / a.gridCols) * bh).toInt(), bw.toInt() + 1, bh.toInt() + 1)
                }
            }
            g.color = Color.BLACK
            val label = "%.1fs %s".format(f.timestampNanos / 1e9, a.event?.name ?: a.state.name.lowercase())
            g.drawString(label, x0 + 3, th + 14)
        }

        // Timeline.
        val top = th + 20
        val w = img.width
        val n = frames.size
        fun xOf(i: Int) = (i.toDouble() / (n - 1).coerceAtLeast(1) * (w - 1)).toInt()
        val maxFraction = 0.3
        g.color = Color(225, 225, 225)
        g.drawLine(0, top + chartH / 2, w, top + chartH / 2)
        g.stroke = BasicStroke(1.5f)
        // Changed fraction (blue, 0..30 %) with trigger threshold (dashed).
        g.color = Color(40, 90, 200)
        for (i in 1 until n) {
            val y0 = top + chartH - (frames[i - 1].analysis.changedFraction / maxFraction * chartH).toInt().coerceAtMost(chartH)
            val y1 = top + chartH - (frames[i].analysis.changedFraction / maxFraction * chartH).toInt().coerceAtMost(chartH)
            g.drawLine(xOf(i - 1), y0, xOf(i), y1)
        }
        val thr = top + chartH - (MotionConfig().triggerFraction / maxFraction * chartH).toInt()
        g.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
        g.drawLine(0, thr, w, thr)
        g.stroke = BasicStroke(1.5f)
        // Brightness change in EV (orange, +-4 EV around the middle line).
        g.color = Color(220, 120, 20)
        for (i in 1 until n) {
            fun yEv(v: Float) = top + chartH / 2 - (v.coerceIn(-4f, 4f) / 4f * chartH / 2).toInt()
            g.drawLine(xOf(i - 1), yEv(frames[i - 1].analysis.brightnessChangeEv), xOf(i), yEv(frames[i].analysis.brightnessChangeEv))
        }
        // Events as vertical markers.
        frames.forEachIndexed { i, rec ->
            val e = rec.analysis.event ?: return@forEachIndexed
            g.color = when (e) {
                DetectionEvent.MOTION -> Color(200, 30, 30)
                DetectionEvent.LIGHT_ON -> Color(30, 160, 60)
                DetectionEvent.LIGHT_OFF -> Color(90, 90, 90)
            }
            g.drawLine(xOf(i), top, xOf(i), top + chartH)
        }
        g.color = Color.BLACK
        g.drawString("${result.name}  |  blue: changed fraction (0-30 %, dashed = trigger)  orange: brightness change (+-4 EV)  red/green/grey: MOTION/LIGHT_ON/LIGHT_OFF", 4, top + 12)
        g.dispose()
        ImageIO.write(img, "png", file)
    }
}
