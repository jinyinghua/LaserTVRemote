package com.laserremote.mobile.vision

import kotlin.math.abs

/**
 * Mode B: Optical Absolute Laser Pointer via 4-Corner TV Bezel Homography.
 *
 * When the rear camera detects the 4 corners of the TV screen bezel in the camera preview frame:
 *   Top-Left (u0, v0), Top-Right (u1, v1), Bottom-Right (u2, v2), Bottom-Left (u3, v3)
 *
 * This solver computes the 3x3 Projective Homography Matrix H that maps any point in the camera frame
 * to normalized TV screen coordinates [0.0..1.0, 0.0..1.0].
 *
 * Even if the user points the phone at the TV from a 45° angle on the corner of the sofa,
 * projecting the camera optical center (cx, cy) = (0.5, 0.5) through H yields the exact physical
 * pixel on the TV that the phone nozzle is aimed at—zero drift, true laser-pointer geometry.
 */
object CameraHomographyTracker {

    data class Point2F(val u: Float, val v: Float)

    data class ScreenHitResult(
        val normX: Float,
        val normY: Float,
        val isInsideScreen: Boolean
    )

    /**
     * Given the 4 detected TV screen corners in normalized camera coordinates [0..1]
     * ordered clockwise: [topLeft, topRight, bottomRight, bottomLeft],
     * computes where the camera optical center [opticalCenter] (default 0.5, 0.5) intersects the TV plane.
     */
    fun computeLaserIntersection(
        tvCornersInCamera: List<Point2F>,
        opticalCenter: Point2F = Point2F(0.5f, 0.5f)
    ): ScreenHitResult? {
        if (tvCornersInCamera.size != 4) return null

        // Target TV canonical unit square corners: (0,0), (1,0), (1,1), (0,1)
        val dst = listOf(
            Point2F(0f, 0f),
            Point2F(1f, 0f),
            Point2F(1f, 1f),
            Point2F(0f, 1f)
        )

        val h = solveHomography3x3(tvCornersInCamera, dst) ?: return null
        val denom = h[6] * opticalCenter.u + h[7] * opticalCenter.v + h[8]
        if (abs(denom) < 1e-7f) return null

        val tvX = ((h[0] * opticalCenter.u + h[1] * opticalCenter.v + h[2]) / denom).toFloat()
        val tvY = ((h[3] * opticalCenter.u + h[4] * opticalCenter.v + h[5]) / denom).toFloat()

        val inside = tvX in -0.05f..1.05f && tvY in -0.05f..1.05f
        return ScreenHitResult(
            normX = tvX.coerceIn(0f, 1f),
            normY = tvY.coerceIn(0f, 1f),
            isInsideScreen = inside
        )
    }

    /**
     * Solves the 8-DOF homography linear system A * h = b using Gaussian elimination with partial pivoting.
     */
    fun solveHomography3x3(src: List<Point2F>, dst: List<Point2F>): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val u = src[i].u.toDouble()
            val v = src[i].v.toDouble()
            val x = dst[i].u.toDouble()
            val y = dst[i].v.toDouble()

            val r1 = i * 2
            a[r1][0] = u; a[r1][1] = v; a[r1][2] = 1.0
            a[r1][3] = 0.0; a[r1][4] = 0.0; a[r1][5] = 0.0
            a[r1][6] = -u * x; a[r1][7] = -v * x; a[r1][8] = x

            val r2 = r1 + 1
            a[r2][0] = 0.0; a[r2][1] = 0.0; a[r2][2] = 0.0
            a[r2][3] = u; a[r2][4] = v; a[r2][5] = 1.0
            a[r2][6] = -u * y; a[r2][7] = -v * y; a[r2][8] = y
        }

        // Gaussian elimination on 8x9 augmented matrix
        for (col in 0 until 8) {
            var pivot = col
            for (row in col + 1 until 8) {
                if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
            }
            if (abs(a[pivot][col]) < 1e-10) return null
            val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp

            val div = a[col][col]
            for (j in col..8) a[col][j] /= div

            for (row in 0 until 8) {
                if (row != col) {
                    val factor = a[row][col]
                    for (j in col..8) a[row][j] -= factor * a[col][j]
                }
            }
        }

        return DoubleArray(9) { idx -> if (idx < 8) a[idx][8] else 1.0 }
    }
}
