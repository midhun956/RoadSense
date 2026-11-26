package com.roadsense.app.core.math

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: Vec3) = Vec3(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3) = Vec3(x - other.x, y - other.y, z - other.z)
    operator fun times(scalar: Float) = Vec3(x * scalar, y * scalar, z * scalar)
    operator fun div(scalar: Float) = Vec3(x / scalar, y / scalar, z / scalar)

    fun dot(other: Vec3): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3): Vec3 = Vec3(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )

    fun norm(): Float = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3 {
        val n = norm()
        return if (n > 1e-6f) this / n else ZERO
    }

    companion object {
        val ZERO = Vec3(0f, 0f, 0f)
        val UNIT_X = Vec3(1f, 0f, 0f)
        val UNIT_Y = Vec3(0f, 1f, 0f)
        val UNIT_Z = Vec3(0f, 0f, 1f)
    }
}

/**
 * Unit quaternion (x, y, z, w) representing a 3D rotation.
 * Pure Kotlin, zero Android dependencies for fast JVM unit testing.
 */
data class Quaternion(val x: Float, val y: Float, val z: Float, val w: Float) {

    fun norm(): Float = sqrt(x * x + y * y + z * z + w * w)

    fun normalized(): Quaternion {
        val n = norm()
        return if (n > 1e-6f) Quaternion(x / n, y / n, z / n, w / n) else IDENTITY
    }

    fun conjugate(): Quaternion = Quaternion(-x, -y, -z, w)

    operator fun times(q: Quaternion): Quaternion = Quaternion(
        x = w * q.x + x * q.w + y * q.z - z * q.y,
        y = w * q.y - x * q.z + y * q.w + z * q.x,
        z = w * q.z + x * q.y - y * q.x + z * q.w,
        w = w * q.w - x * q.x - y * q.y - z * q.z
    )

    /** Rotates a 3D vector v by this quaternion: q * (v, 0) * q^-1 */
    fun rotate(v: Vec3): Vec3 {
        val qx = x
        val qy = y
        val qz = z
        val qw = w
        val ix = qw * v.x + qy * v.z - qz * v.y
        val iy = qw * v.y + qz * v.x - qx * v.z
        val iz = qw * v.z + qx * v.y - qy * v.x
        val iw = -qx * v.x - qy * v.y - qz * v.z

        return Vec3(
            x = ix * qw + iw * -qx + iy * -qz - iz * -qy,
            y = iy * qw + iw * -qy + iz * -qx - ix * -qz,
            z = iz * qw + iw * -qz + ix * -qy - iy * -qx
        )
    }

    /** Returns (rollRad, pitchRad, yawRad) in ZYX aerospace convention. */
    fun toEulerRadians(): Triple<Float, Float, Float> {
        val sinrCosp = 2f * (w * x + y * z)
        val cosrCosp = 1f - 2f * (x * x + y * y)
        val roll = atan2(sinrCosp, cosrCosp)

        val sinp = 2f * (w * y - z * x)
        val pitch = if (kotlin.math.abs(sinp) >= 1f) {
            (PI / 2.0).toFloat() * if (sinp >= 0f) 1f else -1f
        } else {
            asin(sinp)
        }

        val sinyCosp = 2f * (w * z + x * y)
        val cosyCosp = 1f - 2f * (y * y + z * z)
        val yaw = atan2(sinyCosp, cosyCosp)

        return Triple(roll, pitch, yaw)
    }

    companion object {
        val IDENTITY = Quaternion(0f, 0f, 0f, 1f)

        fun fromAxisAngle(axis: Vec3, angleRad: Float): Quaternion {
            val half = angleRad * 0.5f
            val s = sin(half)
            val u = axis.normalized()
            return Quaternion(u.x * s, u.y * s, u.z * s, cos(half)).normalized()
        }

        /**
         * Builds the shortest-arc rotation quaternion aligning unit vector [from] to [to].
         */
        fun fromTwoVectors(from: Vec3, to: Vec3): Quaternion {
            val u = from.normalized()
            val v = to.normalized()
            val dot = u.dot(v).coerceIn(-1f, 1f)
            if (dot > 0.99999f) return IDENTITY
            if (dot < -0.99999f) {
                var ortho = Vec3.UNIT_X.cross(u)
                if (ortho.norm() < 1e-3f) ortho = Vec3.UNIT_Y.cross(u)
                return fromAxisAngle(ortho, PI.toFloat())
            }
            val c = u.cross(v)
            val s = sqrt((1f + dot) * 2f)
            val invS = 1f / s
            return Quaternion(c.x * invS, c.y * invS, c.z * invS, s * 0.5f).normalized()
        }

        /**
         * Builds a rotation quaternion from an orthonormal basis (X=right, Y=forward, Z=up)
         * mapping device coordinates into vehicle coordinates.
         */
        fun fromBasis(right: Vec3, forward: Vec3, up: Vec3): Quaternion {
            val m00 = right.x; val m01 = right.y; val m02 = right.z
            val m10 = forward.x; val m11 = forward.y; val m12 = forward.z
            val m20 = up.x; val m21 = up.y; val m22 = up.z
            val trace = m00 + m11 + m22
            return if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                Quaternion(
                    x = (m21 - m12) / s,
                    y = (m02 - m20) / s,
                    z = (m10 - m01) / s,
                    w = 0.25f * s
                ).normalized()
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quaternion(
                    x = 0.25f * s,
                    y = (m01 + m10) / s,
                    z = (m02 + m20) / s,
                    w = (m21 - m12) / s
                ).normalized()
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quaternion(
                    x = (m01 + m10) / s,
                    y = 0.25f * s,
                    z = (m12 + m21) / s,
                    w = (m02 - m20) / s
                ).normalized()
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quaternion(
                    x = (m02 + m20) / s,
                    y = (m12 + m21) / s,
                    z = 0.25f * s,
                    w = (m10 - m01) / s
                ).normalized()
            }
        }
    }
}

fun Float.toDegrees(): Float = (this * 180.0 / PI).toFloat()
fun Float.toRadians(): Float = (this * PI / 180.0).toFloat()

fun angleBetweenVectorsDeg(a: Vec3, b: Vec3): Float {
    val na = a.norm()
    val nb = b.norm()
    if (na < 1e-6f || nb < 1e-6f) return 0f
    val cosTheta = (a.dot(b) / (na * nb)).coerceIn(-1f, 1f)
    return acos(cosTheta).toDegrees()
}
