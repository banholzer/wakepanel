// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.motion

import kotlin.math.ln
import kotlin.math.exp

/**
 * Tuning knobs of [MotionDetector]. Defaults are a starting point; real devices
 * differ in noise and optics, which is what the calibration screen is for.
 */
data class MotionConfig(
    /** Grid the frame is averaged into. 32x24 keeps blocks large enough to average noise away. */
    val gridCols: Int = 32,
    val gridRows: Int = 24,
    /** A block counts as changed when its residual exceeds noiseK * sigma + minBlockDelta (luma units). */
    val noiseK: Float = 4f,
    val minBlockDelta: Float = 3f,
    /** Fraction of blocks that must change for a frame to count as "changed". */
    val triggerFraction: Float = 0.03f,
    /** Ignore isolated changed blocks (salt noise); a changed block needs a changed 4-neighbour. */
    val requireNeighbour: Boolean = true,
    /** MOTION fires when at least [requiredFrames] changed frames fall within [windowNanos]. */
    val requiredFrames: Int = 2,
    val windowNanos: Long = 1_000_000_000L,
    /** Time constant for absorbing slow changes (daylight, auto exposure drift) into the background. */
    val backgroundTauNanos: Long = 4_000_000_000L,
    /** Changed blocks adapt this much slower, so someone standing still fades out eventually. */
    val changedBlockSlowdown: Float = 0.25f,
    /** Frames used to learn background and noise before any event is reported. */
    val warmupFrames: Int = 4,
    /** Whole-scene brightness jump (in EV, i.e. factor 2^ev of light) that counts as a light switch. */
    val lightEv: Float = 1f,
    /** A light event also needs the mean luma to move at least this much (guards against quantisation in the dark). */
    val minLightLumaDelta: Float = 6f,
    /** Time constant of the scene-brightness reference; slower changes than this never count as a light switch. */
    val lightReferenceTauNanos: Long = 3_000_000_000L,
    /** After a light switch, auto exposure settles; no events and background relearned meanwhile. */
    val lightSettleNanos: Long = 2_000_000_000L,
    /**
     * A darkening with this fraction of blocks changed even after gain compensation is
     * treated as a big object close to the camera (MOTION), not as the light going off.
     */
    val occlusionFraction: Float = 0.25f,
    /** Approximate display gamma of camera luma; used to estimate scene brightness from luma. */
    val gamma: Float = 2.2f,
) {
    init {
        require(requiredFrames >= 1) { "requiredFrames must be >= 1" }
        require(triggerFraction in 0f..1f) { "triggerFraction must be within 0..1" }
    }

    companion object {
        /**
         * Maps a user-facing sensitivity (0 = least sensitive, 100 = most) to [triggerFraction],
         * logarithmically between 20 % and 0.5 % of the frame.
         */
        fun triggerFractionForSensitivity(sensitivity: Int): Float {
            val s = sensitivity.coerceIn(0, 100) / 100.0
            val hi = ln(0.20)
            val lo = ln(0.005)
            return exp(hi + (lo - hi) * s).toFloat()
        }
    }
}
