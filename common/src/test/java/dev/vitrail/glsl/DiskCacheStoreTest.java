package dev.vitrail.glsl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies shared disk-cache integrity checks, atomic writes, staleness-gated touches, LRU scans,
 * and edition directory pruning in {@link DiskCacheStore}.
 */
class DiskCacheStoreTest {

	@TempDir
	Path root;

	@Test
	void writesAndVerifiesTrailingDigestAndDetectsCorruption() throws IOException {
		Path part = this.root.resolve("item.part");
		Path file = this.root.resolve("item.tr");
		byte[] payload = "translated-glsl-body".getBytes(StandardCharsets.UTF_8);

		int written = DiskCacheStore.writeWithTrailingDigest(part, file, payload);
		assertEquals(payload.length + DiskCacheStore.DIGEST_BYTES, written);
		assertFalse(Files.exists(part));
		assertTrue(Files.exists(file));

		byte[] raw = Files.readAllBytes(file);
		assertTrue(DiskCacheStore.answersForItself(raw, raw.length - DiskCacheStore.DIGEST_BYTES));

		raw[0] = (byte) (raw[0] ^ 0xFF);
		assertFalse(DiskCacheStore.answersForItself(raw, raw.length - DiskCacheStore.DIGEST_BYTES));
	}

	@Test
	void touchIfStaleSkipsFreshFilesAndUpdatesOldOnes() throws IOException {
		Path file = Files.writeString(this.root.resolve("entry.tr"), "hello");
		long recent = System.currentTimeMillis() - 60_000L;
		Files.setLastModifiedTime(file, FileTime.fromMillis(recent));
		DiskCacheStore.touchIfStale(file, recent);
		assertEquals(recent, Files.getLastModifiedTime(file).toMillis());

		long stale = System.currentTimeMillis() - DiskCacheStore.TOUCH_INTERVAL_MILLIS - 60_000L;
		Files.setLastModifiedTime(file, FileTime.fromMillis(stale));
		DiskCacheStore.touchIfStale(file, stale);
		assertTrue(Files.getLastModifiedTime(file).toMillis() > stale);
	}

	@Test
	void scanSortsOldestFirstAndPrunesPartialsOnlyWhenAsked() throws IOException {
		Path newer = Files.writeString(this.root.resolve("newer.tr"), "12345");
		Path older = Files.writeString(this.root.resolve("older.tr"), "12");
		Path partial = Files.writeString(this.root.resolve("in-flight.part"), "partial");
		Files.setLastModifiedTime(older, FileTime.from(Instant.now().minusSeconds(600)));
		Files.setLastModifiedTime(newer, FileTime.from(Instant.now().minusSeconds(60)));

		List<DiskCacheStore.Entry> live = DiskCacheStore.scan(this.root, ".part", false);
		assertEquals(2, live.size());
		assertEquals(older, live.get(0).path());
		assertEquals(newer, live.get(1).path());
		assertEquals(7L, DiskCacheStore.total(live));
		assertTrue(Files.exists(partial));

		List<DiskCacheStore.Entry> pruned = DiskCacheStore.scan(this.root, ".part", true);
		assertEquals(2, pruned.size());
		assertFalse(Files.exists(partial));
	}

	@Test
	void dropOtherEditionsSparesNewestSiblingOfSameFamily() throws IOException {
		Path mine = Files.createDirectories(this.root.resolve("0.14_mc26.3_ccc"));
		Path newerSibling = Files.createDirectories(this.root.resolve("0.14_mc26.3_bbb"));
		Path olderSibling = Files.createDirectories(this.root.resolve("0.14_mc26.3_aaa"));
		Path foreign = Files.createDirectories(this.root.resolve("0.14_mc26.30_zzz"));
		Files.setLastModifiedTime(olderSibling, FileTime.from(Instant.now().minusSeconds(600)));
		Files.setLastModifiedTime(newerSibling, FileTime.from(Instant.now().minusSeconds(60)));

		DiskCacheStore.dropOtherEditions(this.root, mine, "0.14_mc26.3", "_");

		assertTrue(Files.exists(mine));
		assertTrue(Files.exists(newerSibling));
		assertFalse(Files.exists(olderSibling));
		assertFalse(Files.exists(foreign));
	}

	@Test
	void feedUtf8MatchesLengthPrefixedGetBytesForAsciiLargeAndUnicode() {
		String[] samples = {
				"",
				"vertex",
				"a".repeat(4091),
				"b".repeat(4092),
				"c".repeat(4093),
				"vec4 color = texture(colortex0, uv);\n".repeat(400),
				"cafe\u00e9 \u65e5\u672c\u8a9e \uD83C\uDF08"
		};

		for (String sample : samples) {
			MessageDigest fast = DiskCacheStore.sha256();
			DiskCacheStore.feedUtf8(fast, sample);

			MessageDigest ref = DiskCacheStore.sha256();
			byte[] raw = sample.getBytes(StandardCharsets.UTF_8);
			ref.update(new byte[] {
					(byte) (raw.length >>> 24), (byte) (raw.length >>> 16),
					(byte) (raw.length >>> 8), (byte) raw.length
			});
			ref.update(raw);

			assertArrayEquals(ref.digest(), fast.digest(),
					"Digest mismatch for sample of length " + sample.length());
		}
	}
}
