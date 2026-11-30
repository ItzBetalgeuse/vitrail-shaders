package dev.vitrail.glsl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Shared disk-cache utilities for {@link TranslationCache} and the compiled SPIR-V module cache:
 * SHA-256 integrity verification, single-write atomic storage, freshness-gated mtime updates,
 * edition directory pruning, and LRU directory scans.
 * <p>
 * Lives in {@code dev.vitrail.glsl} with zero Minecraft dependencies so the off-game translation
 * harness and unit tests exercise the exact same code path as the game.
 */
public final class DiskCacheStore {

	/** Trailing SHA-256 digest length in bytes. */
	public static final int DIGEST_BYTES = 32;

	/** Minimum age before a cache hit updates the file's mtime for LRU eviction (1 hour). */
	public static final long TOUCH_INTERVAL_MILLIS = 3_600_000L;

	/** Reusable per-thread scratch buffer for {@link #feedUtf8(MessageDigest, String)}. */
	private static final ThreadLocal<byte[]> FEED_BUFFER =
			ThreadLocal.withInitial(() -> new byte[4096]);

	private DiskCacheStore() {
	}

	/** One cache file on disk, ordered by {@link #stamp()} during LRU eviction. */
	public record Entry(Path path, long stamp, long size) {
	}

	public static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required of every Java runtime", e);
		}
	}

	/**
	 * Feeds a big-endian 4-byte UTF-8 byte length followed by the UTF-8 bytes of {@code text} into
	 * {@code digest}, streaming pure-ASCII strings through a thread-local buffer without allocating
	 * a full-size byte array. Produces the exact same bytes as length-prefixing
	 * {@code text.getBytes(StandardCharsets.UTF_8)}.
	 */
	public static void feedUtf8(MessageDigest digest, String text) {
		int len = text.length();
		boolean ascii = true;
		for (int i = 0; i < len; i++) {
			if (text.charAt(i) >= 0x80) {
				ascii = false;
				break;
			}
		}

		byte[] buffer = FEED_BUFFER.get();
		if (ascii) {
			buffer[0] = (byte) (len >>> 24);
			buffer[1] = (byte) (len >>> 16);
			buffer[2] = (byte) (len >>> 8);
			buffer[3] = (byte) len;
			int pos = 4;
			int i = 0;
			while (i < len) {
				int chunk = Math.min(len - i, buffer.length - pos);
				for (int k = 0; k < chunk; k++) {
					buffer[pos++] = (byte) text.charAt(i + k);
				}
				i += chunk;
				if (pos == buffer.length) {
					digest.update(buffer, 0, pos);
					pos = 0;
				}
			}
			if (pos > 0) {
				digest.update(buffer, 0, pos);
			}
			return;
		}

		byte[] raw = text.getBytes(StandardCharsets.UTF_8);
		int rawLen = raw.length;
		buffer[0] = (byte) (rawLen >>> 24);
		buffer[1] = (byte) (rawLen >>> 16);
		buffer[2] = (byte) (rawLen >>> 8);
		buffer[3] = (byte) rawLen;
		digest.update(buffer, 0, 4);
		digest.update(raw);
	}

	public static boolean answersForItself(byte[] raw, int length) {
		MessageDigest digest = sha256();
		digest.update(raw, 0, length);

		return Arrays.equals(digest.digest(), 0, DIGEST_BYTES, raw, length, raw.length);
	}

	/**
	 * Packs {@code payload} with its trailing SHA-256 digest into one byte array, writes it to
	 * {@code part} in a single call, and moves it atomically into {@code file}.
	 *
	 * @return total bytes written (payload + digest)
	 */
	public static int writeWithTrailingDigest(Path part, Path file, byte[] payload)
			throws IOException {
		byte[] combined = new byte[payload.length + DIGEST_BYTES];
		System.arraycopy(payload, 0, combined, 0, payload.length);
		MessageDigest digest = sha256();
		digest.update(payload, 0, payload.length);
		System.arraycopy(digest.digest(), 0, combined, payload.length, DIGEST_BYTES);

		Files.write(part, combined);
		move(part, file);
		return combined.length;
	}

	public static void move(Path part, Path file) throws IOException {
		try {
			Files.move(part, file, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static void touch(Path file) {
		try {
			Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
		} catch (IOException ignored) {
			// A stamp that cannot be set costs a worse choice at the next sweep and nothing now.
		}
	}

	public static void touchIfStale(Path file, long lastModifiedMillis) {
		if (System.currentTimeMillis() - lastModifiedMillis > TOUCH_INTERVAL_MILLIS) {
			touch(file);
		}
	}

	/**
	 * Deletes every sibling edition directory under {@code root} except {@code mine} and, when
	 * {@code mine} carries a commit suffix past {@code family}, the most recently touched sibling of
	 * the same family.
	 */
	public static void dropOtherEditions(Path root, Path mine, String family, String separator)
			throws IOException {
		List<Path> entries;
		try (Stream<Path> found = Files.list(root)) {
			entries = found.toList();
		}

		String kept = mine.getFileName().toString().equals(family)
				? "" : newestSibling(entries, mine, family, separator);

		for (Path entry : entries) {
			if (!entry.equals(mine) && !entry.getFileName().toString().equals(kept)) {
				dropTree(entry);
			}
		}
	}

	private static String newestSibling(List<Path> entries, Path mine, String family,
			String separator) throws IOException {
		String newest = "";
		long stamp = Long.MIN_VALUE;

		for (Path entry : entries) {
			String name = entry.getFileName().toString();
			if (entry.equals(mine) || !ofFamily(name, family, separator)) {
				continue;
			}

			long when = Files.getLastModifiedTime(entry).toMillis();
			if (when > stamp) {
				stamp = when;
				newest = name;
			}
		}

		return newest;
	}

	private static boolean ofFamily(String name, String family, String separator) {
		return name.equals(family) || name.startsWith(family + separator);
	}

	public static void dropTree(Path entry) throws IOException {
		try (Stream<Path> tree = Files.walk(entry)) {
			for (Path found : tree.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(found);
			}
		}
	}

	/**
	 * Lists every non-partial cache entry under {@code root} sorted oldest-first, using a single
	 * attribute read per file. Partial files ending in {@code partSuffix} are deleted only when
	 * {@code prunePartials} is true (at startup, never during a live sweep).
	 */
	public static List<Entry> scan(Path root, String partSuffix, boolean prunePartials)
			throws IOException {
		List<Entry> results = new ArrayList<>();

		try (Stream<Path> entries = Files.list(root)) {
			for (Path entry : entries.toList()) {
				if (entry.getFileName().toString().endsWith(partSuffix)) {
					if (prunePartials) {
						Files.deleteIfExists(entry);
					}
				} else {
					try {
						BasicFileAttributes attrs =
								Files.readAttributes(entry, BasicFileAttributes.class);
						results.add(new Entry(entry, attrs.lastModifiedTime().toMillis(),
								attrs.size()));
					} catch (IOException ignored) {
						// Gone, or momentarily unreadable. One entry uncounted, and the next sweep
						// counts it.
					}
				}
			}
		}

		results.sort(Comparator.comparingLong(Entry::stamp));
		return results;
	}

	public static long total(List<Entry> entries) {
		long sum = 0L;
		for (Entry entry : entries) {
			sum += entry.size();
		}

		return sum;
	}
}
