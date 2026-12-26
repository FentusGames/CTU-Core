package ctu.core.abstracts;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Packets marshalled, compressed and framed once, to be sent as the same bytes to any
 * number of connections ({@link Connection#encode}, {@link Connection#sendEncoded}). Good
 * for every connection whose end registered the same packet classes. Never changes.
 */
public final class EncodedPackets {

	private final String name;
	private final int packets;
	private final long bytes;
	/** Whole frames, joined up to {@link Connection#DEFERRED_FLUSH_BYTES} a block. */
	private final List<byte[]> blocks;

	EncodedPackets(String name, List<byte[]> frames) {
		this.name = name;
		this.packets = frames.size();
		List<byte[]> joined = new ArrayList<>();
		ByteArrayOutputStream block = new ByteArrayOutputStream();
		long total = 0;
		for (byte[] frame : frames) {
			if (block.size() > 0 && block.size() + frame.length > Connection.DEFERRED_FLUSH_BYTES) {
				joined.add(block.toByteArray());
				block.reset();
			}
			block.write(frame, 0, frame.length);
			total += frame.length;
		}
		if (block.size() > 0) {
			joined.add(block.toByteArray());
		}
		this.blocks = List.copyOf(joined);
		this.bytes = total;
	}

	/** What the bandwidth counts call them. */
	public String name() {
		return name;
	}

	/** How many packets these are. */
	public int packets() {
		return packets;
	}

	/** Their size on the wire, before TLS. */
	public long bytes() {
		return bytes;
	}

	int blocks() {
		return blocks.size();
	}

	byte[] block(int index) {
		return blocks.get(index);
	}
}
