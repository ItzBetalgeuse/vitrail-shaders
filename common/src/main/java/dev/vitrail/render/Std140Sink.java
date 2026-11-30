package dev.vitrail.render;

import dev.vitrail.uniform.UniformSink;

import net.minecraft.util.Mth;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;

import java.nio.ByteBuffer;

/**
 * Writes std140 uniform block members directly into a native-order {@link ByteBuffer} without
 * allocating a per-write {@code Std140Builder} wrapper.
 * <p>
 * Offsets are aligned relative to the buffer's position at {@link #reset(ByteBuffer)} using the
 * exact std140 rules matched by {@link dev.vitrail.uniform.Std140Counter}: scalars align to 4,
 * vec2/ivec2 to 8, vec3/ivec3/vec4/ivec4/mat3/mat4 to 16; vec3/ivec3 consume 12 bytes (allowing a
 * trailing scalar at +12), and mat3 writes three 16-byte columns padded with 0 in W.
 */
final class Std140Sink implements UniformSink {

	private ByteBuffer buffer;
	private int start;

	Std140Sink() {
	}

	Std140Sink(ByteBuffer buffer) {
		reset(buffer);
	}

	Std140Sink reset(ByteBuffer buffer) {
		this.buffer = buffer;
		this.start = buffer.position();
		return this;
	}

	@Override
	public UniformSink align(int alignment) {
		int position = this.buffer.position();
		int aligned = this.start + Mth.roundToward(position - this.start, alignment);
		if (aligned != position) {
			this.buffer.position(aligned);
		}

		return this;
	}

	@Override
	public UniformSink putFloat(float v) {
		align(4);
		this.buffer.putFloat(v);
		return this;
	}

	@Override
	public UniformSink putInt(int v) {
		align(4);
		this.buffer.putInt(v);
		return this;
	}

	@Override
	public UniformSink putVec2(float x, float y) {
		align(8);
		this.buffer.putFloat(x).putFloat(y);
		return this;
	}

	/**
	 * Aligned on sixteen and consuming twelve bytes, matching std140 layout on both MC 26.2 and
	 * 26.3: {@code vec3 a; float b;} places {@code b} at byte offset 12.
	 */
	@Override
	public UniformSink putVec3(float x, float y, float z) {
		align(16);
		this.buffer.putFloat(x).putFloat(y).putFloat(z);
		return this;
	}

	@Override
	public UniformSink putVec4(float x, float y, float z, float w) {
		align(16);
		this.buffer.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
		return this;
	}

	@Override
	public UniformSink putIVec2(int x, int y) {
		align(8);
		this.buffer.putInt(x).putInt(y);
		return this;
	}

	/** Twelve bytes consumed, matching {@link #putVec3}. */
	@Override
	public UniformSink putIVec3(int x, int y, int z) {
		align(16);
		this.buffer.putInt(x).putInt(y).putInt(z);
		return this;
	}

	@Override
	public UniformSink putIVec4(int x, int y, int z, int w) {
		align(16);
		this.buffer.putInt(x).putInt(y).putInt(z).putInt(w);
		return this;
	}

	/**
	 * Three columns each padded out to sixteen bytes (48 bytes total), matching std140
	 * {@code MatrixStride = 16}.
	 */
	@Override
	public UniformSink putMat3(Matrix3fc m) {
		align(16);
		this.buffer.putFloat(m.m00()).putFloat(m.m01()).putFloat(m.m02()).putFloat(0.0F);
		this.buffer.putFloat(m.m10()).putFloat(m.m11()).putFloat(m.m12()).putFloat(0.0F);
		this.buffer.putFloat(m.m20()).putFloat(m.m21()).putFloat(m.m22()).putFloat(0.0F);
		return this;
	}

	@Override
	public UniformSink putMat4(Matrix4fc m) {
		align(16);
		this.buffer
				.putFloat(m.m00()).putFloat(m.m01()).putFloat(m.m02()).putFloat(m.m03())
				.putFloat(m.m10()).putFloat(m.m11()).putFloat(m.m12()).putFloat(m.m13())
				.putFloat(m.m20()).putFloat(m.m21()).putFloat(m.m22()).putFloat(m.m23())
				.putFloat(m.m30()).putFloat(m.m31()).putFloat(m.m32()).putFloat(m.m33());
		return this;
	}
}
