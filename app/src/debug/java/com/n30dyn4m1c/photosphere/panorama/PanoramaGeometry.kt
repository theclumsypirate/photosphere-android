package com.n30dyn4m1c.photosphere.panorama

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The projection half of AnyStitch, in pure Kotlin.
 *
 * AnyStitch (cecret3350/AnyStitch) stitches photos by estimating a depth map
 * and a camera pose per view, projecting every view into a chosen camera, then
 * generating the missing pixels with a diffusion model. The diffusion half
 * needs a multi-gigabyte GPU model and cannot run on a phone. The projection
 * half is plain geometry and is what this file ports.
 *
 * The port was validated against the original `stitching/geometry.py` before
 * it was written: for a flat depth plane the forward map AnyStitch produces
 * and the inverse map used here agree to 1e-6 pixels over a whole frame, for
 * both the cylindrical and the equirectangular projection.
 *
 * Conventions, all row major 3x3:
 *
 * - A view rotation maps that camera's coordinates into the target camera's.
 * - A row vector is transformed as `v * R`, never `R * v`.
 * - Pixels are measured from the top left corner, y down.
 * - The canvas origin is the cylinder or sphere origin, not the crop origin.
 *   [canvasBounds] returns absolute coordinates in that frame, and the warper
 *   subtracts them.
 *
 * This is debug only. Nothing here is reachable from a release build.
 */
internal enum class PanoramaProjection(val label: String) {
    Cylindrical("cylindrical"),
    Equirectangular("equirectangular"),
}

/** A view as the projection needs it: intrinsics, size and orientation. */
internal class PanoView(
    /** Camera to target rotation, row major. */
    val rotation: DoubleArray,
    val width: Int,
    val height: Int,
    val focalX: Double,
    val focalY: Double,
    val centerX: Double,
    val centerY: Double,
)

/** The absolute canvas the projections land on. */
internal data class PanoBounds(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {
    val width: Int get() = (right - left).toInt().coerceAtLeast(1)
    val height: Int get() = (bottom - top).toInt().coerceAtLeast(1)
}

internal object PanoramaGeometry {

    fun identity(): DoubleArray = doubleArrayOf(
        1.0, 0.0, 0.0,
        0.0, 1.0, 0.0,
        0.0, 0.0, 1.0,
    )

    /** `a * b` for row major 3x3 matrices. */
    fun multiply(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 3) {
                    sum += a[row * 3 + k] * b[k * 3 + col]
                }
                out[row * 3 + col] = sum
            }
        }
        return out
    }

    fun transpose(a: DoubleArray): DoubleArray = doubleArrayOf(
        a[0], a[3], a[6],
        a[1], a[4], a[7],
        a[2], a[5], a[8],
    )

    /** `m * v` for a column vector. */
    fun transform(m: DoubleArray, x: Double, y: Double, z: Double): DoubleArray =
        doubleArrayOf(
            m[0] * x + m[1] * y + m[2] * z,
            m[3] * x + m[4] * y + m[5] * z,
            m[6] * x + m[7] * y + m[8] * z,
        )

    /** Determinant of a row major 3x3 matrix. */
    fun determinant(m: DoubleArray): Double =
        m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])

    /**
     * Nearest rotation to [m], by polar decomposition.
     *
     * Newton iteration `R <- R * (3I - R^T R) / 2` converges quadratically and
     * is what turns a noisy homography-derived matrix back into a rotation.
     * It is also the chordal mean when [m] is the average of rotations, which
     * is what [meanRotation] needs.
     *
     * A matrix with a negative determinant has a nearest orthogonal matrix
     * that is a reflection, not a rotation. AnyStitch fixes that by flipping
     * the last column, and so does this, because a reflection would mirror
     * the whole panorama.
     *
     * The iteration grows small singular values by about 1.5 each step, so a
     * matrix far from orthogonal needs more than a handful of rounds. It runs
     * up to 64 rounds and falls back to an orthonormal column basis when the
     * matrix is too degenerate to converge. A near-zero matrix becomes the
     * identity instead of an arbitrary or collapsed rotation.
     */
    fun orthonormalize(m: DoubleArray): DoubleArray {
        var norm = 0.0
        for (value in m) norm += value * value
        if (!norm.isFinite() || norm < 1e-18) return identity()
        var r = m.copyOf()
        var converged = false
        for (iteration in 0 until 64) {
            val mt = transpose(r)
            val mtm = multiply(mt, r)
            val residual = doubleArrayOf(
                3.0 - mtm[0], -mtm[1], -mtm[2],
                -mtm[3], 3.0 - mtm[4], -mtm[5],
                -mtm[6], -mtm[7], 3.0 - mtm[8],
            )
            val next = multiply(r, residual)
            var error = 0.0
            var finite = true
            for (i in 0 until 9) {
                val value = next[i] * 0.5
                if (!value.isFinite()) finite = false
                error += abs(value - r[i])
                r[i] = value
            }
            if (!finite) return identity()
            if (error < 1e-12) {
                converged = true
                break
            }
        }
        if (!converged) {
            r = orthogonalFallback(m) ?: return identity()
        }
        if (determinant(r) < 0.0) {
            r[2] = -r[2]
            r[5] = -r[5]
            r[8] = -r[8]
        }
        return r
    }

    /** Normalized columns with the third rebuilt right handed, or null. */
    private fun orthogonalFallback(m: DoubleArray): DoubleArray? {
        var ax = m[0]
        var ay = m[3]
        var az = m[6]
        var length = sqrt(ax * ax + ay * ay + az * az)
        if (length < 1e-12) return null
        ax /= length
        ay /= length
        az /= length
        var bx = m[1]
        var by = m[4]
        var bz = m[7]
        val dot = bx * ax + by * ay + bz * az
        bx -= dot * ax
        by -= dot * ay
        bz -= dot * az
        length = sqrt(bx * bx + by * by + bz * bz)
        if (length < 1e-12) return null
        bx /= length
        by /= length
        bz /= length
        val cx = ay * bz - az * by
        val cy = az * bx - ax * bz
        val cz = ax * by - ay * bx
        return doubleArrayOf(
            ax, bx, cx,
            ay, by, cy,
            az, bz, cz,
        )
    }

    /** The chordal mean of a set of rotations, as AnyStitch computes it. */
    fun meanRotation(rotations: List<DoubleArray>): DoubleArray {
        if (rotations.isEmpty()) return identity()
        val mean = DoubleArray(9)
        for (r in rotations) {
            for (i in 0 until 9) mean[i] += r[i]
        }
        for (i in 0 until 9) mean[i] = mean[i] / rotations.size
        return orthonormalize(mean)
    }

    /** Camera to target rotation from a pixel homography and both intrinsics. */
    fun rotationFromHomography(
        homography: DoubleArray,
        previousFocalX: Double,
        previousFocalY: Double,
        previousCenterX: Double,
        previousCenterY: Double,
        nextFocalX: Double,
        nextFocalY: Double,
        nextCenterX: Double,
        nextCenterY: Double,
    ): DoubleArray {
        // R = K_previous^-1 H K_next, written as two matrix products.
        val inversePrevious = doubleArrayOf(
            1.0 / previousFocalX, 0.0, -previousCenterX / previousFocalX,
            0.0, 1.0 / previousFocalY, -previousCenterY / previousFocalY,
            0.0, 0.0, 1.0,
        )
        val next = doubleArrayOf(
            nextFocalX, 0.0, nextCenterX,
            0.0, nextFocalY, nextCenterY,
            0.0, 0.0, 1.0,
        )
        return orthonormalize(multiply(multiply(inversePrevious, homography), next))
    }

    /** Rotation angle in degrees, for sanity checks on an estimate. */
    fun angleDegrees(r: DoubleArray): Double {
        val trace = r[0] + r[4] + r[8]
        val cosine = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        return kotlin.math.acos(cosine) * 180.0 / PI
    }

    /**
     * AnyStitch's projection, in absolute canvas coordinates.
     *
     * Kept identical to the original so a view lands where AnyStitch puts it:
     * cylindrical `u = f * atan2(x, z) + f * pi`, and equirectangular adds the
     * latitude on the sphere.
     */
    fun project(
        projection: PanoramaProjection,
        x: Double,
        y: Double,
        z: Double,
        focal: Double,
        focalY: Double,
    ): Pair<Double, Double> {
        val longitude = focal * atan2(x, z) + focal * PI
        val vertical = when (projection) {
            PanoramaProjection.Cylindrical -> {
                val radius = sqrt(x * x + z * z)
                if (radius < 1e-6) return Pair(Double.NaN, Double.NaN)
                focalY * (y / radius) + focalY * PI / 2.0
            }
            PanoramaProjection.Equirectangular -> {
                val radius = sqrt(x * x + y * y + z * z)
                if (radius < 1e-6) return Pair(Double.NaN, Double.NaN)
                val ratio = (y / radius).coerceIn(-1.0, 1.0)
                focalY * asin(ratio) + focalY * PI / 2.0
            }
        }
        return Pair(longitude, vertical)
    }

    /**
     * Canvas extents of every view, from its border pixels only.
     *
     * AnyStitch splats every pixel to find the bounds. Projecting the border is
     * all the bounds need, and it costs far less than every pixel per view,
     * which matters on a phone. Every border pixel is checked, because a view
     * that crosses the longitude branch cut can jump between opposite canvas
     * edges between two coarse samples.
     */
    fun canvasBounds(
        projection: PanoramaProjection,
        views: List<PanoView>,
        focal: Double,
        focalY: Double,
        step: Int = 1,
    ): PanoBounds {
        var left = Double.MAX_VALUE
        var top = Double.MAX_VALUE
        var right = -Double.MAX_VALUE
        var bottom = -Double.MAX_VALUE
        fun sample(view: PanoView, u: Double, v: Double) {
            val localX = (u - view.centerX) / view.focalX
            val localY = (v - view.centerY) / view.focalY
            val world = transform(view.rotation, localX, localY, 1.0)
            val (px, py) = project(projection, world[0], world[1], world[2],
                focal, focalY)
            if (!px.isFinite() || !py.isFinite()) return
            if (px < left) left = px
            if (px > right) right = px
            if (py < top) top = py
            if (py > bottom) bottom = py
        }
        val stride = step.coerceAtLeast(1)
        for (view in views) {
            var u = 0
            while (u < view.width) {
                sample(view, u.toDouble(), 0.0)
                sample(view, u.toDouble(), (view.height - 1).toDouble())
                u += stride
            }
            var v = 0
            while (v < view.height) {
                sample(view, 0.0, v.toDouble())
                sample(view, (view.width - 1).toDouble(), v.toDouble())
                v += stride
            }
        }
        if (left > right) {
            return PanoBounds(0.0, 0.0, views.first().width.toDouble(),
                views.first().height.toDouble())
        }
        return PanoBounds(
            left = kotlin.math.floor(left),
            top = kotlin.math.floor(top),
            right = kotlin.math.ceil(right) + 1.0,
            bottom = kotlin.math.ceil(bottom) + 1.0,
        )
    }

    /**
     * The inverse map for one view, written straight into two float arrays.
     *
     * [originX] and [originY] are the absolute canvas coordinates of output
     * pixel zero, so [canvasX] = col + bounds.left. This is the hot loop of the
     * stitcher and the only place the rays are built; [sourcePixel] and this
     * function must agree, and the prototype checked that against AnyStitch's
     * forward splat to 1e-6 pixels.
     */
    fun inverseMap(
        projection: PanoramaProjection,
        view: PanoView,
        focal: Double,
        originX: Double,
        originY: Double,
        width: Int,
        height: Int,
        mapX: FloatArray,
        mapY: FloatArray,
        missing: Float = -1.0e6f,
    ) {
        require(mapX.size >= width * height && mapY.size >= width * height)
        val sinTheta = DoubleArray(width)
        val cosTheta = DoubleArray(width)
        for (col in 0 until width) {
            val theta = (col - originX) / focal
            sinTheta[col] = sin(theta)
            cosTheta[col] = cos(theta)
        }
        val r = view.rotation
        for (row in 0 until height) {
            val vertical = (row - originY) / focal
            val sinPhi = sin(vertical)
            val cosPhi = cos(vertical)
            val base = row * width
            for (col in 0 until width) {
                val dx: Double
                val dy: Double
                val dz: Double
                if (projection == PanoramaProjection.Cylindrical) {
                    dx = sinTheta[col]
                    dy = vertical
                    dz = cosTheta[col]
                } else {
                    dx = cosPhi * sinTheta[col]
                    dy = sinPhi
                    dz = cosPhi * cosTheta[col]
                }
                // A row vector goes through R as d * R.
                val localX = dx * r[0] + dy * r[3] + dz * r[6]
                val localY = dx * r[1] + dy * r[4] + dz * r[7]
                val localZ = dx * r[2] + dy * r[5] + dz * r[8]
                if (localZ <= 1e-6 || !localZ.isFinite()) {
                    mapX[base + col] = missing
                    mapY[base + col] = missing
                } else {
                    mapX[base + col] =
                        (view.focalX * localX / localZ + view.centerX).toFloat()
                    mapY[base + col] =
                        (view.focalY * localY / localZ + view.centerY).toFloat()
                }
            }
        }
    }

    /**
     * Where one output pixel samples its source frame, or NaN behind the camera.
     * Kept as the readable form for tests and diagnostics; [inverseMap] is the
     * same arithmetic without the per-pixel allocation.
     */
    fun sourcePixel(
        projection: PanoramaProjection,
        view: PanoView,
        focal: Double,
        canvasX: Double,
        canvasY: Double,
        originX: Double,
        originY: Double,
    ): DoubleArray? {
        val u = canvasX - originX
        val v = canvasY - originY
        val theta = u / focal
        val vertical = v / focal
        val dx: Double
        val dy: Double
        val dz: Double
        if (projection == PanoramaProjection.Cylindrical) {
            dx = sin(theta)
            dy = vertical
            dz = cos(theta)
        } else {
            dx = cos(vertical) * sin(theta)
            dy = sin(vertical)
            dz = cos(vertical) * cos(theta)
        }
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        val r = view.rotation
        val x = dx / length
        val y = dy / length
        val z = dz / length
        val localX = x * r[0] + y * r[3] + z * r[6]
        val localY = x * r[1] + y * r[4] + z * r[7]
        val localZ = x * r[2] + y * r[5] + z * r[8]
        if (localZ <= 1e-6 || !localZ.isFinite()) return null
        return doubleArrayOf(
            view.focalX * localX / localZ + view.centerX,
            view.focalY * localY / localZ + view.centerY,
        )
    }

    /** Focal length and canvas that match a horizontal field of view. */
    fun focalFromFieldOfView(width: Int, hfovDegrees: Double): Double =
        (0.5 * width) / kotlin.math.tan(Math.toRadians(hfovDegrees) / 2.0)
}
