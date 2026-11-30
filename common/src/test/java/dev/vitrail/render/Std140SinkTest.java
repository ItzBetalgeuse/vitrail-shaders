package dev.vitrail.render;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.vitrail.uniform.Std140Counter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

/**
 * Holds the bytes a block member is written at to the offset the shader reads it at, which is the
 * offset {@link Std140Counter} sizes the block by.
 */
class Std140SinkTest {

	@Test
	void placesTheMemberAfterAMat3WhereTheCounterDoes() {
		ByteBuffer buffer = ByteBuffer.allocate(64).order(ByteOrder.nativeOrder());
		new Std140Sink(buffer).putMat3(new Matrix3f()).putFloat(7.0F);

		Std140Counter counter = new Std140Counter();
		counter.putMat3(new Matrix3f()).putFloat(7.0F);

		assertEquals(52, counter.size(), "a mat3 is three columns of sixteen, then the float");
		assertEquals(counter.size(), buffer.position(), "bytes written against bytes counted");
		assertEquals(7.0F, buffer.getFloat(48), "the float after the mat3");
	}

	@Test
	void placesTheMemberAfterAVec3AtTwelve() {
		ByteBuffer buffer = ByteBuffer.allocate(32).order(ByteOrder.nativeOrder());
		new Std140Sink(buffer).putVec3(1.0F, 2.0F, 3.0F).putFloat(7.0F);

		assertEquals(16, buffer.position());
		assertEquals(7.0F, buffer.getFloat(12), "the float after the vec3");
	}

	@Test
	void matchesCounterAcrossMixedTypesAndNonZeroStartOffset() {
		ByteBuffer buffer = ByteBuffer.allocate(256).order(ByteOrder.nativeOrder());
		buffer.position(64);
		Matrix4f m4 = new Matrix4f().identity().m30(11.0F).m33(2.0F);
		new Std140Sink(buffer)
				.putFloat(1.5F)
				.putVec2(2.0F, 3.0F)
				.putIVec3(4, 5, 6)
				.putInt(7)
				.putMat4(m4)
				.putVec4(8.0F, 9.0F, 10.0F, 11.0F);

		Std140Counter counter = new Std140Counter();
		counter.putFloat(1.5F)
				.putVec2(2.0F, 3.0F)
				.putIVec3(4, 5, 6)
				.putInt(7)
				.putMat4(m4)
				.putVec4(8.0F, 9.0F, 10.0F, 11.0F);

		assertEquals(counter.size(), buffer.position() - 64);
		assertEquals(1.5F, buffer.getFloat(64));
		assertEquals(2.0F, buffer.getFloat(64 + 8));
		assertEquals(4, buffer.getInt(64 + 16));
		assertEquals(7, buffer.getInt(64 + 28));
		assertEquals(11.0F, buffer.getFloat(64 + 32 + 48));
		assertEquals(11.0F, buffer.getFloat(64 + 32 + 64 + 12));
	}
}
